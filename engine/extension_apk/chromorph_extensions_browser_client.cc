// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#include "engine/extension_apk/chromorph_extensions_browser_client.h"
#include "ui/base/ui_base_switches.h"

#include <memory>
#include <optional>
#include <string>
#include <utility>

#include "base/command_line.h"
#include "base/functional/callback.h"
#include "base/memory/weak_ptr.h"
#include "base/notreached.h"
#include "chrome/browser/extensions/api/storage/sync_value_store_cache.h"
#include "components/value_store/value_store_factory.h"
#include "content/public/browser/browser_context.h"
#include "content/public/browser/web_contents.h"
#include "content/public/browser/web_contents_delegate.h"
#include "engine/extension_apk/chromorph_developer_private.h"
#include "engine/extension_apk/chromorph_developer_private_event_router.h"
#include "engine/extension_apk/chromorph_extension_system.h"
#include "engine/extension_apk/chromorph_extension_web_contents_observer.h"
#include "engine/extension_apk/chromorph_management_api_delegate.h"
#include "engine/extension_apk/chromorph_tabs_query.h"
#include "engine/extension_apk/chromorph_content_world.h"
#include "engine/extension_apk/extension_action_api.h"
#include "extensions/browser/api/core_extensions_browser_api_provider.h"
#include "extensions/browser/blocklist.h"
#include "extensions/browser/api/extensions_api_client.h"
#include "extensions/browser/api/messaging/messaging_delegate.h"
#include "extensions/browser/api/runtime/runtime_api_delegate.h"
#include "extensions/browser/api/webstore_private/webstore_private_api_delegate.h"
#include "extensions/browser/extension_function.h"
#include "extensions/browser/extension_function_registry.h"
#include "extensions/browser/extension_host_delegate.h"
#include "extensions/browser/extension_management_client.h"
#include "extensions/browser/extension_prefs.h"
#include "extensions/browser/forced_extensions/install_stage_tracker.h"
#include "extensions/browser/install_tracker.h"
#include "extensions/browser/extensions_browser_api_provider.h"
#include "extensions/browser/kiosk/kiosk_delegate.h"
#include "extensions/browser/managed_installation_mode.h"
#include "extensions/browser/process_manager_delegate.h"
#include "extensions/browser/safe_browsing_delegate.h"
#include "extensions/browser/scoped_extension_keep_alive.h"
#include "extensions/browser/updater/null_extension_cache.h"
#include "extensions/common/api/runtime.h"
#include "extensions/common/extension.h"
#include "extensions/common/switches.h"
#include "extensions/common/url_pattern_set.h"
#include "net/http/http_response_headers.h"
#include "third_party/blink/public/mojom/mediastream/media_stream.mojom.h"
#include "ui/base/mojom/window_open_disposition.mojom.h"
#include "url/gurl.h"

namespace chromorph {
namespace {

// The standalone runtime has neither a sign-in stack nor a Web Store install
// flow, so the embedder's WebstorePrivateAPIDelegate cannot satisfy several
// upstream call sites: getBrowserLogin dereferences a null IdentityManager, and
// beginInstallWithManifest3 dereferences a null ExtensionAllowlist. Deny the
// whole webstorePrivate surface rather than leaving per-function null-pointer
// crashes that a Web Store page could reach.
class ChromorphDisabledWebstoreFunction : public ExtensionFunction {
 public:
  ChromorphDisabledWebstoreFunction() = default;

 private:
  ~ChromorphDisabledWebstoreFunction() override = default;

