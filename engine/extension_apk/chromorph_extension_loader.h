// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#ifndef ENGINE_EXTENSION_APK_CHROMORPH_EXTENSION_LOADER_H_
#define ENGINE_EXTENSION_APK_CHROMORPH_EXTENSION_LOADER_H_

#include <string>

#include "base/files/file_path.h"
#include "base/memory/raw_ptr.h"
#include "base/values.h"
#include "extensions/browser/extension_registrar.h"

namespace content {
class BrowserContext;
}

namespace extensions {
class Extension;
}

namespace chromorph {

// Drives ExtensionRegistrar with a minimal embedder delegate: there is no
// policy engine, no external install alerts and no error UI. Unpacked
// extensions are loaded synchronously on the UI thread.
class ChromorphExtensionLoader : public extensions::ExtensionRegistrar::Delegate {
 public:
  ChromorphExtensionLoader(content::BrowserContext* context,
                           const base::FilePath& install_directory,
                           const base::FilePath& unpacked_install_directory);
  ~ChromorphExtensionLoader() override;

  ChromorphExtensionLoader(const ChromorphExtensionLoader&) = delete;
  ChromorphExtensionLoader& operator=(const ChromorphExtensionLoader&) =
      delete;

  // Creates the registrar keyed service and initializes it. Must be called
  // after the ExtensionSystem has been initialized for the regular profile.
  bool Init();

  // Loads and registers the unpacked extension rooted at `directory`. Returns
  // the loaded extension on success, or nullptr with `last_error()` populated.
  scoped_refptr<const extensions::Extension> LoadUnpacked(
      const base::FilePath& directory);

  const std::string& last_error() const { return last_error_; }

  // extensions::ExtensionRegistrar::Delegate:
  void PreAddExtension(const extensions::Extension* extension,
                       const extensions::Extension* old_extension) override;
  void OnAddNewOrUpdatedExtension(
      const extensions::Extension* extension) override;
  void PostActivateExtension(
      scoped_refptr<const extensions::Extension> extension) override;
  void PostDeactivateExtension(
      scoped_refptr<const extensions::Extension> extension) override;
  void PreUninstallExtension(
      scoped_refptr<const extensions::Extension> extension) override;
  void PostUninstallExtension(
      scoped_refptr<const extensions::Extension> extension,
      base::OnceClosure done_callback) override;
  void LoadExtensionForReload(const extensions::ExtensionId& extension_id,
                              const base::FilePath& path) override;
  void LoadExtensionForReloadWithQuietFailure(
      const extensions::ExtensionId& extension_id,
      const base::FilePath& path) override;
  void ShowExtensionDisabledError(const extensions::Extension* extension,
                                  bool is_remote_install) override;
  bool CanEnableExtension(const extensions::Extension* extension) override;
  bool CanDisableExtension(const extensions::Extension* extension) override;
  void GrantActivePermissions(const extensions::Extension* extension) override;
  void UpdateExternalExtensionAlert() override;
  void OnExtensionInstalled(const extensions::Extension* extension,
                            const syncer::StringOrdinal& page_ordinal,
                            int install_flags,
                            base::DictValue ruleset_install_prefs) override;

 private:
  raw_ptr<content::BrowserContext> context_;
  raw_ptr<extensions::ExtensionRegistrar> registrar_ = nullptr;
  base::FilePath install_directory_;
  base::FilePath unpacked_install_directory_;
  std::string last_error_;
};

}  // namespace chromorph

#endif  // ENGINE_EXTENSION_APK_CHROMORPH_EXTENSION_LOADER_H_
