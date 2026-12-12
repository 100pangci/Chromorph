// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#ifndef ENGINE_EXTENSION_APK_CHROMORPH_MANAGEMENT_API_DELEGATE_H_
#define ENGINE_EXTENSION_APK_CHROMORPH_MANAGEMENT_API_DELEGATE_H_

#include <memory>
#include <string>

#include "extensions/browser/api/management/management_api_delegate.h"

namespace chromorph {

// Middle-layer implementation of extensions::ManagementAPIDelegate for the
// standalone runtime. The upstream chrome implementation lives in
// chrome/browser/extensions/api/management/chrome_management_api_delegate.cc
// and launches apps, shows install/uninstall dialogs and talks to the web app
// provider; none of those browser-product services exist here.
//
// The real upstream management API runs unchanged and calls into this delegate:
// enable/disable/uninstall go straight to the runtime's ExtensionRegistrar
// (which enforces ManagementPolicy and the real registry), and permission
// escalations fail closed instead of fabricating consent.
class ChromorphManagementAPIDelegate
    : public extensions::ManagementAPIDelegate {
 public:
  ChromorphManagementAPIDelegate();
  ~ChromorphManagementAPIDelegate() override;

  ChromorphManagementAPIDelegate(const ChromorphManagementAPIDelegate&) =
      delete;
  ChromorphManagementAPIDelegate& operator=(
      const ChromorphManagementAPIDelegate&) = delete;

  // extensions::ManagementAPIDelegate:
  bool LaunchAppFunctionDelegate(
      const extensions::Extension* extension,
      content::BrowserContext* context) const override;
  GURL GetFullLaunchURL(const extensions::Extension* extension) const override;
  extensions::LaunchType GetLaunchType(
      const extensions::ExtensionPrefs* prefs,
      const extensions::Extension* extension) const override;
  std::unique_ptr<extensions::InstallPromptDelegate>
  SetEnabledFunctionDelegate(
      content::WebContents* web_contents,
      content::BrowserContext* browser_context,
      const extensions::Extension* extension,
      base::OnceCallback<void(bool)> callback) const override;
  void EnableExtension(content::BrowserContext* context,
                       const extensions::ExtensionId& extension_id) const override;
  void DisableExtension(
      content::BrowserContext* context,
      const extensions::Extension* source_extension,
      const extensions::ExtensionId& extension_id,
      extensions::disable_reason::DisableReason disable_reason) const override;
  std::unique_ptr<extensions::UninstallDialogDelegate>
  UninstallFunctionDelegate(
      extensions::ManagementUninstallFunctionBase* function,
      const extensions::Extension* target_extension,
      bool show_programmatic_uninstall_ui) const override;
  bool UninstallExtension(content::BrowserContext* context,
                          const std::string& transient_extension_id,
                          extensions::UninstallReason reason,
                          std::u16string* error) const override;
  bool CreateAppShortcutFunctionDelegate(
      extensions::ManagementCreateAppShortcutFunction* function,
      const extensions::Extension* extension,
      std::string* error) const override;
  void SetLaunchType(content::BrowserContext* context,
                     const extensions::ExtensionId& extension_id,
                     extensions::LaunchType launch_type) const override;
  std::unique_ptr<extensions::AppForLinkDelegate>
  GenerateAppForLinkFunctionDelegate(
      extensions::ManagementGenerateAppForLinkFunction* function,
      content::BrowserContext* context,
      const std::string& title,
      const GURL& launch_url) const override;
  bool CanContextInstallWebApps(
      content::BrowserContext* context) const override;
  void InstallOrLaunchReplacementWebApp(
      content::BrowserContext* context,
      const GURL& web_app_url,
      InstallOrLaunchWebAppCallback callback) const override;
  GURL GetIconURL(const extensions::Extension* extension,
                  int icon_size,
                  ExtensionIconSet::Match match,
                  bool grayscale) const override;
  GURL GetEffectiveUpdateURL(
      const extensions::Extension& extension,
      content::BrowserContext* context) const override;
};

}  // namespace chromorph

#endif  // ENGINE_EXTENSION_APK_CHROMORPH_MANAGEMENT_API_DELEGATE_H_
