// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#include "engine/extension_apk/chromorph_extension_info_generator.h"

#include <algorithm>
#include <memory>
#include <string>
#include <utility>
#include <vector>

#include "base/functional/bind.h"
#include "base/location.h"
#include "base/notreached.h"
#include "base/strings/utf_string_conversions.h"
#include "base/task/single_thread_task_runner.h"
#include "chrome/common/extensions/manifest_handlers/app_launch_info.h"
#include "chrome/grit/generated_resources.h"
#include "engine/extension_apk/chromorph_extensions_ui.h"
#include "extensions/browser/blocklist_extension_prefs.h"
#include "extensions/browser/blocklist_state.h"
#include "extensions/browser/disable_reason.h"
#include "extensions/browser/extension_action_manager.h"
#include "extensions/browser/extension_prefs.h"
#include "extensions/browser/extension_registry.h"
#include "extensions/browser/extension_system.h"
#include "extensions/browser/extension_util.h"
#include "extensions/browser/icon_util.h"
#include "extensions/browser/image_loader.h"
#include "extensions/browser/management_policy.h"
#include "extensions/browser/path_util.h"
#include "extensions/browser/permissions/scripting_permissions_modifier.h"
#include "extensions/browser/permissions/site_permissions_helper.h"
#include "extensions/browser/permissions_manager.h"
#include "extensions/browser/pref_types.h"
#include "extensions/browser/ui_util.h"
#include "extensions/browser/user_script_manager.h"
#include "extensions/browser/warning_service.h"
#include "extensions/common/constants.h"
#include "extensions/common/extension_set.h"
#include "extensions/common/install_warning.h"
#include "extensions/common/manifest.h"
#include "extensions/common/manifest_handlers/description_info.h"
#include "extensions/common/manifest_handlers/icons_handler.h"
#include "extensions/common/manifest_handlers/manifest_url_handlers.h"
#include "extensions/common/manifest_handlers/offline_enabled_info.h"
#include "extensions/common/manifest_handlers/options_page_info.h"
#include "extensions/common/permissions/permission_message_provider.h"
#include "extensions/common/permissions/permission_set.h"
#include "extensions/common/permissions/permissions_data.h"
#include "ui/base/l10n/l10n_util.h"
#include "ui/gfx/geometry/size.h"
#include "ui/gfx/image/image.h"