  ResponseAction Run() override {
    return RespondNow(
        Error("webstorePrivate APIs are not available in Chromorph"));
  }
};

// The runtime owns its single BrowserContext for the whole process lifetime,
// so a keepalive is a token rather than a reference count. CrxInstaller's
// AcquireKeepAlive() treats nullptr as "profile is shutting down" and refuses
// the install, so the embedder must return a non-null object; there is no
// profile manager whose shutdown could invalidate the context here.
class ChromorphScopedBrowserContextKeepAlive
    : public extensions::ScopedBrowserContextKeepAlive {
 public:
  ChromorphScopedBrowserContextKeepAlive() = default;
  ~ChromorphScopedBrowserContextKeepAlive() override = default;
};

std::unique_ptr<extensions::ScopedBrowserContextKeepAlive>
CreateChromorphKeepAlive(content::BrowserContext* context) {
  if (!context) {
    return nullptr;
  }
  return std::make_unique<ChromorphScopedBrowserContextKeepAlive>();
}

// Providers register in order and ExtensionFunctionRegistry::Register()
// overrides an existing entry, so this must be added after the core provider.
class ChromorphWebstoreAPIProvider
    : public extensions::ExtensionsBrowserAPIProvider {
 public:
  ChromorphWebstoreAPIProvider() = default;
  ~ChromorphWebstoreAPIProvider() override = default;

  void RegisterExtensionFunctions(
      ExtensionFunctionRegistry* registry) override {
    static constexpr const char* kDisabledFunctions[] = {
        "webstorePrivate.beginInstallWithManifest3",
        "webstorePrivate.completeInstall",
        "webstorePrivate.enableAppLauncher",
        "webstorePrivate.getBrowserLogin",
        "webstorePrivate.getExtensionStatus",
        "webstorePrivate.getFullChromeVersion",
        "webstorePrivate.getIsLauncherEnabled",
        "webstorePrivate.getMV2DeprecationStatus",
        "webstorePrivate.getReferrerChain",
        "webstorePrivate.getStoreLogin",
        "webstorePrivate.getWebGLStatus",
        "webstorePrivate.isInIncognitoMode",
        "webstorePrivate.isPendingCustodianApproval",
        "webstorePrivate.logEnterprisePromoShown",
        "webstorePrivate.onEnterprisePromoClick",
        "webstorePrivate.setStoreLogin",
        "webstorePrivate.shouldShowEnterprisePromotionBanner",
    };
    for (const char* name : kDisabledFunctions) {
      registry->Register(ExtensionFunctionRegistry::FactoryEntry(
          &NewExtensionFunction<ChromorphDisabledWebstoreFunction>, name,
          extensions::functions::UNKNOWN));
    }
  }
};

// Registers the upstream extension-action state APIs. The implementations are
// ported from chrome/browser/extensions/api/extension_action (see
// extension_action_api.h): badge/title/icon/popup state is kept in the real
// ExtensionAction, and host-specific toolbar/popup APIs stay unregistered.
class ChromorphActionAPIProvider
    : public extensions::ExtensionsBrowserAPIProvider {
 public:
  ChromorphActionAPIProvider() = default;
  ~ChromorphActionAPIProvider() override = default;

  void RegisterExtensionFunctions(
      ExtensionFunctionRegistry* registry) override {
#define CHROMORPH_REGISTER_ACTION_FUNCTION(name, cls, histogram)          \
  registry->Register(ExtensionFunctionRegistry::FactoryEntry(             \
      &NewExtensionFunction<extensions::cls>, name,                       \
      extensions::functions::histogram))

    CHROMORPH_REGISTER_ACTION_FUNCTION("action.setIcon",
                                       ExtensionActionSetIconFunction,
                                       ACTION_SETICON);
    CHROMORPH_REGISTER_ACTION_FUNCTION("action.getPopup",
                                       ExtensionActionGetPopupFunction,
                                       ACTION_GETPOPUP);
    CHROMORPH_REGISTER_ACTION_FUNCTION("action.setPopup",
                                       ExtensionActionSetPopupFunction,
                                       ACTION_SETPOPUP);
    CHROMORPH_REGISTER_ACTION_FUNCTION("action.getTitle",
                                       ExtensionActionGetTitleFunction,
                                       ACTION_GETTITLE);
    CHROMORPH_REGISTER_ACTION_FUNCTION("action.setTitle",
                                       ExtensionActionSetTitleFunction,
                                       ACTION_SETTITLE);
    CHROMORPH_REGISTER_ACTION_FUNCTION("action.getBadgeText",
                                       ExtensionActionGetBadgeTextFunction,
                                       ACTION_GETBADGETEXT);
    CHROMORPH_REGISTER_ACTION_FUNCTION("action.setBadgeText",
                                       ExtensionActionSetBadgeTextFunction,
                                       ACTION_SETBADGETEXT);
    CHROMORPH_REGISTER_ACTION_FUNCTION(
        "action.getBadgeBackgroundColor",
        ExtensionActionGetBadgeBackgroundColorFunction,
        ACTION_GETBADGEBACKGROUNDCOLOR);
    CHROMORPH_REGISTER_ACTION_FUNCTION(
        "action.setBadgeBackgroundColor",
        ExtensionActionSetBadgeBackgroundColorFunction,
        ACTION_SETBADGEBACKGROUNDCOLOR);
    CHROMORPH_REGISTER_ACTION_FUNCTION("action.getBadgeTextColor",
                                       ActionGetBadgeTextColorFunction,
                                       ACTION_GETBADGETEXTCOLOR);
    CHROMORPH_REGISTER_ACTION_FUNCTION("action.setBadgeTextColor",
                                       ActionSetBadgeTextColorFunction,
                                       ACTION_SETBADGETEXTCOLOR);
    CHROMORPH_REGISTER_ACTION_FUNCTION("action.enable",
                                       ExtensionActionShowFunction,
                                       ACTION_ENABLE);
    CHROMORPH_REGISTER_ACTION_FUNCTION("action.disable",
                                       ExtensionActionHideFunction,
                                       ACTION_DISABLE);
    CHROMORPH_REGISTER_ACTION_FUNCTION("action.isEnabled",
                                       ActionIsEnabledFunction,
                                       ACTION_ISENABLED);

    CHROMORPH_REGISTER_ACTION_FUNCTION("browserAction.setIcon",
                                       ExtensionActionSetIconFunction,
                                       BROWSERACTION_SETICON);
    CHROMORPH_REGISTER_ACTION_FUNCTION("browserAction.getPopup",
                                       ExtensionActionGetPopupFunction,
                                       BROWSERACTION_GETPOPUP);
    CHROMORPH_REGISTER_ACTION_FUNCTION("browserAction.setPopup",
                                       ExtensionActionSetPopupFunction,
                                       BROWSERACTION_SETPOPUP);
    CHROMORPH_REGISTER_ACTION_FUNCTION("browserAction.getTitle",
                                       ExtensionActionGetTitleFunction,
                                       BROWSERACTION_GETTITLE);
    CHROMORPH_REGISTER_ACTION_FUNCTION("browserAction.setTitle",
                                       ExtensionActionSetTitleFunction,
                                       BROWSERACTION_SETTITLE);
    CHROMORPH_REGISTER_ACTION_FUNCTION("browserAction.getBadgeText",
                                       ExtensionActionGetBadgeTextFunction,
                                       BROWSERACTION_GETBADGETEXT);
    CHROMORPH_REGISTER_ACTION_FUNCTION("browserAction.setBadgeText",
                                       ExtensionActionSetBadgeTextFunction,
                                       BROWSERACTION_SETBADGETEXT);
    CHROMORPH_REGISTER_ACTION_FUNCTION(
        "browserAction.getBadgeBackgroundColor",
        ExtensionActionGetBadgeBackgroundColorFunction,
        BROWSERACTION_GETBADGEBACKGROUNDCOLOR);
    CHROMORPH_REGISTER_ACTION_FUNCTION(
        "browserAction.setBadgeBackgroundColor",
        ExtensionActionSetBadgeBackgroundColorFunction,
        BROWSERACTION_SETBADGEBACKGROUNDCOLOR);
    CHROMORPH_REGISTER_ACTION_FUNCTION("browserAction.enable",
                                       ExtensionActionShowFunction,
                                       BROWSERACTION_ENABLE);
    CHROMORPH_REGISTER_ACTION_FUNCTION("browserAction.disable",
                                       ExtensionActionHideFunction,
                                       BROWSERACTION_DISABLE);

    CHROMORPH_REGISTER_ACTION_FUNCTION("pageAction.show",
                                       ExtensionActionShowFunction,
                                       PAGEACTION_SHOW);
    CHROMORPH_REGISTER_ACTION_FUNCTION("pageAction.hide",
                                       ExtensionActionHideFunction,
                                       PAGEACTION_HIDE);
    CHROMORPH_REGISTER_ACTION_FUNCTION("pageAction.setIcon",
                                       ExtensionActionSetIconFunction,
                                       PAGEACTION_SETICON);
    CHROMORPH_REGISTER_ACTION_FUNCTION("pageAction.setTitle",
                                       ExtensionActionSetTitleFunction,
                                       PAGEACTION_SETTITLE);
    CHROMORPH_REGISTER_ACTION_FUNCTION("pageAction.setPopup",
                                       ExtensionActionSetPopupFunction,
                                       PAGEACTION_SETPOPUP);
    CHROMORPH_REGISTER_ACTION_FUNCTION("pageAction.getTitle",
                                       ExtensionActionGetTitleFunction,
                                       PAGEACTION_GETTITLE);
    CHROMORPH_REGISTER_ACTION_FUNCTION("pageAction.getPopup",
                                       ExtensionActionGetPopupFunction,
                                       PAGEACTION_GETPOPUP);

#undef CHROMORPH_REGISTER_ACTION_FUNCTION
  }
};

// The runtime API surface that a standalone extensions runtime can offer. All
// update/restart/reload requests are refused because there is no updater and
// no browser UI to reload into.
class ChromorphRuntimeAPIDelegate : public extensions::RuntimeAPIDelegate {
 public:
  ChromorphRuntimeAPIDelegate() = default;
  ~ChromorphRuntimeAPIDelegate() override = default;

