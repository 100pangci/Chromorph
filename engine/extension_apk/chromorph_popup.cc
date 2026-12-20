// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

#include "engine/extension_apk/chromorph_popup.h"

#include <cstdint>
#include <utility>

#include "base/check.h"
#include "base/logging.h"
#include "base/process/process_handle.h"
#include "cc/slim/layer.h"
#include "cc/slim/solid_color_layer.h"
#include "content/public/browser/navigation_controller.h"
#include "content/public/browser/navigation_entry.h"
#include "content/public/browser/navigation_handle.h"
#include "content/public/browser/render_frame_host.h"
#include "content/public/browser/render_process_host.h"
#include "content/public/browser/render_widget_host_view.h"
#include "content/public/browser/security_principal.h"
#include "content/public/browser/site_instance.h"
#include "engine/extension_apk/extension_runtime_jni_headers/ExtensionRuntimeService_jni.h"
#include "extensions/browser/extension_registry.h"
#include "extensions/browser/process_map.h"
#include "extensions/browser/view_type_utils.h"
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

// Hands one committed management-page navigation to the Java service, which
// publishes it to the attached host over the authenticated IPC session. The
// page id is the logical popup id the host addresses this page with; the
// entry id is this controller's stable NavigationEntry identity.
void NotifyPageNavigation(std::string popup_id, std::string url,
                          int64_t entry_id, int32_t entry_index,
                          int32_t entry_count, bool same_document, bool replaced,
                          bool reload) {
  JNIEnv* env = base::android::AttachCurrentThread();
  ::org::chromorph::extension_runtime::ExtensionRuntimeServiceJni::
      onPageNavigation(env, popup_id, url, entry_id, entry_index, entry_count,
                       same_document, replaced, reload);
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

bool ChromorphPopup::Navigate(const GURL& url, int64_t entry_id) {
  if (!web_contents_ || !url.is_valid()) {
    return false;
  }
  content::NavigationController& controller = web_contents_->GetController();
  if (entry_id >= 0) {
    // Identity route: the host selected one of its entries, and this is the
    // runtime entry mapped to it. Reach exactly that entry; a repeated URL in
    // another entry is a different document and must not be chosen.
    content::NavigationEntry* current = controller.GetLastCommittedEntry();
    if (current && current->GetUniqueID() == entry_id) {
      url_ = url;
      return true;
    }
    const int count = controller.GetEntryCount();
    for (int i = 0; i < count; ++i) {
      content::NavigationEntry* entry = controller.GetEntryAtIndex(i);
      if (!entry || entry->GetUniqueID() != entry_id) {
        continue;
      }
      if (entry->GetURL() != url) {
        // The host and runtime disagree about what this entry holds. Refuse
        // instead of navigating to a route the mapping did not describe.
        return false;
      }
      url_ = url;
      loaded_ = false;
      controller.GoToIndex(i);
      return true;
    }
    // Stale identity (the runtime pruned or replaced the entry). Never fall
    // back to searching history by URL.
    return false;
  }
  url_ = url;
  loaded_ = false;
  // A route the page never visited (host deep link or restored tab): a normal
  // load, exactly like Chrome loading the native page URL.
  content::NavigationController::LoadURLParams params(url);
  params.transition_type = ui::PAGE_TRANSITION_AUTO_TOPLEVEL;
  controller.LoadURLWithParams(params);
  return true;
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
  if (!render_frame_host || !web_contents_ ||
      render_frame_host != web_contents_->GetPrimaryMainFrame()) {
    return;
  }
  RefreshRendererEvidence(render_frame_host, validated_url);
  if (extensions::GetViewType(render_frame_host) ==
      extensions::mojom::ViewType::kExtensionPopup) {
    // Keep the principal checks explicit at the load boundary as well as in
    // the structured evidence helper.  This is the fail-closed guard that
    // prevents a state poll from ever turning an unverified surface into a
    // usable popup.
    auto* process = render_frame_host->GetProcess();
    auto* registry = extensions::ExtensionRegistry::Get(context_);
    auto* processes = extensions::ProcessMap::Get(context_);
    const auto* extension = registry
                                ? registry->enabled_extensions().GetByID(
                                      extension_id_)
                                : nullptr;
    if (!extension || !processes || !render_frame_host->IsRenderFrameLive() ||
        !process || process->GetBrowserContext() != context_ ||
        !process->GetProcess().IsValid() ||
        process->GetProcess().Pid() == base::GetCurrentProcId() ||
        !processes->Contains(extension_id_, process->GetID()) ||
        render_frame_host->GetLastCommittedOrigin() != extension->origin() ||
        !extension->origin().IsSameOriginWith(validated_url) ||
        !renderer_evidence_.verified) {
      loaded_ = false;
      LOG(WARNING) << "Chromorph popup principal unavailable";
      return;
    }
    LOG(INFO) << "Chromorph popup primary origin and renderer verified";
  }
  loaded_ = true;
}

void ChromorphPopup::RefreshRendererEvidence(
    content::RenderFrameHost* render_frame_host,
    const GURL& validated_url) {
  renderer_evidence_ = PopupRendererEvidence();
  if (!render_frame_host || !web_contents_ ||
      render_frame_host != web_contents_->GetPrimaryMainFrame()) {
    return;
  }

  renderer_evidence_.is_extension_view =
      extensions::GetViewType(render_frame_host) ==
      extensions::mojom::ViewType::kExtensionPopup;
  renderer_evidence_.renderer_live = render_frame_host->IsRenderFrameLive();
  renderer_evidence_.committed_origin =
      render_frame_host->GetLastCommittedOrigin().Serialize();
  if (content::SiteInstance* site_instance =
          render_frame_host->GetSiteInstance()) {
    // `GetDeprecatedSiteURL()` is the public M159 SiteInstance principal
    // identity.  The committed origin above remains the authoritative page
    // check because a SiteInstance can host more than one site on Android.
    renderer_evidence_.site_url =
        site_instance->GetSecurityPrincipal().GetDeprecatedSiteURL().spec();
  }

  content::RenderProcessHost* process = render_frame_host->GetProcess();
  renderer_evidence_.browser_context_matches =
      process && process->GetBrowserContext() == context_;

  extensions::ExtensionRegistry* registry =
      extensions::ExtensionRegistry::Get(context_);
  extensions::ProcessMap* processes = extensions::ProcessMap::Get(context_);
  const extensions::Extension* extension =
      registry ? registry->enabled_extensions().GetByID(extension_id_)
               : nullptr;
  if (process && processes && extension) {
    renderer_evidence_.process_map_member =
        processes->Contains(extension_id_, process->GetID());
    renderer_evidence_.same_origin =
        render_frame_host->GetLastCommittedOrigin() == extension->origin();
    renderer_evidence_.verified =
        renderer_evidence_.is_extension_view &&
        renderer_evidence_.renderer_live &&
        renderer_evidence_.browser_context_matches &&
        process->GetProcess().IsValid() &&
        process->GetProcess().Pid() != base::GetCurrentProcId() &&
        renderer_evidence_.process_map_member &&
        renderer_evidence_.same_origin &&
        extension->origin().IsSameOriginWith(validated_url);
  }
}

void ChromorphPopup::DidFinishNavigation(
    content::NavigationHandle* navigation_handle) {
  // Every remotely presented page reports its committed primary-main-frame
  // navigations: the management page host mirrors the entry into the Chrome
  // tab, and both page kinds use a non-same-document commit to invalidate the
  // host's IME/AX mirror and advance the shared document generation. An
  // action popup has no host-side tab URL, so the host only consumes the
  // document generation change.
  if (!navigation_handle || !web_contents_ || web_contents_gone_ ||
      popup_id_.empty()) {
    return;
  }
  if (navigation_handle->GetWebContents() != web_contents_.get()) {
    return;
  }
  // A finish callback without a commit, a cancelled/failed navigation, an
  // error page or a download must not be reported as a successful route.
  if (!navigation_handle->IsInPrimaryMainFrame() ||
      !navigation_handle->HasCommitted() ||
      navigation_handle->IsErrorPage() || navigation_handle->IsDownload()) {
    return;
  }
  // A new document invalidates the previous renderer proof.  DidFinishLoad
  // refreshes it from the newly committed primary frame before marking the
  // popup loaded again.
  if (!navigation_handle->IsSameDocument()) {
    loaded_ = false;
    renderer_evidence_ = PopupRendererEvidence();
  }
  // The committed entry is the identity the host maps to. Read it back and
  // require it to describe the URL this handle actually committed; if the
  // controller already points at a different entry, report nothing rather
  // than attach the wrong entry id to this navigation.
  content::NavigationController& controller = web_contents_->GetController();
  content::NavigationEntry* entry = controller.GetLastCommittedEntry();
  const int32_t entry_index = controller.GetLastCommittedEntryIndex();
  if (!entry || entry_index < 0 || entry->GetURL() != navigation_handle->GetURL()) {
    return;
  }
  // This fires for full document commits and for the page router's
  // history.pushState/replaceState/reload entries. Snapshot plain values; the
  // NavigationHandle itself is destroyed after this callback.
  std::string url = navigation_handle->GetURL().spec();
  const int64_t entry_id = entry->GetUniqueID();
  const int32_t entry_count = controller.GetEntryCount();
  const bool same_document = navigation_handle->IsSameDocument();
  const bool replaced = navigation_handle->DidReplaceEntry();
  const bool reload =
      navigation_handle->GetReloadType() != content::ReloadType::NONE;
  // Deliver now, not as a posted task. This runs on the UI thread that also
  // serves every page interaction request, so the Java half advances the
  // page's document generation between two requests: a write produced
  // against the previous document is rejected by the generation check
  // instead of landing in the new one. A committed navigation is a real
  // event and is reported in commit order; it is never dropped because
  // another navigation has started.
  NotifyPageNavigation(popup_id_, std::move(url), entry_id, entry_index,
                       entry_count, same_document, replaced, reload);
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
