// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

#include "engine/extension_apk/chromorph_popup.h"

#include <utility>

#include "base/check.h"
#include "base/functional/bind.h"
#include "base/task/single_thread_task_runner.h"
#include "cc/slim/layer.h"
#include "cc/slim/solid_color_layer.h"
#include "content/public/browser/navigation_controller.h"
#include "content/public/browser/navigation_entry.h"
#include "content/public/browser/navigation_handle.h"
#include "content/public/browser/render_frame_host.h"
#include "content/public/browser/render_widget_host_view.h"
#include "engine/extension_apk/extension_runtime_jni_headers/ExtensionRuntimeService_jni.h"
#include "extensions/common/extension.h"
#include "third_party/skia/include/core/SkColor.h"
#include "ui/android/view_android.h"
#include "ui/android/window_android.h"

namespace chromorph {

namespace {

// Upstream extension_action_popup_contents.cc limits the popup to this range
// (https://developer.chrome.com/docs/extensions/reference/api/action#popup).
constexpr gfx::Size kMinSize = gfx::Size(25, 25);
constexpr gfx::Size kMaxSize = gfx::Size(800, 600);

// Hands one committed management-page URL to the Java service, which
// publishes it to the attached host over the authenticated IPC session. The
// page id is the logical popup id the host addresses this page with.
void NotifyPageNavigation(std::string popup_id, std::string url) {
  JNIEnv* env = base::android::AttachCurrentThread();
  ::org::chromorph::extension_runtime::ExtensionRuntimeServiceJni::
      onPageNavigation(env, popup_id, url);
}

}  // namespace

ChromorphPopup::ChromorphPopup(content::BrowserContext* context,
                               std::string popup_id,
                               const extensions::Extension* extension,
                               const GURL& url,
                               ui::WindowAndroid* window_android,
                               bool auto_resize)
    : context_(context),
      popup_id_(std::move(popup_id)),
      extension_id_(extension ? extension->id() : std::string()),
      url_(url),
      window_android_(window_android),
      auto_resize_enabled_(auto_resize) {
  content::WebContents::CreateParams params(context_);
  params.initially_hidden = false;
  web_contents_ = content::WebContents::Create(params);
  // A WebContents created outside a TabStripModel must not attempt to open a
  // browser window; the delegate below refuses those requests.
  web_contents_->SetDelegate(this);
  Observe(web_contents_.get());

  // Mirrors upstream ThinWebView: the WebContents' ViewAndroid is a child of
  // the window, and its layer is the compositor's content layer.
  ui::ViewAndroid* view = web_contents_->GetNativeView();
  CHECK(view);
  if (view->parent() != window_android_) {
    window_android_->AddChild(view);
  }
  root_layer_ = cc::slim::SolidColorLayer::Create();
  root_layer_->SetIsDrawable(true);
  root_layer_->SetBackgroundColor(SkColor4f::FromColor(SK_ColorWHITE));
  root_layer_->InsertChild(view->GetLayer(), 0);
  compositor_.reset(content::Compositor::Create(this, window_android_));
  compositor_->SetRootLayer(root_layer_);
}

ChromorphPopup::~ChromorphPopup() {
  Observe(nullptr);
  if (compositor_) {
    compositor_->SetSurface(nullptr, /*can_be_used_with_surface_control=*/false,
                            /*host_input_token=*/nullptr);
  }
  if (root_layer_) {
    root_layer_->RemoveAllChildren();
  }
  surface_ref_.Reset();
  compositor_.reset();
  if (web_contents_) {
    if (web_contents_gone_) {
      // The WebContents was destroyed by another owner; its deleter would
      // double-free. This cannot happen while this class holds the unique_ptr,
      // but the guard keeps the failure mode local if that invariant changes.
      web_contents_.release();
    } else {
      web_contents_->SetDelegate(nullptr);
      if (window_android_) {
        ui::ViewAndroid* view = web_contents_->GetNativeView();
        if (view && view->parent() == window_android_) {
          view->RemoveFromParent();
        }
      }
      web_contents_.reset();
    }
  }
}

void ChromorphPopup::LoadInitialPage() {
  content::NavigationController::LoadURLParams params(url_);
  params.transition_type = ui::PAGE_TRANSITION_AUTO_TOPLEVEL;
  web_contents_->GetController().LoadURLWithParams(params);
}

void ChromorphPopup::Navigate(const GURL& url) {
  if (!web_contents_ || !url.is_valid()) {
    return;
  }
  url_ = url;
  loaded_ = false;
  content::NavigationController& controller = web_contents_->GetController();
  // The page router moves through its own history with pushState, so every
  // route the host tab can travel back to already exists as a session-history
  // entry here. Move to the nearest matching entry instead of appending a new
  // document (which would grow this controller out of step with the tab).
  const int current = controller.GetCurrentEntryIndex();
  const int count = controller.GetEntryCount();
  int best = -1;
  int best_distance = count + 1;
  for (int i = 0; i < count; ++i) {
    content::NavigationEntry* entry = controller.GetEntryAtIndex(i);
    if (!entry || entry->GetURL() != url) {
      continue;
    }
    const int distance = i > current ? i - current : current - i;
    if (distance < best_distance) {
      best = i;
      best_distance = distance;
    }
  }
  if (best >= 0) {
    if (best != current) {
      controller.GoToIndex(best);
    }
    return;
  }
  // A route the page never visited (host deep link): a normal load, exactly
  // like Chrome loading the native page URL.
  content::NavigationController::LoadURLParams params(url);
  params.transition_type = ui::PAGE_TRANSITION_AUTO_TOPLEVEL;
  controller.LoadURLWithParams(params);
}

bool ChromorphPopup::Reload() {
  if (!web_contents_ || !extension_id_.empty()) {
    return false;
  }
  loaded_ = false;
  web_contents_->GetController().Reload(content::ReloadType::NORMAL,
                                        /*check_for_repost=*/false);
  return true;
}

bool ChromorphPopup::AttachSurface(
    const base::android::JavaRef<jobject>& surface,
    int width,
    int height) {
  if (!compositor_ || !web_contents_ || surface.is_null() || width <= 0 ||
      height <= 0) {
    return false;
  }
  JNIEnv* env = base::android::AttachCurrentThread();
  const bool same_surface = attached_ && !surface_ref_.is_null() &&
                            env->IsSameObject(surface_ref_.obj(), surface.obj());
  if (!same_surface) {
    // ContentViewRenderView only calls SetSurface when the surface format
    // changes; a host resize reuses the same Surface and only needs new
    // bounds. Recreating the GL surface here would flicker on every resize.
    compositor_->SetSurface(surface,
                            /*can_be_used_with_surface_control=*/false,
                            /*host_input_token=*/nullptr);
    surface_ref_.Reset(surface);
  }
  attached_ = true;
  ApplySize(gfx::Size(width, height));
  return true;
}

void ChromorphPopup::DetachSurface() {
  attached_ = false;
  surface_ref_.Reset();
  if (compositor_) {
    compositor_->SetSurface(nullptr, /*can_be_used_with_surface_control=*/false,
                            /*host_input_token=*/nullptr);
  }
}

void ChromorphPopup::Resize(int width, int height) {
  if (width <= 0 || height <= 0) {
    return;
  }
  ApplySize(gfx::Size(width, height));
}

void ChromorphPopup::ApplySize(const gfx::Size& size_px) {
  surface_size_ = size_px;
  if (root_layer_) {
    root_layer_->SetBounds(size_px);
  }
  if (compositor_) {
    compositor_->SetWindowBounds(size_px);
  }
  if (web_contents_) {
    ui::ViewAndroid* view = web_contents_->GetNativeView();
    if (view) {
      // Same propagation upstream ThinWebView::ResizeWebContents performs.
      view->OnPhysicalBackingSizeChanged(size_px);
      view->OnSizeChanged(size_px.width(), size_px.height());
    }
  }
}

void ChromorphPopup::CloseContents(content::WebContents* source) {
  // window.close() from the popup. The loader polls this flag and dismisses
  // its window; the WebContents stays alive until NativePopupDestroy so no
  // callback can run against a half-destroyed object.
  closed_ = true;
}

void ChromorphPopup::ResizeDueToAutoResize(
    content::WebContents* web_contents,
    const gfx::Size& new_size) {
  preferred_size_ = new_size;
}

content::WebContents* ChromorphPopup::AddNewContents(
    content::WebContents* source,
    std::unique_ptr<content::WebContents> new_contents,
    const GURL& target_url,
    WindowOpenDisposition disposition,
    const blink::mojom::WindowFeatures& window_features,
    bool user_gesture,
    bool* was_blocked) {
  // Popup pages that open links belong in the official Chrome tab model,
  // which the runtime cannot drive yet. Refuse honestly instead of creating
  // an invisible second browser surface.
  if (was_blocked) {
    *was_blocked = true;
  }
  return nullptr;
}

bool ChromorphPopup::HandleKeyboardEvent(
    content::WebContents* source,
    const input::NativeWebKeyboardEvent& event) {
  // Keys reach the renderer through the host's forwarded KeyEvents. An event
  // the renderer did not consume has no second browser window to bubble to in
  // this process; report it unhandled.
  return false;
}

void ChromorphPopup::DidFinishLoad(content::RenderFrameHost* render_frame_host,
                                   const GURL& validated_url) {
  if (render_frame_host && !render_frame_host->GetParent()) {
    loaded_ = true;
  }
}

void ChromorphPopup::DidFinishNavigation(
    content::NavigationHandle* navigation_handle) {
  // Only the management page host reports route changes; an action popup's
  // document belongs to the extension and has no host-side tab URL.
  if (!navigation_handle || !extension_id_.empty() || popup_id_.empty()) {
    return;
  }
  if (!navigation_handle->IsInPrimaryMainFrame() ||
      navigation_handle->IsErrorPage()) {
    return;
  }
  // This fires for both full document commits and the page router's
  // history.pushState/replaceState same-document entries. Delivering from a
  // posted task keeps the observer dispatch free of cross-process work.
  base::SingleThreadTaskRunner::GetCurrentDefault()->PostTask(
      FROM_HERE, base::BindOnce(&NotifyPageNavigation, popup_id_,
                                navigation_handle->GetURL().spec()));
}

void ChromorphPopup::RenderFrameCreated(
    content::RenderFrameHost* render_frame_host) {
  // Only the initial main frame, not speculative ones (upstream
  // ExtensionActionPopupContents::RenderFrameCreated).
  if (!auto_resize_enabled_ || !web_contents_ ||
      render_frame_host != web_contents_->GetPrimaryMainFrame()) {
    return;
  }
  SetUpAutoResize(render_frame_host);
}

void ChromorphPopup::RenderFrameHostChanged(
    content::RenderFrameHost* old_host,
    content::RenderFrameHost* new_host) {
  if (!auto_resize_enabled_ || !web_contents_ ||
      new_host != web_contents_->GetPrimaryMainFrame()) {
    return;
  }
  // The initial main frame host is swapped in before it has a renderer
  // frame; RenderFrameCreated handles it. A host changed without a previous
  // live frame has nothing to configure yet.
  if (!old_host && !new_host->IsRenderFrameLive()) {
    return;
  }
  SetUpAutoResize(new_host);
}

void ChromorphPopup::SetUpAutoResize(
    content::RenderFrameHost* render_frame_host) {
  if (!render_frame_host) {
    return;
  }
  content::RenderWidgetHostView* view = render_frame_host->GetView();
  if (!view) {
    return;
  }
  view->EnableAutoResize(kMinSize, kMaxSize);
  auto_resize_configured_ = true;
}

void ChromorphPopup::WebContentsDestroyed() {
  // We own the WebContents (unique_ptr), so this only runs if a caller other
  // than ~ChromorphPopup destroyed it. Do not touch the owning pointer from
  // halfway through WebContentsImpl's destructor.
  web_contents_gone_ = true;
  closed_ = true;
}

void ChromorphPopup::RecreateSurface() {
  // The output surface is owned by the official Chrome popup window and
  // survives context loss; the loader re-attaches it on surfaceChanged.
  attached_ = false;
}

void ChromorphPopup::UpdateLayerTreeHost() {
  // No host-visible layout state; the popup window follows auto-resize.
}

}  // namespace chromorph