namespace chromorph {

namespace {

namespace developer = extensions::api::developer_private;

// Given a Manifest::Type, converts it into its developer_private counterpart.
developer::ExtensionType GetExtensionType(extensions::Manifest::Type type) {
  switch (type) {
    case extensions::Manifest::Type::kExtension:
      return developer::ExtensionType::kExtension;
    case extensions::Manifest::Type::kTheme:
      return developer::ExtensionType::kTheme;
    case extensions::Manifest::Type::kHostedApp:
      return developer::ExtensionType::kHostedApp;
    case extensions::Manifest::Type::kLegacyPackagedApp:
      return developer::ExtensionType::kLegacyPackagedApp;
    case extensions::Manifest::Type::kPlatformApp:
      return developer::ExtensionType::kPlatformApp;
    case extensions::Manifest::Type::kSharedModule:
      return developer::ExtensionType::kSharedModule;
    case extensions::Manifest::Type::kChromeOSSystemExtension:
      return developer::ExtensionType::kExtension;
    default:
      NOTREACHED();
  }
}

// Returns `permissions` if non-null, or an empty PermissionSet otherwise.
std::unique_ptr<const extensions::PermissionSet> GetPermissionsOrEmpty(
    std::unique_ptr<const extensions::PermissionSet> permissions) {
  if (!permissions) {
    return std::make_unique<extensions::PermissionSet>();
  }
  return permissions;
}

// Creates the SpecificSiteControls list for the given granted/withheld
// permissions. Ported from the upstream generator.
std::vector<developer::SiteControl> GetSpecificSiteControls(
    const extensions::PermissionSet& granted_permissions,
    const extensions::PermissionSet& withheld_permissions) {
  std::vector<developer::SiteControl> controls;

  std::vector<URLPattern> distinct_granted =
      ChromorphExtensionInfoGenerator::GetDistinctHosts(
          granted_permissions.effective_hosts());
  std::vector<URLPattern> distinct_withheld =
      ChromorphExtensionInfoGenerator::GetDistinctHosts(
          withheld_permissions.effective_hosts());
  controls.reserve(distinct_granted.size() + distinct_withheld.size());

  for (auto& host : distinct_granted) {
    developer::SiteControl host_control;
    host_control.host = host.GetAsString();
    host_control.granted = true;
    controls.push_back(std::move(host_control));
  }
  for (auto& host : distinct_withheld) {
    developer::SiteControl host_control;
    host_control.host = host.GetAsString();
    host_control.granted = false;
    controls.push_back(std::move(host_control));
  }

  return controls;
}

// Creates a RuntimeHostPermissions object for the given extension's host
// permissions. Ported from the upstream generator.
developer::RuntimeHostPermissions CreateRuntimeHostPermissionsInfo(
    content::BrowserContext* browser_context,
    const extensions::Extension& extension) {
  developer::RuntimeHostPermissions runtime_host_permissions;

  extensions::ExtensionPrefs* extension_prefs =
      extensions::ExtensionPrefs::Get(browser_context);
  // "Effective" granted permissions are stored in different prefs, based on
  // whether host permissions are withheld.
  std::unique_ptr<const extensions::PermissionSet> granted_permissions;
  if (!extensions::PermissionsManager::Get(browser_context)
           ->HasWithheldHostPermissions(extension)) {
    granted_permissions = GetPermissionsOrEmpty(
        extension_prefs->GetGrantedPermissions(extension.id()));
    runtime_host_permissions.host_access = developer::HostAccess::kOnAllSites;
  } else {
    granted_permissions = GetPermissionsOrEmpty(
        extension_prefs->GetRuntimeGrantedPermissions(extension.id()));
    if (granted_permissions->effective_hosts().is_empty()) {
      runtime_host_permissions.host_access = developer::HostAccess::kOnClick;
    } else if (granted_permissions->ShouldWarnAllHosts(false)) {
      runtime_host_permissions.host_access = developer::HostAccess::kOnAllSites;
    } else {
      runtime_host_permissions.host_access =
          developer::HostAccess::kOnSpecificSites;
    }
  }

  runtime_host_permissions.hosts = GetSpecificSiteControls(
      *granted_permissions,
      extension.permissions_data()->withheld_permissions());
  constexpr bool kIncludeApiPermissions = false;
  runtime_host_permissions.has_all_hosts =
      extension.permissions_data()->withheld_permissions().ShouldWarnAllHosts(
          kIncludeApiPermissions) ||
      granted_permissions->ShouldWarnAllHosts(kIncludeApiPermissions);
  return runtime_host_permissions;
}

// Populates the `permissions` data for the given `extension`. Ported from the
// upstream generator.
void AddPermissionsInfo(content::BrowserContext* browser_context,
                        const extensions::Extension& extension,
                        developer::Permissions* permissions) {
  auto get_permission_messages = [](const extensions::PermissionMessages&
                                        messages) {
    std::vector<developer::Permission> permissions;
    permissions.reserve(messages.size());
    for (const extensions::PermissionMessage& message : messages) {
      permissions.push_back(developer::Permission());
      developer::Permission& permission_message = permissions.back();
      permission_message.message = base::UTF16ToUTF8(message.message());
      permission_message.submessages.reserve(message.submessages().size());
      for (const auto& submessage : message.submessages()) {
        permission_message.submessages.push_back(base::UTF16ToUTF8(submessage));
      }
    }
    return permissions;
  };

  extensions::PermissionsManager* permissions_manager =
      extensions::PermissionsManager::Get(browser_context);

  // Use granted permissions here to ensure that the info is populated with all
  // the permissions which, although not active, would be implicitly granted to
  // the extension if ever requested.
  extensions::ExtensionPrefs* extension_prefs =
      extensions::ExtensionPrefs::Get(browser_context);
  std::unique_ptr<const extensions::PermissionSet> granted_permissions =
      GetPermissionsOrEmpty(
          extension_prefs->GetGrantedPermissions(extension.id()));

  const extensions::PermissionMessageProvider* message_provider =
      extensions::PermissionMessageProvider::Get();

  bool enable_runtime_host_permissions =
      permissions_manager->CanAffectExtension(extension);

  if (!enable_runtime_host_permissions) {
    // Without runtime host permissions, everything goes into
    // simple_permissions.
    extensions::PermissionMessages all_messages =
        message_provider->GetPermissionMessages(
            message_provider->GetAllPermissionIDs(*granted_permissions,
                                                  extension.GetType()));
    permissions->simple_permissions = get_permission_messages(all_messages);
    return;
  }

  // With runtime host permissions, we separate out API permission messages
  // from host permissions.
  extensions::PermissionSet non_host_permissions(
      granted_permissions->apis().Clone(),
      granted_permissions->manifest_permissions().Clone(),
      extensions::URLPatternSet(), extensions::URLPatternSet());

  // Generate the messages for just the API (and manifest) permissions.
  extensions::PermissionMessages api_messages =
      message_provider->GetPermissionMessages(
          message_provider->GetAllPermissionIDs(non_host_permissions,
                                                extension.GetType()));
  permissions->simple_permissions = get_permission_messages(api_messages);

  permissions->runtime_host_permissions =
      CreateRuntimeHostPermissionsInfo(browser_context, extension);
}

}  // namespace

ChromorphExtensionInfoGenerator::ChromorphExtensionInfoGenerator(
    content::BrowserContext* browser_context)
    : browser_context_(browser_context),
      extension_prefs_(extensions::ExtensionPrefs::Get(browser_context)),
      image_loader_(extensions::ImageLoader::Get(browser_context)) {}

ChromorphExtensionInfoGenerator::~ChromorphExtensionInfoGenerator() = default;

void ChromorphExtensionInfoGenerator::FinishIfDone() {
  if (pending_image_loads_ != 0) {
    return;
  }
  // Don't call the callback re-entrantly.
  base::SingleThreadTaskRunner::GetCurrentDefault()->PostTask(
      FROM_HERE, base::BindOnce(std::move(callback_), std::move(list_)));
  list_.clear();
}

void ChromorphExtensionInfoGenerator::CreateExtensionInfo(
    const extensions::ExtensionId& id,
    ExtensionInfosCallback callback) {
  DCHECK(callback_.is_null() && list_.empty())
      << "Only a single generation can be running at a time!";
  callback_ = std::move(callback);

  auto* registry = extensions::ExtensionRegistry::Get(browser_context_);
  if (!registry) {
    FinishIfDone();
    return;
  }

  developer::ExtensionState state = developer::ExtensionState::kNone;
  const extensions::Extension* extension = nullptr;
  if ((extension = registry->enabled_extensions().GetByID(id)) != nullptr) {
    state = developer::ExtensionState::kEnabled;
  } else if ((extension = registry->disabled_extensions().GetByID(id)) !=
             nullptr) {
    state = developer::ExtensionState::kDisabled;
  } else if ((extension = registry->terminated_extensions().GetByID(id)) !=
             nullptr) {
    state = developer::ExtensionState::kTerminated;
  } else if ((extension = registry->blocklisted_extensions().GetByID(id)) !=
             nullptr) {
    state = developer::ExtensionState::kBlocklisted;
  }

  if (extension &&
      extensions::ui_util::ShouldDisplayInExtensionSettings(*extension)) {
    FillExtensionInfo(*extension, state, developer::ExtensionInfo());
  }

  FinishIfDone();
}

void ChromorphExtensionInfoGenerator::CreateExtensionsInfo(
    bool include_disabled,
    bool include_terminated,
    ExtensionInfosCallback callback) {
  DCHECK(callback_.is_null() && list_.empty())
      << "Only a single generation can be running at a time!";
  callback_ = std::move(callback);

  auto* registry = extensions::ExtensionRegistry::Get(browser_context_);
  if (!registry) {
    FinishIfDone();
    return;
  }

  auto add_to_list = [this](const extensions::ExtensionSet& extensions,
                            developer::ExtensionState state) {
    for (const scoped_refptr<const extensions::Extension>& extension :
         extensions) {
      if (extensions::ui_util::ShouldDisplayInExtensionSettings(*extension)) {
        FillExtensionInfo(*extension, state, developer::ExtensionInfo());
      }
    }
  };

  add_to_list(registry->enabled_extensions(),
              developer::ExtensionState::kEnabled);
  if (include_disabled) {
    add_to_list(registry->disabled_extensions(),
                developer::ExtensionState::kDisabled);
    add_to_list(registry->blocklisted_extensions(),
                developer::ExtensionState::kBlocklisted);
  }
  if (include_terminated) {
    add_to_list(registry->terminated_extensions(),
                developer::ExtensionState::kTerminated);
  }

  FinishIfDone();
}

// static
std::vector<URLPattern>
ChromorphExtensionInfoGenerator::GetDistinctHosts(
    const extensions::URLPatternSet& patterns) {
  std::vector<URLPattern> pathless_hosts;
  for (URLPattern pattern : patterns) {
    // Only full hosts can be added/removed through the page; always make the
    // path wildcard, matching the upstream implementation.
    pattern.SetPath("/*");
    pathless_hosts.push_back(std::move(pattern));
  }

  std::vector<URLPattern> distinct_hosts;
  for (const URLPattern& host : pathless_hosts) {
    bool consumed_by_other = false;
    for (const URLPattern& added_host : distinct_hosts) {
      if (added_host.Contains(host)) {
        consumed_by_other = true;
        break;
      }
    }
    if (consumed_by_other) {
      continue;
    }

    std::erase_if(distinct_hosts, [&host](const URLPattern& other) {
      return host.Contains(other);
    });

    distinct_hosts.push_back(host);
  }

  return distinct_hosts;
}

void ChromorphExtensionInfoGenerator::FillExtensionInfo(
    const extensions::Extension& extension,
    developer::ExtensionState state,
    developer::ExtensionInfo info) {
  DCHECK(extension_prefs_);

  // Blocklist text.
  int blocklist_text = -1;
  extensions::BitMapBlocklistState blocklist_state =
      extensions::blocklist_prefs::GetExtensionBlocklistState(extension.id(),
                                                              extension_prefs_);
  switch (blocklist_state) {
    case extensions::BitMapBlocklistState::BLOCKLISTED_MALWARE:
      blocklist_text = IDS_EXTENSIONS_BLOCKLISTED_MALWARE;
      break;
    case extensions::BitMapBlocklistState::BLOCKLISTED_SECURITY_VULNERABILITY:
      blocklist_text = IDS_EXTENSIONS_BLOCKLISTED_SECURITY_VULNERABILITY;
      break;
    case extensions::BitMapBlocklistState::BLOCKLISTED_CWS_POLICY_VIOLATION:
      blocklist_text = IDS_EXTENSIONS_BLOCKLISTED_CWS_POLICY_VIOLATION;
      break;
    case extensions::BitMapBlocklistState::BLOCKLISTED_POTENTIALLY_UNWANTED:
      blocklist_text = IDS_EXTENSIONS_BLOCKLISTED_POTENTIALLY_UNWANTED;
      break;
    case extensions::BitMapBlocklistState::NOT_BLOCKLISTED:
      break;
  }
  if (blocklist_text != -1) {
    info.blocklist_text = l10n_util::GetStringUTF8(blocklist_text);
  }

  // ControlledInfo. The runtime installs nothing through enterprise policy, so
  // only an explicit policy manifest location can trigger it.
  if (extensions::Manifest::IsPolicyLocation(extension.location())) {
    info.controlled_info.emplace();
    info.controlled_info->text =
        l10n_util::GetStringUTF8(IDS_EXTENSIONS_INSTALL_LOCATION_ENTERPRISE);
  }

  bool is_enabled = state == developer::ExtensionState::kEnabled;

  // Commands are intentionally empty: the standalone runtime has no
  // CommandService, so no extension can register a keyboard command.

  // Dependent extensions. Shared modules require SharedModuleService (a
  // chrome/browser factory); no runtime-installed extension can be a shared
  // module, so the list stays empty.

  info.description = extensions::DescriptionInfo::GetDescription(extension);

  // Disable reasons.
  extensions::DisableReasonSet disable_reasons =
      extension_prefs_->GetDisableReasons(extension.id());
  info.disable_reasons.suspicious_install =
      disable_reasons.contains(extensions::disable_reason::DISABLE_NOT_VERIFIED);
  info.disable_reasons.corrupt_install =
      disable_reasons.contains(extensions::disable_reason::DISABLE_CORRUPTED);
  info.disable_reasons.update_required = disable_reasons.contains(
      extensions::disable_reason::DISABLE_UPDATE_REQUIRED_BY_POLICY);
  info.disable_reasons.blocked_by_policy = disable_reasons.contains(
      extensions::disable_reason::DISABLE_BLOCKED_BY_POLICY);
  info.disable_reasons.reloading =
      disable_reasons.contains(extensions::disable_reason::DISABLE_RELOAD);
  info.disable_reasons.custodian_approval_required = disable_reasons.contains(
      extensions::disable_reason::DISABLE_CUSTODIAN_APPROVAL_REQUIRED);
  info.disable_reasons.parent_disabled_permissions = false;
  info.disable_reasons.published_in_store_required = disable_reasons.contains(
      extensions::disable_reason::DISABLE_PUBLISHED_IN_STORE_REQUIRED_BY_POLICY);
  info.disable_reasons.unsupported_manifest_version = disable_reasons.contains(
      extensions::disable_reason::DISABLE_UNSUPPORTED_MANIFEST_VERSION);
  info.disable_reasons.unsupported_developer_extension =
      disable_reasons.contains(
          extensions::disable_reason::DISABLE_UNSUPPORTED_DEVELOPER_EXTENSION);
  info.disable_reasons.disabled_by_another_extension = disable_reasons.contains(
      extensions::disable_reason::DISABLE_BY_ANOTHER_EXTENSION);
  if (info.disable_reasons.disabled_by_another_extension) {
    std::string id;
    extension_prefs_->ReadPrefAsString(
        extension.id(), extensions::kDisableReasonByExtensionId, &id);
    std::string name;
    if (!id.empty()) {
      const extensions::Extension* disabling_extension =
          extensions::ExtensionRegistry::Get(browser_context_)
              ->GetExtensionById(id, extensions::ExtensionRegistry::EVERYTHING);
      if (disabling_extension) {
        name = disabling_extension->short_name().empty()
                   ? disabling_extension->name()
                   : disabling_extension->short_name();
      }
    }
    if (!name.empty()) {
      info.disable_reasons.disabled_by_extension_name =
          base::UTF16ToUTF8(extensions::ui_util::GetFixupExtensionNameForUIDisplay(
              base::UTF8ToUTF16(name)));
    }
  }

  // Error collection: the runtime has no ErrorConsole. Report the feature as
  // unavailable rather than pretending errors are being collected.
  info.error_collection.is_enabled = false;
  info.error_collection.is_active = false;

  // File access.
  info.file_access.is_enabled =
      (extension.wants_file_access() ||
       extensions::Manifest::ShouldAlwaysAllowFileAccess(extension.location()));
  info.file_access.is_active =
      extensions::util::AllowFileAccess(extension.id(), browser_context_);
  info.file_access_pending_change = false;

  // Home page.
  info.home_page.url =
      extensions::ManifestURL::GetHomepageURL(&extension).spec();
  info.home_page.specified =
      extensions::ManifestURL::SpecifiedHomepageURL(&extension);

  info.manifest_home_page_url =
      extensions::ManifestURL::GetManifestHomePageURL(&extension).spec();
  info.web_store_url = extensions::ManifestURL::GetWebStoreURL(&extension).spec();

  info.id = extension.id();

  // Incognito access.
  info.incognito_access.is_enabled =
      extensions::util::CanBeIncognitoEnabled(&extension);
  info.incognito_access.is_active =
      extensions::util::IsIncognitoEnabled(extension.id(), browser_context_);
  info.incognito_access_pending_change = false;

  // User scripts toggle.
  info.user_scripts_access.is_enabled =
      extensions::UserScriptManager::IsUserScriptsAPIPermissionAvailable(
          extension);
  extensions::UserScriptManager* user_script_manager =
      extensions::ExtensionSystem::Get(browser_context_)->user_script_manager();
  if (user_script_manager) {
    info.user_scripts_access.is_active =
        user_script_manager->AreUserScriptsAllowed(extension);
  }

  // Install warnings, but only if unpacked and in developer mode (normal users
  // do not need to see these). The runtime has no error console, matching
  // error_console_enabled == false in the upstream condition.
  if (extensions::Manifest::IsUnpackedLocation(extension.location()) &&
      GetExtensionsUIDeveloperMode()) {
    for (const extensions::InstallWarning& warning :
         extension.install_warnings()) {
      info.install_warnings.push_back(warning.message);
    }
  }

  // Launch url.
  if (extension.is_app()) {
    info.launch_url =
        extensions::AppLaunchInfo::GetFullLaunchURL(&extension).spec();
  }

  // Location.
  bool updates_from_web_store = extension.from_webstore();
  if (extension.location() == extensions::mojom::ManifestLocation::kInternal &&
      updates_from_web_store) {
    info.location = developer::Location::kFromStore;
  } else if (extensions::Manifest::IsUnpackedLocation(extension.location())) {
    info.location = developer::Location::kUnpacked;
  } else if (extension.was_installed_by_default() &&
             !extension.was_installed_by_oem() && updates_from_web_store) {
    info.location = developer::Location::kInstalledByDefault;
  } else if (extensions::Manifest::IsExternalLocation(extension.location()) &&
             updates_from_web_store) {
    info.location = developer::Location::kThirdParty;
  } else {
    info.location = developer::Location::kUnknown;
  }

  // Location text.
  int location_text = -1;
  if (info.location == developer::Location::kUnknown) {
    location_text = IDS_EXTENSIONS_INSTALL_LOCATION_UNKNOWN;
  } else if (extension.location() ==
             extensions::mojom::ManifestLocation::kExternalRegistry) {
    location_text = IDS_EXTENSIONS_INSTALL_LOCATION_3RD_PARTY;
  } else if (extension.is_shared_module()) {
    location_text = IDS_EXTENSIONS_INSTALL_LOCATION_SHARED_MODULE;
  }
  if (location_text != -1) {
    info.location_text = l10n_util::GetStringUTF8(location_text);
  }

  extensions::ExtensionSystem* extension_system =
      extensions::ExtensionSystem::Get(browser_context_);
  extensions::ManagementPolicy* management_policy =
      extension_system->management_policy();

  info.must_remain_installed =
      management_policy->MustRemainInstalled(&extension, nullptr);

  info.name = extension.name();
  info.offline_enabled =
      extensions::OfflineEnabledInfo::IsOfflineEnabled(&extension);

  // Options page.
  if (extensions::OptionsPageInfo::HasOptionsPage(&extension)) {
    info.options_page.emplace();
    info.options_page->open_in_tab =
        extensions::OptionsPageInfo::ShouldOpenInTab(&extension);
    info.options_page->url =
        extensions::OptionsPageInfo::GetOptionsPage(&extension).spec();
  }

  // Path.
  if (extensions::Manifest::IsUnpackedLocation(extension.location())) {
    info.path = extension.path().AsUTF8Unsafe();
    info.prettified_path =
        extensions::path_util::PrettifyPath(extension.path()).AsUTF8Unsafe();
  }

  AddPermissionsInfo(browser_context_, extension, &info.permissions);

  // Runtime warnings.
  if (extensions::WarningService* warning_service =
          extensions::WarningService::Get(browser_context_)) {
    for (const std::string& warning :
         warning_service->GetWarningMessagesForExtension(extension.id())) {
      info.runtime_warnings.push_back(warning);
    }
  }

  info.state = state;
  info.type = GetExtensionType(extension.manifest()->type());
  info.update_url =
      extensions::ManifestURL::GetUpdateURL(&extension).spec();
  info.user_may_modify =
      management_policy->UserMayModifySettings(&extension, nullptr);
  info.version = extension.GetVersionForDisplay();

  // Views are empty: the runtime never hosts an extension view.

  info.show_access_requests_in_toolbar =
      extensions::SitePermissionsHelper(browser_context_)
          .ShowAccessRequestsInToolbar(extension.id());

  // Pinned to toolbar. ToolbarActionsModel is a chrome/browser class; the
  // underlying state is the upstream extension pref it reads and writes.
  extensions::ExtensionActionManager* action_manager =
      extensions::ExtensionActionManager::Get(browser_context_);
  if (action_manager && action_manager->GetExtensionAction(extension)) {
    info.pinned_to_toolbar = std::ranges::contains(
        extension_prefs_->GetPinnedExtensions(), extension.id());
  }

  info.can_upload_as_account_extension = false;
  info.can_show_review_prompt = false;

  // The icon. This section must come last as it moves `info`.
  extensions::ExtensionResource icon = extensions::IconsInfo::GetIconResource(
      &extension, extension_misc::EXTENSION_ICON_MEDIUM,
      ExtensionIconSet::Match::kBigger);
  if (icon.empty()) {
    info.icon_url =
        extensions::GetPlaceholderIconUrl(
            extension_misc::EXTENSION_ICON_MEDIUM, extension.name())
            .spec();
    list_.push_back(std::move(info));
  } else {
    ++pending_image_loads_;
    // Max size of 128x128 mirrors the upstream generator.
    gfx::Size max_size(128, 128);
    image_loader_->LoadImageAsync(
        &extension, icon, max_size,
        base::BindOnce(&ChromorphExtensionInfoGenerator::OnImageLoaded,
                       weak_factory_.GetWeakPtr(), std::move(info)));
  }
}

void ChromorphExtensionInfoGenerator::OnImageLoaded(
    developer::ExtensionInfo info,
    const gfx::Image& icon) {
  GURL icon_url =
      icon.IsEmpty()
          ? extensions::GetPlaceholderIconUrl(
                extension_misc::EXTENSION_ICON_MEDIUM, info.name)
          : extensions::GetIconUrlFromImage(icon);
  info.icon_url = icon_url.spec();

  list_.push_back(std::move(info));

  --pending_image_loads_;

  if (pending_image_loads_ == 0) {  // All done!
    ExtensionInfoList list = std::move(list_);
    list_.clear();
    std::move(callback_).Run(std::move(list));
  }
}

}  // namespace chromorph
