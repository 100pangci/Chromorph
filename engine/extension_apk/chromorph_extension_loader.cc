// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#include "engine/extension_apk/chromorph_extension_loader.h"

#include <utility>

#include "base/command_line.h"
#include "base/functional/bind.h"
#include "base/logging.h"
#include "base/strings/utf_string_conversions.h"
#include "base/values.h"
#include "components/sync/model/string_ordinal.h"
#include "content/public/browser/browser_context.h"
#include "extensions/browser/api/declarative_net_request/install_index_helper.h"
#include "extensions/browser/disable_reason.h"
#include "extensions/browser/extension_prefs.h"
#include "extensions/browser/extension_registry.h"
#include "extensions/common/permissions/permission_message_provider.h"
#include "extensions/common/permissions/permission_set.h"
#include "extensions/common/permissions/permissions_data.h"
#include "extensions/browser/install_flag.h"
#include "extensions/browser/permissions/permissions_updater.h"
#include "extensions/browser/ruleset_parse_result.h"
#include "extensions/browser/unpacked_installer.h"
#include "extensions/common/extension.h"
#include "extensions/common/file_util.h"
#include "extensions/common/mojom/manifest.mojom-shared.h"

namespace chromorph {

ChromorphExtensionLoader::ChromorphExtensionLoader(
    content::BrowserContext* context,
    const base::FilePath& install_directory,
    const base::FilePath& unpacked_install_directory)
    : context_(context),
      install_directory_(install_directory),
      unpacked_install_directory_(unpacked_install_directory) {}

ChromorphExtensionLoader::~ChromorphExtensionLoader() = default;

bool ChromorphExtensionLoader::Init() {
  registrar_ = extensions::ExtensionRegistrar::Get(context_);
  if (!registrar_) {
    last_error_ = "ExtensionRegistrar is unavailable";
    return false;
  }
  registrar_->Init(this, /*extensions_enabled=*/true,
                   base::CommandLine::ForCurrentProcess(), install_directory_,
                   unpacked_install_directory_);
  if (!registrar_->IsInitialized()) {
    last_error_ = "ExtensionRegistrar failed to initialize";
    return false;
  }
  return true;
}

scoped_refptr<const extensions::Extension>
ChromorphExtensionLoader::LoadUnpacked(const base::FilePath& directory) {
  if (!registrar_) {
    last_error_ = "ExtensionRegistrar is not initialized";
    return nullptr;
  }

  std::u16string error;
  scoped_refptr<const extensions::Extension> extension =
      extensions::file_util::LoadExtension(
          directory, extensions::mojom::ManifestLocation::kUnpacked,
          extensions::Extension::NO_FLAGS, &error);
  if (!extension) {
    last_error_ = base::UTF16ToUTF8(error);
    return nullptr;
  }

  // `UnpackedInstaller` normally indexes declarativeNetRequest static rulesets
  // and hands the resulting checksum prefs to the registrar. Loading straight
  // through file_util::LoadExtension() bypasses that step, which leaves
  // RulesMonitorService unable to find a stored checksum and silently skips
  // every static ruleset. Mirror the installer here.
  extensions::RulesetParseResult index_result =
      extensions::declarative_net_request::InstallIndexHelper::
          IndexAndPersistRulesOnInstall(*extension);
  if (index_result.error) {
    last_error_ = *index_result.error;
    return nullptr;
  }
  if (!index_result.warnings.empty()) {
    const_cast<extensions::Extension*>(extension.get())
        ->AddInstallWarnings(std::move(index_result.warnings));
  }

  // UnpackedInstaller initializes the desired permission set and records the
  // granted permissions before the registrar sees the extension. Do the same
  // so permission-dependent APIs and DNR host-permission filtering see the
  // same state as an installation through the regular installer.
  extensions::PermissionsUpdater permissions_updater(context_);
  permissions_updater.InitializePermissions(extension.get());
  permissions_updater.GrantActivePermissions(extension.get());

  registrar_->AddNewOrUpdatedExtension(
      extension.get(), extensions::kInstallFlagNone, syncer::StringOrdinal(),
      std::string(), std::move(index_result.ruleset_install_prefs));

  extensions::ExtensionRegistry* registry =
      extensions::ExtensionRegistry::Get(context_);
  if (!registry || !registry->enabled_extensions().GetByID(extension->id())) {
    last_error_ = "extension was loaded but not activated";
    return nullptr;
  }

  return extension;
}

void ChromorphExtensionLoader::PreAddExtension(
    const extensions::Extension* extension,
    const extensions::Extension* old_extension) {
  // ChromeExtensionRegistrarDelegate::CheckPermissionsIncrease, restricted
  // to the internal CRX location. The registry calls this before activation.
  if (extension->location() != extensions::mojom::ManifestLocation::kInternal)
    return;
  auto* prefs = extensions::ExtensionPrefs::Get(context_);
  const auto& id = extension->id();
  extensions::PermissionsUpdater updater(context_);
  updater.InitializePermissions(extension);
  auto granted = prefs->GetGrantedPermissions(id);
  auto runtime = prefs->GetRuntimeGrantedPermissions(id);
  bool increase = true;
  if (granted && runtime) {
    auto total = extensions::PermissionSet::CreateUnion(*granted, *runtime);
    increase = extensions::PermissionMessageProvider::Get()->IsPrivilegeIncrease(
        *total, extension->permissions_data()->active_permissions(),
        extension->GetType());
  }
  const auto reasons = prefs->GetDisableReasons(id);
  using extensions::disable_reason::DISABLE_PERMISSIONS_INCREASE;
  if (!increase) {
    updater.GrantActivePermissions(extension);
    if (reasons.contains(DISABLE_PERMISSIONS_INCREASE))
      prefs->RemoveDisableReason(id, DISABLE_PERMISSIONS_INCREASE);
  } else if (!reasons.contains(extensions::disable_reason::DISABLE_REMOTE_INSTALL)) {
    prefs->AddDisableReason(id, DISABLE_PERMISSIONS_INCREASE);
  }
}

void ChromorphExtensionLoader::OnAddNewOrUpdatedExtension(
    const extensions::Extension* extension) {}

void ChromorphExtensionLoader::PostActivateExtension(
    scoped_refptr<const extensions::Extension> extension) {}

void ChromorphExtensionLoader::PostDeactivateExtension(
    scoped_refptr<const extensions::Extension> extension) {}

void ChromorphExtensionLoader::PreUninstallExtension(
    scoped_refptr<const extensions::Extension> extension) {}

void ChromorphExtensionLoader::PostUninstallExtension(
    scoped_refptr<const extensions::Extension> extension,
    base::OnceClosure done_callback) {
  if (done_callback) {
    std::move(done_callback).Run();
  }
}

void ChromorphExtensionLoader::LoadExtensionForReload(
    const extensions::ExtensionId& extension_id,
    const base::FilePath& path) {
  DoLoadExtensionForReload(extension_id, path, /*load_error_behavior_noisy=*/true);
}

void ChromorphExtensionLoader::LoadExtensionForReloadWithQuietFailure(
    const extensions::ExtensionId& extension_id,
    const base::FilePath& path) {
  DoLoadExtensionForReload(extension_id, path,
                           /*load_error_behavior_noisy=*/false);
}

void ChromorphExtensionLoader::DoLoadExtensionForReload(
    const extensions::ExtensionId& extension_id,
    const base::FilePath& path,
    bool load_error_behavior_noisy) {
  // The runtime only hosts unpacked extensions, so every reload is served by
  // the real UnpackedInstaller from the path the registrar recorded. This is
  // the same path ChromeExtensionRegistrarDelegate uses for LOAD locations.
  if (path.empty()) {
    LOG(ERROR) << "Chromorph runtime cannot reload " << extension_id
               << ": the registrar recorded no path";
    return;
  }
  scoped_refptr<extensions::UnpackedInstaller> installer =
      extensions::UnpackedInstaller::Create(context_);
  installer->set_be_noisy_on_failure(load_error_behavior_noisy);
  installer->set_completion_callback(base::BindOnce(
      [](const extensions::ExtensionId& extension_id,
         const extensions::Extension* extension, const base::FilePath& path,
         const std::u16string& error) {
        if (extension) {
          LOG(INFO) << "Chromorph runtime reloaded extension " << extension_id;
        } else {
          LOG(ERROR) << "Chromorph runtime cannot reload extension "
                     << extension_id << " from " << path.AsUTF8Unsafe()
                     << ": " << base::UTF16ToUTF8(error);
        }
      },
      extension_id));
  installer->Load(path);
}

void ChromorphExtensionLoader::ShowExtensionDisabledError(
    const extensions::Extension* extension,
    bool is_remote_install) {}

bool ChromorphExtensionLoader::CanEnableExtension(
    const extensions::Extension* extension) {
  return true;
}

bool ChromorphExtensionLoader::CanDisableExtension(
    const extensions::Extension* extension) {
  return true;
}

void ChromorphExtensionLoader::GrantActivePermissions(
    const extensions::Extension* extension) {
  extensions::PermissionsUpdater(context_).GrantActivePermissions(extension);
}

void ChromorphExtensionLoader::UpdateExternalExtensionAlert() {}

base::flat_set<int> ChromorphExtensionLoader::GetDisableReasonsOnInstalled(
    const extensions::Extension* extension,
    int install_flags) {
  // Mirrors ChromeExtensionRegistrarDelegate. The registrar's helper inherits
  // the persisted disable reasons (including DISABLE_USER_ACTION) so that a
  // restore or a reinstall does not silently re-enable a disabled extension.
  base::flat_set<int> disable_reasons =
      registrar_->GetDisableReasonsOnInstalled(extension);

  // A reinstall may have corrected the corruption that disabled the old copy.
  disable_reasons.erase(extensions::disable_reason::DISABLE_CORRUPTED);

  if (install_flags & extensions::kInstallFlagHasRequirementErrors) {
    disable_reasons.insert(
        extensions::disable_reason::DISABLE_UNSUPPORTED_REQUIREMENT);
  } else {
    disable_reasons.erase(
        extensions::disable_reason::DISABLE_UNSUPPORTED_REQUIREMENT);
  }
  return disable_reasons;
}

void ChromorphExtensionLoader::OnExtensionInstalled(
    const extensions::Extension* extension,
    const syncer::StringOrdinal& page_ordinal,
    int install_flags,
    base::DictValue ruleset_install_prefs) {
  // UnpackedInstaller finishes by calling OnExtensionInstalled on the
  // registrar delegate, exactly like Chrome's ExtensionService. This delegate
  // is the only place that turns that notification into a registry entry, so
  // the upstream add path must run here; without it the installer reports
  // success while the registry stays empty.
  if (!registrar_ || !extension) {
    last_error_ = "cannot finish installation without a registrar";
    return;
  }
  registrar_->AddNewOrUpdatedExtension(
      extension, install_flags, page_ordinal, std::string(),
      std::move(ruleset_install_prefs));
}

}  // namespace chromorph