  void AddUpdateObserver(extensions::UpdateObserver* observer) override {}
  void RemoveUpdateObserver(extensions::UpdateObserver* observer) override {}
  void ReloadExtension(const extensions::ExtensionId& extension_id) override {}
  bool CheckForUpdates(const extensions::ExtensionId& extension_id,
                       UpdateCheckCallback callback) override {
    return false;
  }
  void OpenURL(const GURL& uninstall_url) override {}
  void OpenOptionsPage(const extensions::Extension* extension,
                       content::BrowserContext* context,
                       base::OnceCallback<void(bool)> callback) override {
    OpenExtensionOptions(context, extension, std::move(callback));
  }
  bool GetPlatformInfo(
      extensions::api::runtime::PlatformInfo* info) override {
    info->os = extensions::api::runtime::PlatformOs::kAndroid;
    info->arch = extensions::api::runtime::PlatformArch::kArm64;
    return true;
  }
  bool RestartDevice(std::string* error_message) override { return false; }
};

class ChromorphKioskDelegate : public extensions::KioskDelegate {
 public:
  ChromorphKioskDelegate() = default;
  ~ChromorphKioskDelegate() override = default;

  bool IsAutoLaunchedKioskApp(
      const extensions::ExtensionId& id) const override {
    return false;
  }
};

// ExtensionHost is only created for persistent background pages, offscreen
// documents and extension popups. The standalone runtime has no UI and grants
// no capture devices, so every embedder-dependent operation is refused rather
// than forwarded to a second browser.
class ChromorphExtensionHostDelegate : public extensions::ExtensionHostDelegate {
 public:
  ChromorphExtensionHostDelegate() = default;
  ~ChromorphExtensionHostDelegate() override = default;

