// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#include "engine/extension_apk/chromorph_developer_private_event_router.h"

#include <utility>

#include "base/android/jni_android.h"
#include "base/functional/bind.h"
#include "base/memory/scoped_refptr.h"
#include "components/prefs/pref_service.h"
#include "components/user_prefs/user_prefs.h"
#include "content/public/browser/browser_context.h"
#include "engine/extension_apk/chromorph_content_world.h"
#include "engine/extension_apk/chromorph_developer_prefs.h"
#include "engine/extension_apk/chromorph_extension_info_generator.h"
#include "engine/extension_apk/chromorph_profile_info.h"
#include "extensions/browser/event_router.h"
#include "extensions/browser/extension_event_histogram_value.h"
#include "extensions/browser/extension_prefs.h"
#include "extensions/browser/extension_registry.h"
#include "extensions/browser/permissions_manager.h"
#include "extensions/browser/pref_names.h"
#include "extensions/browser/ui_util.h"
#include "extensions/browser/warning_service.h"
#include "extensions/common/extension.h"
#include "engine/extension_apk/extension_runtime_jni_headers/ExtensionRuntimeService_jni.h"

namespace chromorph {

namespace developer = extensions::api::developer_private;

ChromorphDeveloperPrivateEventRouter::ChromorphDeveloperPrivateEventRouter(
    content::BrowserContext* browser_context)
    : browser_context_(browser_context),
      extension_prefs_(extensions::ExtensionPrefs::Get(browser_context)) {
  if (auto* registry = extensions::ExtensionRegistry::Get(browser_context_)) {
    registry_observation_.Observe(registry);
  }
  if (extension_prefs_) {
    prefs_observation_.Observe(extension_prefs_);
  }
  if (auto* permissions =
          extensions::PermissionsManager::Get(browser_context_)) {
    permissions_observation_.Observe(permissions);
  }
  if (auto* warnings = extensions::WarningService::Get(browser_context_)) {
    warnings_observation_.Observe(warnings);
  }
  if (PrefService* prefs = user_prefs::UserPrefs::Get(browser_context_)) {
    pref_change_registrar_.Init(prefs);
    pref_change_registrar_.Add(
        extensions::pref_names::kPinnedExtensions,
        base::BindRepeating(
            &ChromorphDeveloperPrivateEventRouter::OnToolbarPinnedActionsChanged,
            weak_factory_.GetWeakPtr()));
    pref_change_registrar_.Add(
        kExtensionsUIDeveloperModePref,
        base::BindRepeating(
            &ChromorphDeveloperPrivateEventRouter::OnProfilePrefChanged,
            weak_factory_.GetWeakPtr(),
            std::string(kExtensionsUIDeveloperModePref)));
    pref_change_registrar_.Add(
        kExtensionsPinnedByDefaultPref,
        base::BindRepeating(
            &ChromorphDeveloperPrivateEventRouter::OnProfilePrefChanged,
            weak_factory_.GetWeakPtr(),
            std::string(kExtensionsPinnedByDefaultPref)));
  }
}

ChromorphDeveloperPrivateEventRouter::~ChromorphDeveloperPrivateEventRouter() =
    default;

void ChromorphDeveloperPrivateEventRouter::OnToolbarPinnedActionsChanged() {
  // ToolbarActionsModel is outside the runtime closure. Observe the same
  // profile list, including writes from the menu and developerPrivate.
  extension_prefs_->pref_service()->CommitPendingWrite();
  ::org::chromorph::extension_runtime::ExtensionRuntimeServiceJni::onToolbarChanged(
      base::android::AttachCurrentThread());
  const auto& enabled =
      extensions::ExtensionRegistry::Get(browser_context_)->enabled_extensions();
  for (const auto& extension : enabled) {
    if (extensions::ui_util::ShouldDisplayInExtensionSettings(*extension)) {
      BroadcastItemStateChanged(developer::EventType::kPinnedActionsChanged,
                                extension->id());
    }
  }
}

void ChromorphDeveloperPrivateEventRouter::OnExtensionLoaded(
    content::BrowserContext* browser_context,
    const extensions::Extension* extension) {
  BroadcastItemStateChanged(developer::EventType::kLoaded, extension->id());
  ::org::chromorph::extension_runtime::ExtensionRuntimeServiceJni::onToolbarChanged(
      base::android::AttachCurrentThread());
}

void ChromorphDeveloperPrivateEventRouter::OnExtensionUnloaded(
    content::BrowserContext* browser_context,
    const extensions::Extension* extension,
    extensions::UnloadedExtensionReason reason) {
  RevokeSavedWorlds(extension->id());
  BroadcastItemStateChanged(developer::EventType::kUnloaded, extension->id());
  ::org::chromorph::extension_runtime::ExtensionRuntimeServiceJni::onToolbarChanged(
      base::android::AttachCurrentThread());
}

void ChromorphDeveloperPrivateEventRouter::OnExtensionInstalled(
    content::BrowserContext* browser_context,
    const extensions::Extension* extension,
    bool is_update) {
  BroadcastItemStateChanged(developer::EventType::kInstalled, extension->id());
}

void ChromorphDeveloperPrivateEventRouter::OnExtensionUninstalled(
    content::BrowserContext* browser_context,
    const extensions::Extension* extension,
    extensions::UninstallReason reason) {
  if (extensions::ui_util::ShouldDisplayInExtensionSettings(*extension)) {
    BroadcastItemStateChanged(developer::EventType::kUninstalled,
                              extension->id());
  }
}

void ChromorphDeveloperPrivateEventRouter::OnExtensionPrefsUpdated(
    const extensions::ExtensionId& extension_id) {
  BroadcastItemStateChanged(developer::EventType::kPrefsChanged, extension_id);
}

void ChromorphDeveloperPrivateEventRouter::OnExtensionDisableReasonsChanged(
    const extensions::ExtensionId& extension_id,
    extensions::DisableReasonSet disable_reasons) {
  BroadcastItemStateChanged(developer::EventType::kPrefsChanged, extension_id);
}

void ChromorphDeveloperPrivateEventRouter::OnExtensionPermissionsUpdated(
    const extensions::Extension& extension,
    const extensions::PermissionSet& permissions,
    extensions::PermissionsManager::UpdateReason reason) {
  RevokeSavedWorlds(extension.id());
  BroadcastItemStateChanged(developer::EventType::kPermissionsChanged,
                            extension.id());
}

void ChromorphDeveloperPrivateEventRouter::ExtensionWarningsChanged(
    const extensions::ExtensionIdSet& affected_extensions) {
  for (const extensions::ExtensionId& id : affected_extensions) {
    BroadcastItemStateChanged(developer::EventType::kWarningsChanged, id);
  }
}

void ChromorphDeveloperPrivateEventRouter::BroadcastItemStateChanged(
    developer::EventType event_type,
    const extensions::ExtensionId& extension_id) {
  if (!browser_context_) {
    return;
  }
  auto info_generator =
      std::make_unique<ChromorphExtensionInfoGenerator>(browser_context_);
  info_generator->CreateExtensionInfo(
      extension_id,
      base::BindOnce(
          &ChromorphDeveloperPrivateEventRouter::OnItemStateChangedHelper,
          weak_factory_.GetWeakPtr(), event_type, std::move(extension_id),
          std::move(info_generator)));
}

void ChromorphDeveloperPrivateEventRouter::OnItemStateChangedHelper(
    developer::EventType event_type,
    extensions::ExtensionId extension_id,
    std::unique_ptr<ChromorphExtensionInfoGenerator> info_generator,
    std::vector<developer::ExtensionInfo> infos) {
  auto* event_router = extensions::EventRouter::Get(browser_context_);
  if (!event_router) {
    return;
  }

  developer::EventData event_data;
  event_data.event_type = event_type;
  event_data.item_id = extension_id;
  if (!infos.empty()) {
    event_data.extension_info = std::move(infos[0]);
  }

  auto args = base::MakeRefCounted<extensions::EventArgs>();
  args->data.Append(event_data.ToValue());
  auto event = std::make_unique<extensions::Event>(
      extensions::events::DEVELOPER_PRIVATE_ON_ITEM_STATE_CHANGED,
      developer::OnItemStateChanged::kEventName, std::move(args));
  event_router->BroadcastEvent(std::move(event));
}

void ChromorphDeveloperPrivateEventRouter::BroadcastProfileStateChanged() {
  auto* event_router = extensions::EventRouter::Get(browser_context_);
  if (!event_router) {
    return;
  }

  auto args = base::MakeRefCounted<extensions::EventArgs>();
  args->data.Append(CreateProfileInfo(browser_context_).ToValue());
  auto event = std::make_unique<extensions::Event>(
      extensions::events::DEVELOPER_PRIVATE_ON_PROFILE_STATE_CHANGED,
      developer::OnProfileStateChanged::kEventName, std::move(args));
  event_router->BroadcastEvent(std::move(event));
}

void ChromorphDeveloperPrivateEventRouter::OnProfilePrefChanged(
    const std::string& pref_name) {
  BroadcastProfileStateChanged();
}

}  // namespace chromorph
