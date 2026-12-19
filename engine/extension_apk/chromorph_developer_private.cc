// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

// Middle-layer port of the chrome.developerPrivate functions used by the
// upstream chrome://extensions page. The upstream implementations live in
// chrome/browser/extensions/api/developer_private and are bound to Profile,
// browser windows and native dialogs, which the standalone runtime must not
// link. Each function below mirrors its upstream counterpart; only the
// chrome/browser-only dependencies are replaced:
//   - developer mode: the persisted upstream pref + the page data source
//   - pinned to toolbar: the upstream extensions.pinned_extensions pref
//   - uninstall confirmation: the host-owned confirmation seam
//     (chromorph_uninstall_confirmation.h)
//   - commands/views/errors/safety check: exact empty values, see
//     chromorph_extension_info_generator.cc

#include "engine/extension_apk/chromorph_developer_private.h"

#include <algorithm>
#include <memory>
#include <optional>
#include <string>
#include <utility>
#include <vector>

#include "base/functional/bind.h"
#include "base/functional/callback.h"
#include "base/logging.h"
#include "base/memory/scoped_refptr.h"
#include "base/notreached.h"
#include "chrome/common/extensions/api/developer_private.h"
#include "chrome/grit/generated_resources.h"
#include "components/prefs/pref_service.h"
#include "components/user_prefs/user_prefs.h"
#include "content/public/browser/browser_context.h"
#include "engine/extension_apk/chromorph_developer_prefs.h"
#include "engine/extension_apk/chromorph_extension_info_generator.h"
#include "engine/extension_apk/chromorph_extensions_ui.h"
#include "engine/extension_apk/chromorph_profile_info.h"
#include "engine/extension_apk/chromorph_tabs_query.h"
#include "engine/extension_apk/chromorph_uninstall_confirmation.h"
#include "content/public/browser/render_frame_host.h"
#include "content/public/browser/web_contents.h"
#include "extensions/browser/disable_reason.h"
#include "extensions/browser/extension_action_manager.h"
#include "extensions/browser/extension_function.h"
#include "extensions/browser/extension_function_histogram_value.h"
#include "extensions/browser/extension_function_registry.h"
#include "extensions/browser/extension_prefs.h"
#include "extensions/browser/extension_registrar.h"
#include "extensions/browser/extension_registry.h"
#include "extensions/browser/extension_system.h"
#include "extensions/browser/extension_util.h"
#include "extensions/browser/path_util.h"
#include "extensions/browser/permissions/scripting_permissions_modifier.h"
#include "extensions/browser/permissions/site_permissions_helper.h"
#include "extensions/browser/permissions_manager.h"
#include "extensions/browser/ui_util.h"
#include "extensions/browser/uninstall_reason.h"
#include "extensions/browser/user_script_manager.h"
#include "extensions/common/error_utils.h"
#include "extensions/common/manifest.h"
#include "extensions/common/mojom/context_type.mojom.h"
#include "extensions/common/user_script.h"
#include "ui/base/l10n/l10n_util.h"

namespace chromorph {

namespace {

namespace developer = extensions::api::developer_private;

using extensions::Extension;
using extensions::ExtensionRegistry;
// ExtensionFunction lives in the global namespace in this Chromium revision
// (extensions/browser/extension_function.h), like ExtensionFunctionRegistry.
using ::ExtensionFunction;

// Sets the persisted file-access pref and reloads the extension so the new
// state reaches the renderer, mirroring chrome's SetAllowFileAccess().
void SetAllowFileAccess(content::BrowserContext* browser_context,
                        const extensions::ExtensionId& extension_id,
                        bool allow) {
  if (allow == extensions::util::AllowFileAccess(extension_id,
                                                 browser_context)) {
    return;
  }
  extensions::ExtensionPrefs::Get(browser_context)
      ->SetAllowFileAccess(extension_id, allow);
  if (auto* registrar = extensions::ExtensionRegistrar::Get(browser_context)) {
    registrar->ReloadExtension(extension_id);
  }
}

// Persists the incognito pref and reloads the extension if it is enabled,
// mirroring chrome's SetIsIncognitoEnabled() without the sync component.
void SetIsIncognitoEnabled(content::BrowserContext* browser_context,
                           const extensions::ExtensionId& extension_id,
                           bool enabled) {
  ExtensionRegistry* registry = ExtensionRegistry::Get(browser_context);
  const Extension* extension =
      registry->GetExtensionById(extension_id, ExtensionRegistry::EVERYTHING);
  if (extension && !extensions::util::CanBeIncognitoEnabled(extension)) {
    return;
  }
  extensions::ExtensionPrefs* prefs =
      extensions::ExtensionPrefs::Get(browser_context);
  if (enabled == prefs->IsIncognitoEnabled(extension_id)) {
    return;
  }
  prefs->SetIsIncognitoEnabled(extension_id, enabled);
  if (registry->enabled_extensions().GetByID(extension_id) &&
      extensions::ExtensionRegistrar::Get(browser_context)) {
    extensions::ExtensionRegistrar::Get(browser_context)
        ->ReloadExtension(extension_id);
  }
}

class ChromorphDeveloperPrivateFunction : public ExtensionFunction {
 protected:
  ~ChromorphDeveloperPrivateFunction() override = default;