  void OnExtensionHostCreated(content::WebContents* web_contents) override {}

  void CreateTab(std::unique_ptr<content::WebContents> web_contents,
                 const GURL& target_url,
                 const extensions::ExtensionId& extension_id,
                 ui::mojom::WindowOpenDisposition disposition,
                 const blink::mojom::WindowFeatures& window_features,
                 bool user_gesture) override {}

  void ProcessMediaAccessRequest(
      content::WebContents* web_contents,
      const content::MediaStreamRequest& request,
      content::MediaResponseCallback callback,
      const extensions::Extension* extension) override {
    std::move(callback).Run(
        blink::mojom::StreamDevicesSet(),
        blink::mojom::MediaStreamRequestResult::PERMISSION_DENIED, nullptr);
  }

  bool CheckMediaAccessPermission(
      content::RenderFrameHost* render_frame_host,
      const url::Origin& security_origin,
      blink::mojom::MediaStreamType type,
      const extensions::Extension* extension) override {
    return false;
  }

  content::PictureInPictureResult EnterPictureInPicture(
      content::WebContents* web_contents) override {
    return content::PictureInPictureResult::kNotSupported;
  }

  void ExitPictureInPicture() override {}
};

// The base ExtensionsAPIClient returns nullptr from
// GetWebstorePrivateAPIDelegate(), but webstore_private_api.cc dereferences it
// unconditionally while the keyed-service factory graph is built (see
// PendingApprovalsShutdownNotifierFactory). The standalone runtime has no Web
// Store install flow, so this delegate declares no dependencies and refuses
// every embedder-backed operation.
class ChromorphWebstorePrivateAPIDelegate
    : public extensions::WebstorePrivateAPIDelegate {
 public:
  ChromorphWebstorePrivateAPIDelegate() = default;
  ~ChromorphWebstorePrivateAPIDelegate() override = default;

  std::vector<::KeyedServiceBaseFactory*> GetWebStoreAPIFactoryDependencies()
      override {
    return {};
  }

  extensions::ExtensionAllowlist* GetExtensionAllowlist(
      content::BrowserContext* context) override {
    return nullptr;
  }

  signin::IdentityManager* GetIdentityManager(
      content::BrowserContext* context) override {
    return nullptr;
  }

  void ShowExtensionInstallBlockedDialog(
      content::WebContents* web_contents,
      const extensions::Extension* extension,
      const std::u16string& custom_error_message,
      const gfx::ImageSkia& icon,
      base::OnceClosure done_callback) override {
    if (done_callback) {
      std::move(done_callback).Run();
    }
  }

  void ShowExtensionInstallFrictionDialog(
      content::WebContents* web_contents,
      base::OnceCallback<void(bool)> callback) override {
    std::move(callback).Run(false);
  }

#if BUILDFLAG(IS_ANDROID)
  void ShowExtensionInstallAskParentDialog(
      content::WebContents* web_contents,
      base::OnceClosure cancel_callback,
      base::OnceClosure approve_callback) override {
    if (cancel_callback) {
      std::move(cancel_callback).Run();
    }
  }
#endif  // BUILDFLAG(IS_ANDROID)

  void ReportFrictionAcceptedEvent(
      content::BrowserContext* context) override {}

#if BUILDFLAG(SAFE_BROWSING_AVAILABLE)
  bool IsSafeBrowsingEnabledAndReady(
      content::BrowserContext* context) override {
    return false;
  }

  safe_browsing::SafeBrowsingNavigationObserverManager*
  GetSafeBrowsingNavigationObserverManager(
      content::BrowserContext* context) override {
    return nullptr;
  }
#endif  // BUILDFLAG(SAFE_BROWSING_AVAILABLE)

  std::unique_ptr<enterprise_promotion::PromotionEligibilityChecker>
  CreatePromotionEligibilityChecker(content::BrowserContext* context,
                                    bool dismissed_banner_pref,
                                    bool feature_enabled) override {
    return nullptr;
  }
};

// MessageService asks its embedder for tab and native-messaging support
// through this delegate. The standalone runtime owns no browser tabs and no
// native-messaging hosts, but MessageService dereferences the delegate
// unconditionally in OpenChannelToExtension(), so the base class' nullptr is
// not an option. The host<->extension channel itself is a native-app endpoint
// opened by NativeRuntimeMessage(); the null answers below only keep
// MessageService away from product-only delegate paths.
class ChromorphMessagingDelegate : public extensions::MessagingDelegate {
 public:
  std::unique_ptr<extensions::MessagePort> CreateRemoteTabReceiver(
      content::BrowserContext* context, const extensions::ExtensionId& id,
      const extensions::PortId& port, int tab, int frame,
      const std::string& document, extensions::mojom::ChannelType type) override {
    return HostContentReceiver(context, id, port, tab, frame, document, type);
  }

  ChromorphMessagingDelegate() = default;
  ~ChromorphMessagingDelegate() override = default;

  PolicyPermission IsNativeMessagingHostAllowed(
      content::BrowserContext* browser_context,
      const std::string& native_host_name) override {
    // No host application is installed beside the runtime, so an extension
    // must not be able to reach an arbitrary Android package through
    // runtime.connectNative.
    return PolicyPermission::DISALLOW;
  }

