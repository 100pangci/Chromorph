// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#ifndef ENGINE_EXTENSION_APK_CHROMORPH_DEVELOPER_PRIVATE_EVENT_ROUTER_H_
#define ENGINE_EXTENSION_APK_CHROMORPH_DEVELOPER_PRIVATE_EVENT_ROUTER_H_

#include <memory>
#include <string>
#include <vector>

#include "base/memory/raw_ptr.h"
#include "base/memory/weak_ptr.h"
#include "base/scoped_observation.h"
#include "chrome/common/extensions/api/developer_private.h"
#include "components/prefs/pref_change_registrar.h"
#include "extensions/browser/extension_prefs_observer.h"
#include "extensions/browser/extension_registry_observer.h"
#include "extensions/browser/permissions_manager.h"
#include "extensions/browser/warning_service.h"

namespace content {
class BrowserContext;
}

namespace extensions {
class ExtensionPrefs;
class ExtensionRegistry;
}  // namespace extensions

namespace chromorph {

class ChromorphExtensionInfoGenerator;

// Middle-layer replacement for
// chrome/browser/extensions/api/developer_private/developer_private_event_router.cc.
//
// The upstream router observes chrome/browser services (ErrorConsole,
// CommandService, ToolbarActionsModel, ...) that the runtime does not link.
// This router observes the services the runtime does own and emits the same
// developerPrivate events with the same payloads, so the upstream
// chrome://extensions page refreshes through its normal event path:
//   - extension registry changes   -> onItemStateChanged
//   - extension prefs changes      -> onItemStateChanged (prefsChanged)
//   - permissions changes          -> onItemStateChanged (permissionsChanged)
//   - warning changes              -> onItemStateChanged (warningsChanged)
//   - developer-mode/pin pref      -> onProfileStateChanged
// Events are fanned out through the runtime's real EventRouter, which reaches
// the page's registered API listeners in its extension renderer.
class ChromorphDeveloperPrivateEventRouter
    : public extensions::ExtensionRegistryObserver,
      public extensions::ExtensionPrefsObserver,
      public extensions::PermissionsManager::Observer,
      public extensions::WarningService::Observer {
 public:
  explicit ChromorphDeveloperPrivateEventRouter(
      content::BrowserContext* browser_context);
  ChromorphDeveloperPrivateEventRouter(
      const ChromorphDeveloperPrivateEventRouter&) = delete;
  ChromorphDeveloperPrivateEventRouter& operator=(
      const ChromorphDeveloperPrivateEventRouter&) = delete;
  ~ChromorphDeveloperPrivateEventRouter() override;

  // extensions::ExtensionRegistryObserver:
  void OnExtensionLoaded(content::BrowserContext* browser_context,
                         const extensions::Extension* extension) override;
  void OnExtensionUnloaded(content::BrowserContext* browser_context,
                           const extensions::Extension* extension,
                           extensions::UnloadedExtensionReason reason) override;
  void OnExtensionInstalled(content::BrowserContext* browser_context,
                            const extensions::Extension* extension,
                            bool is_update) override;
  void OnExtensionUninstalled(content::BrowserContext* browser_context,
                              const extensions::Extension* extension,
                              extensions::UninstallReason reason) override;

  // extensions::ExtensionPrefsObserver:
  void OnExtensionPrefsUpdated(
      const extensions::ExtensionId& extension_id) override;
  void OnExtensionDisableReasonsChanged(
      const extensions::ExtensionId& extension_id,
      extensions::DisableReasonSet disable_reasons) override;

  // extensions::PermissionsManager::Observer:
  void OnExtensionPermissionsUpdated(
      const extensions::Extension& extension,
      const extensions::PermissionSet& permissions,
      extensions::PermissionsManager::UpdateReason reason) override;

  // extensions::WarningService::Observer:
  void ExtensionWarningsChanged(
      const extensions::ExtensionIdSet& affected_extensions) override;

 private:
  void BroadcastItemStateChanged(
      extensions::api::developer_private::EventType event_type,
      const extensions::ExtensionId& extension_id);
  void OnItemStateChangedHelper(
      extensions::api::developer_private::EventType event_type,
      extensions::ExtensionId extension_id,
      std::unique_ptr<ChromorphExtensionInfoGenerator> info_generator,
      std::vector<extensions::api::developer_private::ExtensionInfo> infos);
  void BroadcastProfileStateChanged();
  void OnToolbarPinnedActionsChanged();
  void OnProfilePrefChanged(const std::string& pref_name);

  raw_ptr<content::BrowserContext> browser_context_;
  raw_ptr<extensions::ExtensionPrefs> extension_prefs_;

  base::ScopedObservation<extensions::ExtensionRegistry,
                          extensions::ExtensionRegistryObserver>
      registry_observation_{this};
  base::ScopedObservation<extensions::ExtensionPrefs,
                          extensions::ExtensionPrefsObserver>
      prefs_observation_{this};
  base::ScopedObservation<extensions::PermissionsManager,
                          extensions::PermissionsManager::Observer>
      permissions_observation_{this};
  base::ScopedObservation<extensions::WarningService,
                          extensions::WarningService::Observer>
      warnings_observation_{this};

  PrefChangeRegistrar pref_change_registrar_;

  base::WeakPtrFactory<ChromorphDeveloperPrivateEventRouter> weak_factory_{
      this};
};

}  // namespace chromorph

#endif  // ENGINE_EXTENSION_APK_CHROMORPH_DEVELOPER_PRIVATE_EVENT_ROUTER_H_