  // Returns the extension with `id` from the registry, including all possible
  // extensions (enabled, disabled, terminated, ...).
  const Extension* GetExtensionById(const extensions::ExtensionId& id) {
    return ExtensionRegistry::Get(browser_context())
        ->GetExtensionById(id, ExtensionRegistry::EVERYTHING);
  }

  // Called when no extension exists for the given id. The exact message is
  // part of the upstream contract: extension.js matches on it to suppress
  // expected "gone while updating" errors.
  ResponseValue NoSuchExtensionError() {
    return Error(
        extensions::ErrorUtils::FormatErrorMessage(kNoSuchExtensionError,
                                                   name()));
  }

  static constexpr char kNoSuchExtensionError[] =
      "No such extension found for call to '*'.";
  static constexpr char kRequiresUserGestureError[] =
      "This action requires a user gesture.";
  static constexpr char kCannotChangeHostPermissions[] =
      "Cannot change host permissions for the given extension.";
  static constexpr char kCannotSetPinnedWithoutAction[] =
      "Cannot set pinned action state for an extension with no action.";
  static constexpr char kFailToUninstallEnterpriseOrComponentExtensions[] =
      "Cannot uninstall the enterprise or component extensions in your list.";
  static constexpr char kFailToUninstallNoneExistentExtensions[] =
      "Cannot uninstall non-existent extensions in your list.";
  static constexpr char kUserCancelledError[] = "User cancelled uninstall";
};

class ChromorphGetExtensionsInfoFunction
    : public ChromorphDeveloperPrivateFunction {
 public:
  ChromorphGetExtensionsInfoFunction() = default;

  ChromorphGetExtensionsInfoFunction(
      const ChromorphGetExtensionsInfoFunction&) = delete;
  ChromorphGetExtensionsInfoFunction& operator=(
      const ChromorphGetExtensionsInfoFunction&) = delete;

  DECLARE_EXTENSION_FUNCTION("developerPrivate.getExtensionsInfo",
                             DEVELOPERPRIVATE_GETEXTENSIONSINFO)

 private:
  ~ChromorphGetExtensionsInfoFunction() override = default;

  ResponseAction Run() override {
    std::optional<developer::GetExtensionsInfo::Params> params =
        developer::GetExtensionsInfo::Params::Create(args());
    EXTENSION_FUNCTION_VALIDATE(params);

    bool include_disabled = true;
    bool include_terminated = true;
    if (params->options) {
      if (params->options->include_disabled) {
        include_disabled = *params->options->include_disabled;
      }
      if (params->options->include_terminated) {
        include_terminated = *params->options->include_terminated;
      }
    }

    info_generator_ =
        std::make_unique<ChromorphExtensionInfoGenerator>(browser_context());
    info_generator_->CreateExtensionsInfo(
        include_disabled, include_terminated,
        base::BindOnce(
            &ChromorphGetExtensionsInfoFunction::OnInfosGenerated, this));
    return RespondLater();
  }

  void OnInfosGenerated(std::vector<developer::ExtensionInfo> infos) {
    Respond(ArgumentList(
        developer::GetExtensionsInfo::Results::Create(infos)));
  }

  std::unique_ptr<ChromorphExtensionInfoGenerator> info_generator_;
};

class ChromorphGetExtensionInfoFunction
    : public ChromorphDeveloperPrivateFunction {
 public:
  ChromorphGetExtensionInfoFunction() = default;

  ChromorphGetExtensionInfoFunction(
      const ChromorphGetExtensionInfoFunction&) = delete;
  ChromorphGetExtensionInfoFunction& operator=(
      const ChromorphGetExtensionInfoFunction&) = delete;

  DECLARE_EXTENSION_FUNCTION("developerPrivate.getExtensionInfo",
                             DEVELOPERPRIVATE_GETEXTENSIONINFO)

 private:
  ~ChromorphGetExtensionInfoFunction() override = default;

  ResponseAction Run() override {
    std::optional<developer::GetExtensionInfo::Params> params =
        developer::GetExtensionInfo::Params::Create(args());
    EXTENSION_FUNCTION_VALIDATE(params);

    info_generator_ =
        std::make_unique<ChromorphExtensionInfoGenerator>(browser_context());
    info_generator_->CreateExtensionInfo(
        params->id,
        base::BindOnce(
            &ChromorphGetExtensionInfoFunction::OnInfosGenerated, this));
    return RespondLater();
  }

  void OnInfosGenerated(std::vector<developer::ExtensionInfo> infos) {
    Respond(infos.empty() ? NoSuchExtensionError()
                          : WithArguments(infos[0].ToValue()));
  }

  std::unique_ptr<ChromorphExtensionInfoGenerator> info_generator_;
};

class ChromorphGetProfileConfigurationFunction
    : public ChromorphDeveloperPrivateFunction {
 public:
  ChromorphGetProfileConfigurationFunction() = default;

  ChromorphGetProfileConfigurationFunction(
      const ChromorphGetProfileConfigurationFunction&) = delete;
  ChromorphGetProfileConfigurationFunction& operator=(
      const ChromorphGetProfileConfigurationFunction&) = delete;

  DECLARE_EXTENSION_FUNCTION("developerPrivate.getProfileConfiguration",
                             DEVELOPERPRIVATE_GETPROFILECONFIGURATION)

 private:
  ~ChromorphGetProfileConfigurationFunction() override = default;

  ResponseAction Run() override {
    developer::ProfileInfo info = CreateProfileInfo(browser_context());
    return RespondNow(WithArguments(info.ToValue()));
  }
};

class ChromorphUpdateProfileConfigurationFunction
    : public ChromorphDeveloperPrivateFunction {
 public:
  ChromorphUpdateProfileConfigurationFunction() = default;

  ChromorphUpdateProfileConfigurationFunction(
      const ChromorphUpdateProfileConfigurationFunction&) = delete;
  ChromorphUpdateProfileConfigurationFunction& operator=(
      const ChromorphUpdateProfileConfigurationFunction&) = delete;

  DECLARE_EXTENSION_FUNCTION("developerPrivate.updateProfileConfiguration",
                             DEVELOPERPRIVATE_UPDATEPROFILECONFIGURATION)

 private:
  ~ChromorphUpdateProfileConfigurationFunction() override = default;

  ResponseAction Run() override {
    std::optional<developer::UpdateProfileConfiguration::Params> params =
        developer::UpdateProfileConfiguration::Params::Create(args());
    EXTENSION_FUNCTION_VALIDATE(params);

    const developer::ProfileConfigurationUpdate& update = params->update;

    if (update.in_developer_mode) {
      SetExtensionsUIDeveloperMode(browser_context(),
                                   *update.in_developer_mode);
      if (extensions::UserScriptManager* user_script_manager =
              extensions::ExtensionSystem::Get(browser_context())
                  ->user_script_manager()) {
        user_script_manager->SetUserScriptSourceEnabledForExtensions(
            extensions::UserScript::Source::kDynamicUserScript,
            *update.in_developer_mode);
      }
    }

    if (update.extensions_pinned_by_default) {
      user_prefs::UserPrefs::Get(browser_context())
          ->SetBoolean(kExtensionsPinnedByDefaultPref,
                       *update.extensions_pinned_by_default);
    }

    // is_mv2_deprecation_notice_dismissed is always true in ProfileInfo; the
    // runtime has no MV2 deprecation notice to acknowledge.

    return RespondNow(NoArguments());
  }
};

class ChromorphShowOptionsFunction final : public ChromorphDeveloperPrivateFunction {
 public:
  DECLARE_EXTENSION_FUNCTION("developerPrivate.showOptions",
                             DEVELOPERPRIVATE_SHOWOPTIONS)

