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
#include "content/public/browser/web_contents.h"
#include "components/prefs/pref_service.h"
#include "extensions/browser/extension_prefs.h"
#include "extensions/browser/extension_registrar.h"
#include "extensions/browser/extension_registry.h"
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

bool IsManagementPage(content::WebContents* contents) {
  return contents && contents->GetWebUI() &&
         contents->GetLastCommittedURL().SchemeIs("chrome") &&
         contents->GetLastCommittedURL().host() == "extensions";
}

void FlushPreferences(content::BrowserContext* context) {
  extensions::ExtensionPrefs::Get(context)->pref_service()->CommitPendingWrite();
}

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
  if (IsManagementPage(web_contents)) {
    org::chromorph::extension_runtime::RequestExtensionConfirmation(
        browser_context, {}, "grant", {extension}, std::move(callback));
  } else {
    base::SingleThreadTaskRunner::GetCurrentDefault()->PostTask(
        FROM_HERE, base::BindOnce(std::move(callback), false));
  }
  return std::make_unique<ChromorphInstallPromptDelegate>();
}

void ChromorphManagementAPIDelegate::EnableExtension(
    content::BrowserContext* context,
    const extensions::ExtensionId& extension_id) const {
  if (extensions::ExtensionRegistrar* registrar =
          extensions::ExtensionRegistrar::Get(context)) {
    // ManagementSetEnabledFunction has already enforced the user gesture
    // and permission-increase dialog before invoking the delegate.
    const auto* installed = extensions::ExtensionRegistry::Get(context)
                                ->GetInstalledExtension(extension_id);
    if (!installed) return;
    registrar->GrantPermissionsAndEnableExtension(*installed);
    FlushPreferences(context);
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
    FlushPreferences(context);
  }
}

std::unique_ptr<extensions::UninstallDialogDelegate>
ChromorphManagementAPIDelegate::UninstallFunctionDelegate(
    extensions::ManagementUninstallFunctionBase* function,
    const extensions::Extension* target_extension,
    bool show_programmatic_uninstall_ui) const {
  // Only the upstream management WebUI owns this dialog. A third-party
  // extension cannot trigger it by asking to remove another extension.
  auto* sender = function->GetSenderWebContents();
  if (function->extension() || !IsManagementPage(sender)) {
    base::SingleThreadTaskRunner::GetCurrentDefault()->PostTask(
        FROM_HERE, base::BindOnce(
            [](extensions::ManagementUninstallFunctionBase* source) {
              source->OnExtensionUninstallDialogClosed(false, std::u16string());
            }, base::Unretained(function)));
    return std::make_unique<ChromorphUninstallDialogDelegate>();
  }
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
            if (success) FlushPreferences(function->browser_context());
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
