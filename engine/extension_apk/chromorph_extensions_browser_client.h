// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#ifndef ENGINE_EXTENSION_APK_CHROMORPH_EXTENSIONS_BROWSER_CLIENT_H_
#define ENGINE_EXTENSION_APK_CHROMORPH_EXTENSIONS_BROWSER_CLIENT_H_

#include <memory>
#include <string>

#include "base/memory/raw_ptr.h"
#include "extensions/browser/extensions_browser_client.h"

namespace extensions {
class BrowserContextLifetimeTracker;
class ExtensionCache;
class ExtensionHostDelegate;
class ExtensionManagementClient;
class ExtensionsAPIClient;
class NullExtensionCache;
class ExtensionSystemProvider;
class KioskDelegate;
class ProcessManagerDelegate;
class RuntimeAPIDelegate;
class SafeBrowsingDelegate;
}  // namespace extensions

namespace chromorph {

class ChromorphDeveloperPrivateEventRouter;

// Embedder implementation for the Chromium extensions subsystem hosted inside
// the official Chrome process. There is exactly one on-the-record context and
// no incognito/guest/system contexts, so most of the polymorphic surface
// collapses to safe defaults.
class ChromorphExtensionsBrowserClient
    : public extensions::ExtensionsBrowserClient {
 public:
  ChromorphExtensionsBrowserClient();
  ~ChromorphExtensionsBrowserClient() override;

  ChromorphExtensionsBrowserClient(const ChromorphExtensionsBrowserClient&) =
      delete;
  ChromorphExtensionsBrowserClient& operator=(
      const ChromorphExtensionsBrowserClient&) = delete;

  void SetMainContext(content::BrowserContext* context);

  // Starts the developerPrivate event fan-out used by the upstream
  // chrome://extensions page. Must run after CreateBrowserContextServices:
  // the router observes ExtensionPrefs/PermissionsManager/WarningService.
  void StartDeveloperPrivateEventRouter();
  // Must be called before the main context is destroyed: it drops the
  // CrxInstaller support objects that hold raw pointers into the context, so
  // no redirect keeps a dangling raw_ptr and a later start can publish a new
  // context.
  void ClearMainContext();
  content::BrowserContext* main_context() const { return main_context_; }

  // extensions::ExtensionsBrowserClient:
  void Init() override;
  bool IsShuttingDown() override;
  bool AreExtensionsDisabled(const base::CommandLine& command_line,
                             content::BrowserContext* context) override;
  bool IsValidContext(void* context) override;
  bool IsSameContext(content::BrowserContext* first,
                     content::BrowserContext* second) override;
  bool HasOffTheRecordContext(content::BrowserContext* context) override;
  content::BrowserContext* GetOffTheRecordContext(
      content::BrowserContext* context) override;
  content::BrowserContext* GetOriginalContext(
      content::BrowserContext* context) override;
  content::BrowserContext* GetContextRedirectedToOriginal(
      content::BrowserContext* context) override;
  content::BrowserContext* GetContextRedirectedToOriginalWithoutAshInternals(
      content::BrowserContext* context) override;
  content::BrowserContext* GetContextOwnInstance(
      content::BrowserContext* context) override;
  content::BrowserContext* GetContextForOriginalOnly(
      content::BrowserContext* context) override;
  bool AreExtensionsDisabledForContext(
      content::BrowserContext* context) override;
  bool IsGuestSession(content::BrowserContext* context) const override;
  bool IsExtensionIncognitoEnabled(
      const extensions::ExtensionId& extension_id,
      content::BrowserContext* context) const override;
  bool IsExtensionIncognitoEnabled(
      const extensions::Extension* extension,
      content::BrowserContext* context) const override;
  bool CanExtensionCrossIncognito(
      const extensions::Extension* extension,
      content::BrowserContext* context) const override;
  extensions::BrowserContextLifetimeTracker* GetBrowserContextLifetimeTracker()
      override;
  base::FilePath GetBundleResourcePath(
      const network::ResourceRequest& request,
      const base::FilePath& extension_resources_path,
      int* resource_id) const override;
  void LoadResourceFromResourceBundle(
      const network::ResourceRequest& request,
      mojo::PendingReceiver<network::mojom::URLLoader> loader,
      const base::FilePath& resource_relative_path,
      int resource_id,
      scoped_refptr<net::HttpResponseHeaders> headers,
      mojo::PendingRemote<network::mojom::URLLoaderClient> client,
      content::BrowserContext* browser_context) override;
  bool AllowCrossRendererResourceLoad(
      const network::ResourceRequest& request,
      network::mojom::RequestDestination destination,
      ui::PageTransition page_transition,
      content::ChildProcessId child_id,
      bool is_incognito,
      const extensions::Extension* extension,
      const extensions::ExtensionSet& extensions,
      const extensions::ProcessMap& process_map,
      const GURL& upstream_url) override;
  void GetEarlyExtensionPrefsObservers(
      content::BrowserContext* context,
      std::vector<extensions::EarlyExtensionPrefsObserver*>* observers)
      const override;
  extensions::ProcessManagerDelegate* GetProcessManagerDelegate()
      const override;
  mojo::PendingRemote<network::mojom::URLLoaderFactory>
  GetControlledFrameEmbedderURLLoader(
      const url::Origin& app_origin,
      content::FrameTreeNodeId frame_tree_node_id,
      content::BrowserContext* browser_context) override;
  std::unique_ptr<extensions::ExtensionHostDelegate>
  CreateExtensionHostDelegate() override;
  bool DidVersionUpdate(content::BrowserContext* context) override;
  void PermitExternalProtocolHandler() override;
  bool IsInDemoMode() override;
  bool IsScreensaverInDemoMode(const std::string& app_id) override;
  bool IsRunningInForcedAppMode() override;
  bool IsAppModeForcedForApp(const extensions::ExtensionId& id) override;
  bool IsLoggedInAsPublicAccount() override;
  extensions::ExtensionSystemProvider* GetExtensionSystemFactory() override;
  void RegisterBrowserInterfaceBindersForFrame(
      mojo::BinderMapWithContext<content::RenderFrameHost*>* binder_map,
      content::RenderFrameHost* render_frame_host,
      const extensions::Extension* extension) const override;
  std::unique_ptr<extensions::RuntimeAPIDelegate> CreateRuntimeAPIDelegate(
      content::BrowserContext* context) const override;
  const extensions::ComponentExtensionResourceManager*
  GetComponentExtensionResourceManager() override;
  void BroadcastEventToRenderers(
      extensions::events::HistogramValue histogram_value,
      const std::string& event_name,
      scoped_refptr<const extensions::EventArgs> args,
      bool dispatch_to_off_the_record_profiles) override;
  extensions::ExtensionCache* GetExtensionCache() override;
  bool IsBackgroundUpdateAllowed() override;
  bool IsMinBrowserVersionSupported(const std::string& min_version) override;
  void CreateExtensionWebContentsObserver(
      content::WebContents* web_contents) override;
  extensions::ExtensionWebContentsObserver* GetExtensionWebContentsObserver(
      content::WebContents* web_contents) override;
  extensions::KioskDelegate* GetKioskDelegate() override;
  extensions::SafeBrowsingDelegate* GetSafeBrowsingDelegate() override;
  extensions::ExtensionManagementClient* GetExtensionManagementClient(
      content::BrowserContext* context) override;
  std::unique_ptr<extensions::ScopedBrowserContextKeepAlive>
  CreateUpdaterKeepAlive(content::BrowserContext* context) override;
  std::unique_ptr<extensions::ScopedBrowserContextKeepAlive>
  CreateCrxInstallerKeepAlive(content::BrowserContext* context) override;
  extensions::Blocklist* GetBlocklist(
      content::BrowserContext* context) override;
  extensions::InstallTracker* GetInstallTracker(
      content::BrowserContext* context) override;
  extensions::InstallStageTracker* GetInstallStageTracker(
      content::BrowserContext* context) override;
  std::string GetApplicationLocale() override;

 private:
  raw_ptr<content::BrowserContext> main_context_ = nullptr;
  // StorageFrontend calls ExtensionsAPIClient::Get() unconditionally. The
  // base implementation provides the defaults an extension runtime needs
  // (only local storage, no embedder-specific caches).
  std::unique_ptr<ChromorphDeveloperPrivateEventRouter>
      developer_private_event_router_;
  std::unique_ptr<extensions::ExtensionsAPIClient> api_client_;
  std::unique_ptr<extensions::NullExtensionCache> extension_cache_;
  std::unique_ptr<extensions::SafeBrowsingDelegate> safe_browsing_delegate_;
  std::unique_ptr<extensions::KioskDelegate> kiosk_delegate_;
  std::unique_ptr<extensions::ProcessManagerDelegate>
      process_manager_delegate_;
  std::unique_ptr<extensions::ExtensionManagementClient>
      extension_management_client_;
  // CrxInstaller dereferences the blocklist and both install trackers
  // unconditionally. Chrome serves them from keyed-service factories that
  // live in //chrome; the standalone runtime has no ExtensionService, so it
  // owns the same upstream objects and destroys them before the context.
  std::unique_ptr<extensions::Blocklist> blocklist_;
  std::unique_ptr<extensions::InstallTracker> install_tracker_;
  std::unique_ptr<extensions::InstallStageTracker> install_stage_tracker_;
};

}  // namespace chromorph

#endif  // ENGINE_EXTENSION_APK_CHROMORPH_EXTENSIONS_BROWSER_CLIENT_H_