 private:
  ~ChromorphShowOptionsFunction() override = default;
  ResponseAction Run() override {
    auto params = developer::ShowOptions::Params::Create(args());
    EXTENSION_FUNCTION_VALIDATE(params);
    auto* contents = GetSenderWebContents();
    if (source_context_type() != extensions::mojom::ContextType::kWebUi ||
        !contents || !contents->GetWebUI() ||
        render_frame_host() != contents->GetPrimaryMainFrame() ||
        !contents->GetLastCommittedURL().SchemeIs("chrome") ||
        contents->GetLastCommittedURL().host() != "extensions") {
      return RespondNow(Error("The extensions management page is required."));
    }
    const Extension* owner = ExtensionRegistry::Get(browser_context())
                                 ->enabled_extensions().GetByID(params->extension_id);
    if (!owner) return RespondNow(NoSuchExtensionError());
    OpenExtensionOptions(browser_context(), owner,
                         base::BindOnce(&ChromorphShowOptionsFunction::OnCreated, this));
    return RespondLater();
  }

  void OnCreated(bool created) {
    if (!created) {
      Respond(Error("Could not open the extension options page."));
      return;
    }
    Respond(NoArguments());
  }
};

class ChromorphUpdateExtensionConfigurationFunction
    : public ChromorphDeveloperPrivateFunction {
 public:
  ChromorphUpdateExtensionConfigurationFunction() = default;

  ChromorphUpdateExtensionConfigurationFunction(
      const ChromorphUpdateExtensionConfigurationFunction&) = delete;
  ChromorphUpdateExtensionConfigurationFunction& operator=(
      const ChromorphUpdateExtensionConfigurationFunction&) = delete;

  DECLARE_EXTENSION_FUNCTION("developerPrivate.updateExtensionConfiguration",
                             DEVELOPERPRIVATE_UPDATEEXTENSIONCONFIGURATION)

 private:
  ~ChromorphUpdateExtensionConfigurationFunction() override = default;

  ResponseAction Run() override {
    std::optional<developer::UpdateExtensionConfiguration::Params> params =
        developer::UpdateExtensionConfiguration::Params::Create(args());
    EXTENSION_FUNCTION_VALIDATE(params);

    const developer::ExtensionConfigurationUpdate& update = params->update;

    const Extension* extension = GetExtensionById(update.extension_id);
    if (!extension) {
      return RespondNow(NoSuchExtensionError());
    }

    // The chrome://extensions page uses toggles which, when dragged, do not
    // invoke a user gesture. Allow the page's own WebUI context, like
    // upstream does.
    bool allowed =
        source_context_type() == extensions::mojom::ContextType::kWebUi ||
        user_gesture();
    if (!allowed) {
      return RespondNow(Error(kRequiresUserGestureError));
    }

    if (update.file_access) {
      // SetAllowFileAccess() can synchronously reload the extension,
      // invalidating `extension`.
      SetAllowFileAccess(browser_context(), update.extension_id,
                         *update.file_access);
      extension = GetExtensionById(update.extension_id);
      if (!extension) {
        return RespondNow(NoSuchExtensionError());
      }
    }

    if (update.incognito_access) {
      SetIsIncognitoEnabled(browser_context(), update.extension_id,
                            *update.incognito_access);
      extension = GetExtensionById(update.extension_id);
      if (!extension) {
        return RespondNow(NoSuchExtensionError());
      }
    }

    if (update.user_scripts_access) {
      if (extensions::UserScriptManager* user_script_manager =
              extensions::ExtensionSystem::Get(browser_context())
                  ->user_script_manager()) {
        user_script_manager->SetUserScriptPrefEnabled(
            update.extension_id, *update.user_scripts_access);
      }
    }

    // error_collection has no effect: ErrorConsole does not exist in the
    // runtime and ExtensionInfo reports error_collection as disabled, so the
    // page never offers the toggle.

    if (update.host_access != developer::HostAccess::kNone) {
      extensions::PermissionsManager* manager =
          extensions::PermissionsManager::Get(browser_context());
      if (!manager->CanAffectExtension(*extension)) {
        return RespondNow(Error(kCannotChangeHostPermissions));
      }

      extensions::ScriptingPermissionsModifier modifier(browser_context(),
                                                        extension);
      switch (update.host_access) {
        case developer::HostAccess::kOnClick:
          modifier.SetWithholdHostPermissions(true);
          modifier.RemoveAllGrantedHostPermissions();
          break;
        case developer::HostAccess::kOnSpecificSites:
          if (manager->HasBroadGrantedHostPermissions(*extension)) {
            modifier.RemoveBroadGrantedHostPermissions();
          }
          modifier.SetWithholdHostPermissions(true);
          break;
        case developer::HostAccess::kOnAllSites:
          modifier.SetWithholdHostPermissions(false);
          break;
        case developer::HostAccess::kNone:
          NOTREACHED();
      }
    }

    // acknowledge_safety_check_warning_reason has no effect: the runtime has
    // no safety-check warnings (ExtensionInfo always reports kNone), so the
    // page never sends this field.

    if (update.show_access_requests_in_toolbar) {
      extensions::SitePermissionsHelper(browser_context())
          .SetShowAccessRequestsInToolbar(
              update.extension_id,
              *update.show_access_requests_in_toolbar);
    }

    if (update.pinned_to_toolbar) {
      extensions::ExtensionActionManager* action_manager =
          extensions::ExtensionActionManager::Get(browser_context());
      if (!action_manager ||
          !action_manager->GetExtensionAction(*extension)) {
        return RespondNow(Error(kCannotSetPinnedWithoutAction));
      }

      extensions::ExtensionPrefs* prefs =
          extensions::ExtensionPrefs::Get(browser_context());
      extensions::ExtensionIdList pinned = prefs->GetPinnedExtensions();
      bool is_pinned =
          std::find(pinned.begin(), pinned.end(), update.extension_id) !=
          pinned.end();
      if (is_pinned != *update.pinned_to_toolbar) {
        if (*update.pinned_to_toolbar) {
          pinned.push_back(update.extension_id);
        } else {
          pinned.erase(std::remove(pinned.begin(), pinned.end(),
                                   update.extension_id),
                       pinned.end());
        }
        prefs->SetPinnedExtensions(pinned);
      }
    }

    return RespondNow(NoArguments());
  }
};

class ChromorphReloadFunction : public ChromorphDeveloperPrivateFunction {
 public:
  ChromorphReloadFunction() = default;