  std::optional<base::DictValue> MaybeGetTabInfo(
      content::WebContents* web_contents) override {
    return std::nullopt;
  }

  content::WebContents* GetWebContentsByTabId(
      content::BrowserContext* browser_context,
      int tab_id) override {
    return nullptr;
  }

  std::unique_ptr<extensions::MessagePort> CreateReceiverForNativeApp(
      content::BrowserContext* browser_context,
      base::WeakPtr<extensions::MessagePort::ChannelDelegate> channel_delegate,
      content::RenderFrameHost* source,
      const extensions::ExtensionId& extension_id,
      const extensions::PortId& receiver_port_id,
      const std::string& native_app_name,
      bool allow_user_level,
      const extensions::SigningCertificates& android_certificates,
      std::string* error_out) override {
    if (error_out) {
      *error_out =
          "native messaging hosts are not available in the extension runtime";
    }
    return nullptr;
  }

  void QueryIncognitoConnectability(
      content::BrowserContext* context,
      const extensions::Extension* extension,
      content::WebContents* web_contents,
      const GURL& url,
      base::OnceCallback<void(bool)> callback) override {
    std::move(callback).Run(false);
  }
};

// Android-only extraction from chrome/browser/extensions/api/font_settings/
// font_settings_api.cc. The normal extension dispatcher enforces the API
// feature, context and fontSettings permission before Run().
class FontSettingsGetFontListFunction final : public ExtensionFunction {
 public:
  DECLARE_EXTENSION_FUNCTION("fontSettings.getFontList", FONTSETTINGS_GETFONTLIST)

  ResponseAction Run() override {
    return RespondNow(WithArguments(GetAndroidFontFamilyList()));
  }

 private:
  ~FontSettingsGetFontListFunction() override = default;

  static base::ListValue GetAndroidFontFamilyList() {
    base::ListValue result;
    static constexpr std::string_view kFamilyNames[] = {
        "sans-serif", "serif", "monospace", "cursive"};
    for (const auto& name : kFamilyNames) {
      base::DictValue font_entry;
      font_entry.Set("fontId", name);
      font_entry.Set("displayName", name);
      result.Append(std::move(font_entry));
    }
    return result;
  }
};

// Registers the chrome.developerPrivate functions the upstream
// chrome://extensions page calls. The implementations are the middle-layer
// port in chromorph_developer_private.cc; the feature matches
// developer_private.json's "contexts": ["webui"], so only chrome://extensions
// pages can call them.
class ChromorphDeveloperPrivateAPIProvider
    : public extensions::ExtensionsBrowserAPIProvider {
 public:
  ChromorphDeveloperPrivateAPIProvider() = default;
  ~ChromorphDeveloperPrivateAPIProvider() override = default;

  void RegisterExtensionFunctions(ExtensionFunctionRegistry* registry) override {
    RegisterDeveloperPrivateFunctions(registry);
    RegisterTabsQuery(registry);
    registry->RegisterFunction<FontSettingsGetFontListFunction>();
  }
};

class ChromorphExtensionsAPIClient : public extensions::ExtensionsAPIClient {
 public:
  ChromorphExtensionsAPIClient()
      : webstore_private_api_delegate_(
            std::make_unique<ChromorphWebstorePrivateAPIDelegate>()) {}
  ~ChromorphExtensionsAPIClient() override = default;

  extensions::WebstorePrivateAPIDelegate* GetWebstorePrivateAPIDelegate()
      override {
    return webstore_private_api_delegate_.get();
  }

  extensions::MessagingDelegate* GetMessagingDelegate() override {
    if (!messaging_delegate_) {
      messaging_delegate_ = std::make_unique<ChromorphMessagingDelegate>();
    }
    return messaging_delegate_.get();
  }

  void AddAdditionalValueStoreCaches(
      content::BrowserContext* context,
      const scoped_refptr<value_store::ValueStoreFactory>& factory,
      extensions::SettingsChangedCallback observer,
      std::map<extensions::settings_namespace::Namespace,
               raw_ptr<extensions::ValueStoreCache, CtnExperimental>>* caches)
      override {
    (*caches)[extensions::settings_namespace::SYNC] =
        new extensions::SyncValueStoreCache(factory, std::move(observer),
                                            context->GetPath());
  }

  // ManagementAPI takes unique ownership of this factory result. Each new
  // BrowserContext needs its own delegate, even on same-process rebind.
  extensions::ManagementAPIDelegate* CreateManagementAPIDelegate()
      const override {
    return new ChromorphManagementAPIDelegate();
  }

