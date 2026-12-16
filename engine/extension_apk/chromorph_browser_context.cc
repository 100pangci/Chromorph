// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#include "engine/extension_apk/chromorph_browser_context.h"

#include <utility>

#include "components/keyed_service/content/browser_context_dependency_manager.h"
#include "components/keyed_service/core/dependency_manager.h"
#include "components/keyed_service/core/simple_dependency_manager.h"
#include "components/keyed_service/core/simple_factory_key.h"
#include "components/keyed_service/core/simple_key_map.h"
#include "engine/extension_apk/chromorph_extensions_browser_client.h"

namespace chromorph {

ChromorphBrowserContext::ChromorphBrowserContext(const base::FilePath& path)
    : path_(path) {
  key_ = std::make_unique<SimpleFactoryKey>(path_, /*off_the_record=*/false);
  SimpleKeyMap::GetInstance()->Associate(this, key_.get());
}

ChromorphBrowserContext::~ChromorphBrowserContext() {
  auto* client = static_cast<ChromorphExtensionsBrowserClient*>(
      extensions::ExtensionsBrowserClient::Get());
  const bool is_main = client && client->main_context() == this;
  if (is_main) {
    client->DetachContextObservers();
  }
  NotifyWillBeDestroyed();

  // The SimpleDependencyManager must be passed after the
  // BrowserContextDependencyManager: keyed services in the latter can depend on
  // services in the former.
  DependencyManager::PerformInterlockedTwoPhaseShutdown(
      BrowserContextDependencyManager::GetInstance(), this,
      SimpleDependencyManager::GetInstance(), key_.get());

  // Shutdown may synchronously complete a pending worker registration.
  // ExtensionRegistry::Get and EventRouter::Get still redirect through this
  // profile until the keyed services above have all been destroyed.
  if (is_main) {
    client->ClearMainContext();
  }
  SimpleKeyMap::GetInstance()->Dissociate(this);

  ShutdownStoragePartitions();
}

base::FilePath ChromorphBrowserContext::GetPath() const {
  return path_;
}

std::unique_ptr<content::ZoomLevelDelegate>
ChromorphBrowserContext::CreateZoomLevelDelegate(const base::FilePath&) {
  return nullptr;
}

bool ChromorphBrowserContext::IsOffTheRecord() {
  return false;
}

content::DownloadManagerDelegate*
ChromorphBrowserContext::GetDownloadManagerDelegate() {
  return nullptr;
}

content::BrowserPluginGuestManager*
ChromorphBrowserContext::GetGuestManager() {
  return nullptr;
}

storage::SpecialStoragePolicy*
ChromorphBrowserContext::GetSpecialStoragePolicy() {
  return nullptr;
}

content::PlatformNotificationService*
ChromorphBrowserContext::GetPlatformNotificationService() {
  return nullptr;
}

content::PushMessagingService*
ChromorphBrowserContext::GetPushMessagingService() {
  return nullptr;
}

content::StorageNotificationService*
ChromorphBrowserContext::GetStorageNotificationService() {
  return nullptr;
}

content::SSLHostStateDelegate*
ChromorphBrowserContext::GetSSLHostStateDelegate() {
  return nullptr;
}

content::PermissionControllerDelegate*
ChromorphBrowserContext::GetPermissionControllerDelegate() {
  return nullptr;
}

content::ReduceAcceptLanguageControllerDelegate*
ChromorphBrowserContext::GetReduceAcceptLanguageControllerDelegate() {
  return nullptr;
}

content::ClientHintsControllerDelegate*
ChromorphBrowserContext::GetClientHintsControllerDelegate() {
  return nullptr;
}

content::BackgroundFetchDelegate*
ChromorphBrowserContext::GetBackgroundFetchDelegate() {
  return nullptr;
}

content::BackgroundSyncController*
ChromorphBrowserContext::GetBackgroundSyncController() {
  return nullptr;
}

content::BrowsingDataRemoverDelegate*
ChromorphBrowserContext::GetBrowsingDataRemoverDelegate() {
  return nullptr;
}

}  // namespace chromorph