  ChromorphReloadFunction(const ChromorphReloadFunction&) = delete;
  ChromorphReloadFunction& operator=(const ChromorphReloadFunction&) = delete;

  DECLARE_EXTENSION_FUNCTION("developerPrivate.reload", DEVELOPERPRIVATE_RELOAD)

 private:
  ~ChromorphReloadFunction() override = default;

  ResponseAction Run() override {
    std::optional<developer::Reload::Params> params =
        developer::Reload::Params::Create(args());
    EXTENSION_FUNCTION_VALIDATE(params);

    const Extension* extension = GetExtensionById(params->extension_id);
    if (!extension) {
      return RespondNow(NoSuchExtensionError());
    }

    bool fail_quietly = false;
    if (params->options) {
      fail_quietly = params->options->fail_quietly.value_or(false);
    }

    extensions::ExtensionRegistrar* registrar =
        extensions::ExtensionRegistrar::Get(browser_context());
    if (!registrar) {
      return RespondNow(NoSuchExtensionError());
    }
    if (fail_quietly) {
      registrar->ReloadExtensionWithQuietFailure(params->extension_id);
    } else {
      registrar->ReloadExtension(params->extension_id);
    }

    // The page refreshes through developerPrivate.onItemStateChanged; the
    // runtime answers immediately instead of waiting for a load error report.
    return RespondNow(NoArguments());
  }
};

class ChromorphRemoveMultipleExtensionsFunction
    : public ChromorphDeveloperPrivateFunction {
 public:
  ChromorphRemoveMultipleExtensionsFunction() = default;

  ChromorphRemoveMultipleExtensionsFunction(
      const ChromorphRemoveMultipleExtensionsFunction&) = delete;
  ChromorphRemoveMultipleExtensionsFunction& operator=(
      const ChromorphRemoveMultipleExtensionsFunction&) = delete;

  DECLARE_EXTENSION_FUNCTION("developerPrivate.removeMultipleExtensions",
                             DEVELOPERPRIVATE_REMOVEMULTIPLEEXTENSIONS)

 private:
  ~ChromorphRemoveMultipleExtensionsFunction() override = default;

  ResponseAction Run() override {
    std::optional<developer::RemoveMultipleExtensions::Params> params =
        developer::RemoveMultipleExtensions::Params::Create(args());
    EXTENSION_FUNCTION_VALIDATE(params);

    extension_ids_ = std::move(params->extension_ids);

    // Verify the input extension list.
    for (const auto& extension_id : extension_ids_) {
      const Extension* current_extension = GetExtensionById(extension_id);
      if (!current_extension) {
        return RespondNow(Error(kFailToUninstallNoneExistentExtensions));
      }
      if (extensions::Manifest::IsComponentLocation(
              current_extension->location()) ||
          extensions::Manifest::IsPolicyLocation(
              current_extension->location())) {
        return RespondNow(
            Error(kFailToUninstallEnterpriseOrComponentExtensions));
      }
    }

    ConfirmExtensionUninstall(
        browser_context(), extension_ids_,
        base::BindOnce(
            &ChromorphRemoveMultipleExtensionsFunction::OnConfirmation, this));
    return RespondLater();
  }

  void OnConfirmation(bool accepted) {
    if (!accepted) {
      Respond(Error(kUserCancelledError));
      return;
    }
    extensions::ExtensionRegistrar* registrar =
        extensions::ExtensionRegistrar::Get(browser_context());
    for (const auto& extension_id : extension_ids_) {
      if (!browser_context() || !registrar) {
        return;
      }
      // Extensions can be uninstalled externally while the confirmation is
      // open. Only uninstall extensions that still exist.
      if (!GetExtensionById(extension_id)) {
        continue;
      }
      registrar->UninstallExtension(
          extension_id, extensions::UNINSTALL_REASON_USER_INITIATED, nullptr);
    }
    Respond(NoArguments());
  }

  std::vector<extensions::ExtensionId> extension_ids_;
};

class ChromorphGetExtensionSizeFunction
    : public ChromorphDeveloperPrivateFunction {
 public:
  ChromorphGetExtensionSizeFunction() = default;

  ChromorphGetExtensionSizeFunction(
      const ChromorphGetExtensionSizeFunction&) = delete;
  ChromorphGetExtensionSizeFunction& operator=(
      const ChromorphGetExtensionSizeFunction&) = delete;

  DECLARE_EXTENSION_FUNCTION("developerPrivate.getExtensionSize",
                             DEVELOPERPRIVATE_GETEXTENSIONSIZE)

 private:
  ~ChromorphGetExtensionSizeFunction() override = default;

  ResponseAction Run() override {
    std::optional<developer::GetExtensionSize::Params> params =
        developer::GetExtensionSize::Params::Create(args());
    EXTENSION_FUNCTION_VALIDATE(params);

    const Extension* extension = GetExtensionById(params->id);
    if (!extension) {
      return RespondNow(NoSuchExtensionError());
    }

    extensions::path_util::CalculateAndFormatExtensionDirectorySize(
        extension->path(), IDS_APPLICATION_INFO_SIZE_SMALL_LABEL,
        base::BindOnce(
            &ChromorphGetExtensionSizeFunction::OnSizeCalculated, this));
    return RespondLater();
  }

  void OnSizeCalculated(const std::u16string& size) {
    Respond(WithArguments(size));
  }
};

}  // namespace

void RegisterDeveloperPrivateFunctions(ExtensionFunctionRegistry* registry) {
  registry->RegisterFunction<ChromorphGetExtensionsInfoFunction>();
  registry->RegisterFunction<ChromorphGetExtensionInfoFunction>();
  registry->RegisterFunction<ChromorphGetProfileConfigurationFunction>();
  registry->RegisterFunction<ChromorphUpdateProfileConfigurationFunction>();
  registry->RegisterFunction<ChromorphUpdateExtensionConfigurationFunction>();
  registry->RegisterFunction<ChromorphShowOptionsFunction>();
  registry->RegisterFunction<ChromorphReloadFunction>();
  registry->RegisterFunction<ChromorphRemoveMultipleExtensionsFunction>();
  registry->RegisterFunction<ChromorphGetExtensionSizeFunction>();
}

}  // namespace chromorph