 private:
  std::unique_ptr<ChromorphWebstorePrivateAPIDelegate>
      webstore_private_api_delegate_;
  std::unique_ptr<extensions::MessagingDelegate> messaging_delegate_;
};

// The standalone runtime has no enterprise policy or extension management
// layer. PermissionsUpdater::InitializePermissions() unconditionally
// dereferences this client, so return a permissive no-policy implementation
// instead of the base-class nullptr.
class ChromorphExtensionManagementClient
    : public extensions::ExtensionManagementClient {
 public:
  ChromorphExtensionManagementClient() = default;
  ~ChromorphExtensionManagementClient() override = default;

  bool UpdatesFromWebstore(
      const extensions::Extension& extension) override {
    return extension.from_webstore();
  }

  bool IsInstallationExplicitlyAllowed(
      const extensions::ExtensionId& id) override {
    return false;
  }

  bool IsForceInstalledInLowTrustEnvironment(
      const extensions::Extension& extension) override {
    return false;
  }

  const extensions::URLPatternSet& GetPolicyBlockedHosts(
      const extensions::Extension* extension) override {
    return empty_hosts_;
  }

  const extensions::URLPatternSet& GetPolicyAllowedHosts(
      const extensions::Extension* extension) override {
    return empty_hosts_;
  }

  bool UsesDefaultPolicyHostRestrictions(
      const extensions::Extension* extension) override {
    return true;
  }

  bool BlocklistedByDefault() const override { return false; }

  GURL GetEffectiveUpdateURL(const extensions::Extension& extension) override {
    return GURL();
  }

  bool IsAllowedManifestType(
      extensions::Manifest::Type manifest_type,
      const std::string& extension_id) const override {
    return true;
  }

  extensions::ManagedInstallationMode GetInstallationMode(
      const extensions::Extension* extension) override {
    return extensions::ManagedInstallationMode::kAllowed;
  }

  extensions::ManagedInstallationMode GetInstallationMode(
      const extensions::ExtensionId& extension_id,
      const std::string& update_url) override {
    return extensions::ManagedInstallationMode::kAllowed;
  }

  bool IsInstallationExplicitlyBlocked(
      const extensions::ExtensionId& id) override {
    return false;
  }

  const std::string BlockedInstallMessage(
      const extensions::ExtensionId& id) override {
    return std::string();
  }

  bool IsPermissionSetAllowed(
      const extensions::Extension* extension,
      const extensions::PermissionSet& perms) override {
    return true;
  }

  bool IsPermissionSetAllowed(
      const extensions::ExtensionId& extension_id,
      const std::string& update_url,
      const extensions::PermissionSet& perms) override {
    return true;
  }

 private:
  extensions::URLPatternSet empty_hosts_;
};

class ChromorphProcessManagerDelegate
    : public extensions::ProcessManagerDelegate {
 public:
  ChromorphProcessManagerDelegate() = default;
  ~ChromorphProcessManagerDelegate() override = default;

  bool AreBackgroundPagesAllowedForContext(
      content::BrowserContext* context) const override {
    return true;
  }

  bool IsExtensionBackgroundPageAllowed(
      content::BrowserContext* context,
      const extensions::Extension& extension) const override {
    return true;
  }

  bool DeferCreatingStartupBackgroundHosts(
      content::BrowserContext* context) const override {
    return false;
  }
};

}  // namespace

ChromorphExtensionsBrowserClient::ChromorphExtensionsBrowserClient()
    : api_client_(std::make_unique<ChromorphExtensionsAPIClient>()),
      extension_cache_(std::make_unique<extensions::NullExtensionCache>()),
      safe_browsing_delegate_(
          std::make_unique<extensions::SafeBrowsingDelegate>()),
      kiosk_delegate_(std::make_unique<ChromorphKioskDelegate>()),
      process_manager_delegate_(
          std::make_unique<ChromorphProcessManagerDelegate>()),
      extension_management_client_(
          std::make_unique<ChromorphExtensionManagementClient>()) {
  // Registers the generated chrome.* functions shared by every extensions
  // embedder. Without this, an extension can load but no API function exists.
  AddAPIProvider(
      std::make_unique<extensions::CoreExtensionsBrowserAPIProvider>());
  AddAPIProvider(std::make_unique<ChromorphActionAPIProvider>());
  AddAPIProvider(std::make_unique<ChromorphWebstoreAPIProvider>());
  AddAPIProvider(std::make_unique<ChromorphDeveloperPrivateAPIProvider>());
  InstallHostScriptExecutor();
}

ChromorphExtensionsBrowserClient::~ChromorphExtensionsBrowserClient() =
    default;

void ChromorphExtensionsBrowserClient::SetMainContext(
    content::BrowserContext* context) {
  DCHECK(!main_context_);
  DCHECK(context);
  DCHECK(!context->IsOffTheRecord());
  main_context_ = context;
}

void ChromorphExtensionsBrowserClient::DetachContextObservers() {
  // The router observes keyed services owned by the context; it must go first.
  developer_private_event_router_.reset();
  // The trackers observe the ExtensionRegistry and the blocklist keeps a raw
  // pointer to the context; both must go before the profile is destroyed.
  install_stage_tracker_.reset();
  install_tracker_.reset();
  blocklist_.reset();
}

void ChromorphExtensionsBrowserClient::ClearMainContext() {
  main_context_ = nullptr;
}

void ChromorphExtensionsBrowserClient::StartDeveloperPrivateEventRouter() {
  if (!main_context_ || developer_private_event_router_) {
    return;
  }
  developer_private_event_router_ =
      std::make_unique<ChromorphDeveloperPrivateEventRouter>(main_context_);
}

void ChromorphExtensionsBrowserClient::Init() {}

bool ChromorphExtensionsBrowserClient::IsShuttingDown() {
  return false;
}

bool ChromorphExtensionsBrowserClient::AreExtensionsDisabled(
    const base::CommandLine& command_line,
    content::BrowserContext* context) {
  return command_line.HasSwitch(extensions::switches::kDisableExtensions);
}

bool ChromorphExtensionsBrowserClient::IsValidContext(void* context) {
  return static_cast<content::BrowserContext*>(context) == main_context_;
}

bool ChromorphExtensionsBrowserClient::IsSameContext(
    content::BrowserContext* first,
    content::BrowserContext* second) {
  return first == second;
}

bool ChromorphExtensionsBrowserClient::HasOffTheRecordContext(
    content::BrowserContext* context) {
  return false;
}

content::BrowserContext*
ChromorphExtensionsBrowserClient::GetOffTheRecordContext(
    content::BrowserContext* context) {
  return nullptr;
}

content::BrowserContext* ChromorphExtensionsBrowserClient::GetOriginalContext(
    content::BrowserContext* context) {
  return main_context_;
}

content::BrowserContext*
ChromorphExtensionsBrowserClient::GetContextRedirectedToOriginal(
    content::BrowserContext* context) {
  return main_context_;
}

content::BrowserContext*
ChromorphExtensionsBrowserClient::GetContextRedirectedToOriginalWithoutAshInternals(
    content::BrowserContext* context) {
  return main_context_;
}

content::BrowserContext* ChromorphExtensionsBrowserClient::GetContextOwnInstance(
    content::BrowserContext* context) {
  return context;
}

content::BrowserContext*
ChromorphExtensionsBrowserClient::GetContextForOriginalOnly(
    content::BrowserContext* context) {
  return context->IsOffTheRecord() ? nullptr : context;
}

bool ChromorphExtensionsBrowserClient::AreExtensionsDisabledForContext(
    content::BrowserContext* context) {
  return false;
}

bool ChromorphExtensionsBrowserClient::IsGuestSession(
    content::BrowserContext* context) const {
  return false;
}

bool ChromorphExtensionsBrowserClient::IsExtensionIncognitoEnabled(
    const extensions::ExtensionId& extension_id,
    content::BrowserContext* context) const {
  return false;
}

bool ChromorphExtensionsBrowserClient::IsExtensionIncognitoEnabled(
    const extensions::Extension* extension,
    content::BrowserContext* context) const {
  return false;
}

bool ChromorphExtensionsBrowserClient::CanExtensionCrossIncognito(
    const extensions::Extension* extension,
    content::BrowserContext* context) const {
  return false;
}

extensions::BrowserContextLifetimeTracker*
ChromorphExtensionsBrowserClient::GetBrowserContextLifetimeTracker() {
  return nullptr;
}

base::FilePath ChromorphExtensionsBrowserClient::GetBundleResourcePath(
    const network::ResourceRequest& request,
    const base::FilePath& extension_resources_path,
    int* resource_id) const {
  *resource_id = 0;
  return base::FilePath();
}

void ChromorphExtensionsBrowserClient::LoadResourceFromResourceBundle(
    const network::ResourceRequest& request,
    mojo::PendingReceiver<network::mojom::URLLoader> loader,
    const base::FilePath& resource_relative_path,
    int resource_id,
    scoped_refptr<net::HttpResponseHeaders> headers,
    mojo::PendingRemote<network::mojom::URLLoaderClient> client,
    content::BrowserContext* browser_context) {
  // Component extension resources are not part of this runtime yet.
}

bool ChromorphExtensionsBrowserClient::AllowCrossRendererResourceLoad(
    const network::ResourceRequest& request,
    network::mojom::RequestDestination destination,
    ui::PageTransition page_transition,
    content::ChildProcessId child_id,
    bool is_incognito,
    const extensions::Extension* extension,
    const extensions::ExtensionSet& extensions,
    const extensions::ProcessMap& process_map,
    const GURL& upstream_url) {
  return false;
}

void ChromorphExtensionsBrowserClient::GetEarlyExtensionPrefsObservers(
    content::BrowserContext* context,
    std::vector<extensions::EarlyExtensionPrefsObserver*>* observers) const {}

extensions::ProcessManagerDelegate*
ChromorphExtensionsBrowserClient::GetProcessManagerDelegate() const {
  return process_manager_delegate_.get();
}

mojo::PendingRemote<network::mojom::URLLoaderFactory>
ChromorphExtensionsBrowserClient::GetControlledFrameEmbedderURLLoader(
    const url::Origin& app_origin,
    content::FrameTreeNodeId frame_tree_node_id,
    content::BrowserContext* browser_context) {
  return mojo::PendingRemote<network::mojom::URLLoaderFactory>();
}

std::unique_ptr<extensions::ExtensionHostDelegate>
ChromorphExtensionsBrowserClient::CreateExtensionHostDelegate() {
  return std::make_unique<ChromorphExtensionHostDelegate>();
}

bool ChromorphExtensionsBrowserClient::DidVersionUpdate(
    content::BrowserContext* context) {
  return false;
}

void ChromorphExtensionsBrowserClient::PermitExternalProtocolHandler() {}

bool ChromorphExtensionsBrowserClient::IsInDemoMode() {
  return false;
}

bool ChromorphExtensionsBrowserClient::IsScreensaverInDemoMode(
    const std::string& app_id) {
  return false;
}

bool ChromorphExtensionsBrowserClient::IsRunningInForcedAppMode() {
  return false;
}

bool ChromorphExtensionsBrowserClient::IsAppModeForcedForApp(
    const extensions::ExtensionId& id) {
  return false;
}

bool ChromorphExtensionsBrowserClient::IsLoggedInAsPublicAccount() {
  return false;
}

extensions::ExtensionSystemProvider*
ChromorphExtensionsBrowserClient::GetExtensionSystemFactory() {
  return ChromorphExtensionSystemFactory::GetInstance();
}

void ChromorphExtensionsBrowserClient::RegisterBrowserInterfaceBindersForFrame(
    mojo::BinderMapWithContext<content::RenderFrameHost*>* binder_map,
    content::RenderFrameHost* render_frame_host,
    const extensions::Extension* extension) const {}

std::unique_ptr<extensions::RuntimeAPIDelegate>
ChromorphExtensionsBrowserClient::CreateRuntimeAPIDelegate(
    content::BrowserContext* context) const {
  return std::make_unique<ChromorphRuntimeAPIDelegate>();
}

const extensions::ComponentExtensionResourceManager*
ChromorphExtensionsBrowserClient::GetComponentExtensionResourceManager() {
  return nullptr;
}

void ChromorphExtensionsBrowserClient::BroadcastEventToRenderers(
    extensions::events::HistogramValue histogram_value,
    const std::string& event_name,
    scoped_refptr<const extensions::EventArgs> args,
    bool dispatch_to_off_the_record_profiles) {}

extensions::ExtensionCache*
ChromorphExtensionsBrowserClient::GetExtensionCache() {
  return extension_cache_.get();
}

bool ChromorphExtensionsBrowserClient::IsBackgroundUpdateAllowed() {
  return false;
}

bool ChromorphExtensionsBrowserClient::IsMinBrowserVersionSupported(
    const std::string& min_version) {
  return true;
}

void ChromorphExtensionsBrowserClient::CreateExtensionWebContentsObserver(
    content::WebContents* web_contents) {
  ChromorphExtensionWebContentsObserver::CreateForWebContents(web_contents);
}

extensions::ExtensionWebContentsObserver*
ChromorphExtensionsBrowserClient::GetExtensionWebContentsObserver(
    content::WebContents* web_contents) {
  return ChromorphExtensionWebContentsObserver::FromWebContents(web_contents);
}

extensions::KioskDelegate* ChromorphExtensionsBrowserClient::GetKioskDelegate() {
  return kiosk_delegate_.get();
}

extensions::SafeBrowsingDelegate*
ChromorphExtensionsBrowserClient::GetSafeBrowsingDelegate() {
  return safe_browsing_delegate_.get();
}

extensions::ExtensionManagementClient*
ChromorphExtensionsBrowserClient::GetExtensionManagementClient(
    content::BrowserContext* context) {
  return extension_management_client_.get();
}

std::unique_ptr<extensions::ScopedBrowserContextKeepAlive>
ChromorphExtensionsBrowserClient::CreateUpdaterKeepAlive(
    content::BrowserContext* context) {
  return CreateChromorphKeepAlive(context);
}

std::unique_ptr<extensions::ScopedBrowserContextKeepAlive>
ChromorphExtensionsBrowserClient::CreateCrxInstallerKeepAlive(
    content::BrowserContext* context) {
  return CreateChromorphKeepAlive(context);
}

extensions::Blocklist* ChromorphExtensionsBrowserClient::GetBlocklist(
    content::BrowserContext* context) {
  if (!context || context != main_context_) {
    return nullptr;
  }
  // The constructor is safe without Safe Browsing: BlocklistStateFetcher is
  // only created when a database manager exists, and IsBlocklisted answers
  // NOT_BLOCKLISTED from an empty map when there is none.
  if (!blocklist_) {
    blocklist_ = std::make_unique<extensions::Blocklist>(context);
  }
  return blocklist_.get();
}

extensions::InstallTracker* ChromorphExtensionsBrowserClient::GetInstallTracker(
    content::BrowserContext* context) {
  if (!context || context != main_context_) {
    return nullptr;
  }
  if (!install_tracker_) {
    install_tracker_ = std::make_unique<extensions::InstallTracker>(
        context, extensions::ExtensionPrefs::Get(context));
  }
  return install_tracker_.get();
}

extensions::InstallStageTracker*
ChromorphExtensionsBrowserClient::GetInstallStageTracker(
    content::BrowserContext* context) {
  if (!context || context != main_context_) {
    return nullptr;
  }
  if (!install_stage_tracker_) {
    install_stage_tracker_ =
        std::make_unique<extensions::InstallStageTracker>(context);
  }
  return install_stage_tracker_.get();
}

std::string ChromorphExtensionsBrowserClient::GetApplicationLocale() {
  auto locale = base::CommandLine::ForCurrentProcess()->GetSwitchValueASCII(
      switches::kLang);
  return locale.empty() ? "en-US" : locale;
}

}  // namespace chromorph
