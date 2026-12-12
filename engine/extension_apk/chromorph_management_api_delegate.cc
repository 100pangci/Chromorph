// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#include "engine/extension_apk/chromorph_management_api_delegate.h"

#include <utility>

#include "base/functional/bind.h"
#include "base/location.h"
#include "base/task/single_thread_task_runner.h"
#include "chrome/common/extensions/manifest_handlers/app_launch_info.h"
#include "engine/extension_apk/chromorph_uninstall_confirmation.h"
#include "extensions/browser/api/management/management_api.h"
#include "extensions/browser/extension_registrar.h"
#include "extensions/browser/uninstall_reason.h"
#include "extensions/common/constants.h"
#include "extensions/common/extension.h"
#include "extensions/common/manifest_handlers/manifest_url_handlers.h"

namespace chromorph {

namespace {

// The runtime has no chrome://extension-icon data source. management.getIcon
// only surfaces these URLs to extension callers, not the management page, so
// report an empty URL rather than a URL that cannot load.
class ChromorphInstallPromptDelegate
    : public extensions::InstallPromptDelegate {};

class ChromorphUninstallDialogDelegate
    : public extensions::UninstallDialogDelegate {};

}  // namespace

ChromorphManagementAPIDelegate::ChromorphManagementAPIDelegate() = default;

ChromorphManagementAPIDelegate::~ChromorphManagementAPIDelegate() = default;

bool ChromorphManagementAPIDelegate::LaunchAppFunctionDelegate(
    const extensions::Extension* extension,
    content::BrowserContext* context) const {
  // There is no browser window to launch an app into. Returning false makes
  // management.launchApp report the app as blocked instead of silently
  // succeeding.
  return false;
}

GURL ChromorphManagementAPIDelegate::GetFullLaunchURL(
    const extensions::Extension* extension) const {
  return extensions::AppLaunchInfo::GetFullLaunchURL(extension);
}

extensions::LaunchType ChromorphManagementAPIDelegate::GetLaunchType(
    const extensions::ExtensionPrefs* prefs,
    const extensions::Extension* extension) const {
  // No launch container exists; use the manifest default.
  return extensions::LaunchType::kDefault;
}

std::unique_ptr<extensions::InstallPromptDelegate>
ChromorphManagementAPIDelegate::SetEnabledFunctionDelegate(
    content::WebContents* web_contents,
    content::BrowserContext* browser_context,
    const extensions::Extension* extension,
    base::OnceCallback<void(bool)> callback) const {
  // Enabling an extension whose permissions increased requires user consent.
  // The runtime has no browser-owned prompt to collect it, so fail closed:
  // management.setEnabled reports that the user did not re-enable.
  base::SingleThreadTaskRunner::GetCurrentDefault()->PostTask(
      FROM_HERE, base::BindOnce(std::move(callback), false));
  return std::make_unique<ChromorphInstallPromptDelegate>();
}

void ChromorphManagementAPIDelegate::EnableExtension(
    content::BrowserContext* context,
    const extensions::ExtensionId& extension_id) const {
  if (extensions::ExtensionRegistrar* registrar =
          extensions::ExtensionRegistrar::Get(context)) {
    registrar->EnableExtension(extension_id);
  }
}

void ChromorphManagementAPIDelegate::DisableExtension(
    content::BrowserContext* context,
    const extensions::Extension* source_extension,
    const extensions::ExtensionId& extension_id,
    extensions::disable_reason::DisableReason disable_reason) const {
  if (extensions::ExtensionRegistrar* registrar =
          extensions::ExtensionRegistrar::Get(context)) {
    registrar->DisableExtensionWithSource(source_extension, extension_id,
                                          disable_reason);
  }
}

std::unique_ptr<extensions::UninstallDialogDelegate>
ChromorphManagementAPIDelegate::UninstallFunctionDelegate(
    extensions::ManagementUninstallFunctionBase* function,
    const extensions::Extension* target_extension,
    bool show_programmatic_uninstall_ui) const {
  content::BrowserContext* context = function->browser_context();
  std::string extension_id = target_extension->id();
  ConfirmExtensionUninstall(
      context, {extension_id},
      base::BindOnce(
          [](extensions::ManagementUninstallFunctionBase* function,
             std::string extension_id, bool accepted) {
            if (!accepted) {
              function->OnExtensionUninstallDialogClosed(false,
                                                         std::u16string());
              return;
            }
            std::u16string error;
            extensions::ExtensionRegistrar* registrar =
                extensions::ExtensionRegistrar::Get(
                    function->browser_context());
            bool success =
                registrar &&
                registrar->UninstallExtension(
                    extension_id, extensions::UNINSTALL_REASON_MANAGEMENT_API,
                    &error);
            function->OnExtensionUninstallDialogClosed(success, error);
          },
          base::Unretained(function), std::move(extension_id)));
  return std::make_unique<ChromorphUninstallDialogDelegate>();
}

bool ChromorphManagementAPIDelegate::UninstallExtension(
    content::BrowserContext* context,
    const std::string& transient_extension_id,
    extensions::UninstallReason reason,
    std::u16string* error) const {
  extensions::ExtensionRegistrar* registrar =
      extensions::ExtensionRegistrar::Get(context);
  return registrar &&
         registrar->UninstallExtension(transient_extension_id, reason, error);
}

bool ChromorphManagementAPIDelegate::CreateAppShortcutFunctionDelegate(
    extensions::ManagementCreateAppShortcutFunction* function,
    const extensions::Extension* extension,
    std::string* error) const {
  if (error) {
    *error = "App shortcuts are not available.";
  }
  return false;
}

void ChromorphManagementAPIDelegate::SetLaunchType(
    content::BrowserContext* context,
    const extensions::ExtensionId& extension_id,
    extensions::LaunchType launch_type) const {
  // No launch containers exist in the runtime.
}

std::unique_ptr<extensions::AppForLinkDelegate>
ChromorphManagementAPIDelegate::GenerateAppForLinkFunctionDelegate(
    extensions::ManagementGenerateAppForLinkFunction* function,
    content::BrowserContext* context,
    const std::string& title,
    const GURL& launch_url) const {
  // management.generateAppForLink returns kGenerateAppForLinkNotSupported on
  // Android before reaching the delegate.
  return nullptr;
}

bool ChromorphManagementAPIDelegate::CanContextInstallWebApps(
    content::BrowserContext* context) const {
  return false;
}

void ChromorphManagementAPIDelegate::InstallOrLaunchReplacementWebApp(
    content::BrowserContext* context,
    const GURL& web_app_url,
    InstallOrLaunchWebAppCallback callback) const {
  base::SingleThreadTaskRunner::GetCurrentDefault()->PostTask(
      FROM_HERE,
      base::BindOnce(std::move(callback),
                     InstallOrLaunchWebAppResult::kUnknownError));
}

GURL ChromorphManagementAPIDelegate::GetIconURL(
    const extensions::Extension* extension,
    int icon_size,
    ExtensionIconSet::Match match,
    bool grayscale) const {
  return GURL();
}

GURL ChromorphManagementAPIDelegate::GetEffectiveUpdateURL(
    const extensions::Extension& extension,
    content::BrowserContext* context) const {
  return extensions::ManifestURL::GetUpdateURL(&extension);
}

}  // namespace chromorph
