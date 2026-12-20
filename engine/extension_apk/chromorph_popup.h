// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

#ifndef ENGINE_EXTENSION_APK_CHROMORPH_POPUP_H_
#define ENGINE_EXTENSION_APK_CHROMORPH_POPUP_H_

#include <cstdint>
#include <memory>
#include <string>

#include "base/android/jni_android.h"
#include "base/android/scoped_java_ref.h"
#include "base/memory/raw_ptr.h"
#include "base/memory/scoped_refptr.h"
#include "content/public/browser/android/compositor.h"
#include "content/public/browser/android/compositor_client.h"
#include "content/public/browser/web_contents.h"
#include "content/public/browser/web_contents_delegate.h"
#include "content/public/browser/web_contents_observer.h"
#include "ui/gfx/geometry/size.h"
#include "url/gurl.h"

namespace cc::slim {
class Layer;
}
namespace content {
class BrowserContext;
class RenderFrameHost;
}
namespace extensions {
class Extension;
}
namespace ui {
class WindowAndroid;
}

namespace chromorph {

// Evidence captured from the live primary RenderFrameHost.  The values are
// deliberately limited to structured state that the authenticated host can
// use for acceptance and diagnostics.  No native pointer, object address or
// OS process handle crosses the runtime boundary.
struct PopupRendererEvidence {
  bool is_extension_view = false;
  bool renderer_live = false;
  bool browser_context_matches = false;
  bool process_map_member = false;
  bool same_origin = false;
  bool verified = false;
  std::string committed_origin;
  std::string site_url;
};

// The real extension action popup inside the extension runtime.
//
// This is the runtime half of the ported upstream ExtensionActionPopup: the
// popup document is a genuine WebContents navigated to the extension's
// manifest popup URL and rendered by the extension renderer, with the real
// extension bindings (chrome.runtime/chrome.storage) installed by
// ExtensionsRendererClient. The Android view lives in official Chrome; only
// an android.view.Surface and a stream of input events cross the process
// boundary. There is no WebView and no re-implemented DOM.
//
// Rendering reuses content::Compositor attached to a runtime-owned
// ui::WindowAndroid, exactly like upstream ThinWebView: the WebContents'
// native view layer is the compositor's root child and the host-provided
// Surface is the compositor's output surface.
class ChromorphPopup : public content::WebContentsObserver,
                       public content::WebContentsDelegate,
                       public content::CompositorClient {
 public:
  // `extension` may be null: the same WebContents+Compositor host also carries
  // the chrome://extensions management page, which is not an extension popup.
  // `auto_resize` is disabled for that page, whose size follows the host
  // window instead of the document's preferred size. `popup_id` is the
  // logical id the Java side addresses this host with; the management page
  // reports its committed navigation URLs under that id.
  ChromorphPopup(content::BrowserContext* context,
                 std::string popup_id,
                 const extensions::Extension* extension,
                 const GURL& url,
                 ui::WindowAndroid* window_android,
                 bool auto_resize = true);
  ChromorphPopup(const ChromorphPopup&) = delete;
  ChromorphPopup& operator=(const ChromorphPopup&) = delete;
  ~ChromorphPopup() override;

  // Loads the extension popup page. Called after the Java side has installed
  // the WebContents delegates (ContentView/WindowAndroid).
  void LoadInitialPage();

  // Navigates the management page to the route the host selected. Only the
  // page host (extension_id() empty) accepts this; an action popup URL comes
  // from the extension manifest and is never caller-supplied.
  //
  // `entry_id` is the runtime NavigationEntry unique id the host mapped to
  // the host entry it committed. It is the identity: the entry is reached
  // through GoToIndex on that exact id, never by searching for a matching
  // URL (two history entries may share one URL). A stale id fails instead of
  // falling back to a URL guess. A negative id means the host entry has no
  // runtime counterpart (deep link, restored tab); the URL is loaded as a
  // new document and its resulting entry is reported back on commit.
  bool Navigate(const GURL& url, int64_t entry_id);

  // Reloads the management page's current navigation (the host tab's refresh
  // button). Refused for action popups: their lifecycle belongs to the
  // extension action, not to a browser tab.
  bool Reload();

  // Attaches the Android surface owned by the official Chrome popup window.
  // `width`/`height` are physical pixels of the surface.
  bool AttachSurface(const base::android::JavaRef<jobject>& surface,
                     int width,
                     int height);

  // Re-sizes the compositor and the WebContents view after the host window
  // followed an auto-resize request.
  void Resize(int width, int height);

  // Detaches the host surface (the popup window is going away). The popup is
  // kept alive until NativePopupDestroy so state polls can still observe it.
  void DetachSurface();

  content::WebContents* web_contents() { return web_contents_.get(); }
  const std::string& popup_id() const { return popup_id_; }
  const std::string& extension_id() const { return extension_id_; }
  const GURL& url() const { return url_; }
  bool loaded() const { return loaded_; }
  bool closed() const { return closed_; }
  const PopupRendererEvidence& renderer_evidence() const {
    return renderer_evidence_;
  }
  // Preferred content size in DIPs; updated by the renderer's auto-resize.
  const gfx::Size& preferred_size() const { return preferred_size_; }

  // WebContentsDelegate:
  void CloseContents(content::WebContents* source) override;
  void ResizeDueToAutoResize(content::WebContents* web_contents,
                             const gfx::Size& new_size) override;
  content::WebContents* AddNewContents(
      content::WebContents* source,
      std::unique_ptr<content::WebContents> new_contents,
      const GURL& target_url,
      WindowOpenDisposition disposition,
      const blink::mojom::WindowFeatures& window_features,
      bool user_gesture,
      bool* was_blocked) override;
  bool HandleKeyboardEvent(
      content::WebContents* source,
      const input::NativeWebKeyboardEvent& event) override;

  // WebContentsObserver:
  void DidFinishLoad(content::RenderFrameHost* render_frame_host,
                     const GURL& validated_url) override;
  // Reports each committed main-frame navigation to Java synchronously:
  // URL, stable NavigationEntry unique id, controller position, the commit
  // kind (same-document / entry replacement / reload), and the page's new
  // document generation. Only a real commit whose committed entry URL agrees
  // with the finish URL is reported; an aborted, failed, download or
  // error-page navigation reports nothing. The id is what the host maps its
  // own entries to; the URL alone is not an identity.
  //
  // The report is delivered inside the commit callback (not posted) so the
  // runtime's document generation advances before any later page interaction
  // request is served: every request runs on this same UI thread, so a write
  // stamped with the previous generation can never execute against the new
  // document. A committed navigation is a real event and is never dropped in
  // favor of a newer one; reports are delivered in commit order.
  void DidFinishNavigation(content::NavigationHandle* navigation_handle) override;
  void RenderFrameCreated(content::RenderFrameHost* render_frame_host) override;
  void RenderFrameHostChanged(content::RenderFrameHost* old_host,
                              content::RenderFrameHost* new_host) override;
  void WebContentsDestroyed() override;

  // CompositorClient:
  void RecreateSurface() override;
  void UpdateLayerTreeHost() override;

 private:
  void RefreshRendererEvidence(content::RenderFrameHost* render_frame_host,
                               const GURL& validated_url);
  void SetUpAutoResize(content::RenderFrameHost* render_frame_host);
  void ApplySize(const gfx::Size& size_px);

  raw_ptr<content::BrowserContext> context_;
  std::string popup_id_;
  std::string extension_id_;
  GURL url_;
  raw_ptr<ui::WindowAndroid> window_android_;
  std::unique_ptr<content::WebContents> web_contents_;
  std::unique_ptr<content::Compositor> compositor_;
  scoped_refptr<cc::slim::Layer> root_layer_;
  // Identity of the currently attached host Surface. A size-only update from
  // the host reuses the same Surface and must not tear down and recreate the
  // compositor's GL surface.
  base::android::ScopedJavaGlobalRef<jobject> surface_ref_;
  gfx::Size surface_size_;
  gfx::Size preferred_size_ = gfx::Size(25, 25);
  bool auto_resize_enabled_ = true;
  bool attached_ = false;
  bool loaded_ = false;
  bool closed_ = false;
  bool auto_resize_configured_ = false;
  PopupRendererEvidence renderer_evidence_;
  // Set by WebContentsDestroyed when something other than this class's
  // destructor destroyed the WebContents; the owning pointer is not cleared
  // from inside WebContentsImpl's destructor.
  bool web_contents_gone_ = false;
};

}  // namespace chromorph

#endif  // ENGINE_EXTENSION_APK_CHROMORPH_POPUP_H_
