// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#include "engine/extension_apk/chromorph_extension_loader.h"

#include <utility>

#include "base/command_line.h"
#include "base/strings/utf_string_conversions.h"
#include "base/values.h"
#include "components/sync/model/string_ordinal.h"
#include "content/public/browser/browser_context.h"
#include "extensions/browser/api/declarative_net_request/install_index_helper.h"
#include "extensions/browser/extension_registry.h"
#include "extensions/browser/install_flag.h"
#include "extensions/browser/permissions/permissions_updater.h"
#include "extensions/browser/ruleset_parse_result.h"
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
    const extensions::Extension* old_extension) {}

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
    const base::FilePath& path) {}

void ChromorphExtensionLoader::LoadExtensionForReloadWithQuietFailure(
    const extensions::ExtensionId& extension_id,
    const base::FilePath& path) {}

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
    const extensions::Extension* extension) {}

void ChromorphExtensionLoader::UpdateExternalExtensionAlert() {}

void ChromorphExtensionLoader::OnExtensionInstalled(
    const extensions::Extension* extension,
    const syncer::StringOrdinal& page_ordinal,
    int install_flags,
    base::DictValue ruleset_install_prefs) {}

}  // namespace chromorph
