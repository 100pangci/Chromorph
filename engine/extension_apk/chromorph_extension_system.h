// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#ifndef ENGINE_EXTENSION_APK_CHROMORPH_EXTENSION_SYSTEM_H_
#define ENGINE_EXTENSION_APK_CHROMORPH_EXTENSION_SYSTEM_H_

#include <memory>

#include "base/memory/raw_ptr.h"
#include "base/memory/scoped_refptr.h"
#include "base/no_destructor.h"
#include "base/one_shot_event.h"
#include "extensions/browser/extension_system.h"
#include "extensions/browser/extension_system_provider.h"

namespace value_store {
class ValueStoreFactory;
}

namespace chromorph {

// A minimal ExtensionSystem implementation. It owns the extension state
// stores, the service worker/user script managers and the policy/quota
// services, but deliberately does not own an ExtensionService (which is a
// Chrome-specific loader) or a ContentVerifier.
class ChromorphExtensionSystem : public extensions::ExtensionSystem {
 public:
  explicit ChromorphExtensionSystem(content::BrowserContext* context);
  ~ChromorphExtensionSystem() override;

  ChromorphExtensionSystem(const ChromorphExtensionSystem&) = delete;
  ChromorphExtensionSystem& operator=(const ChromorphExtensionSystem&) =
      delete;

  // extensions::ExtensionSystem:
  void InitForRegularProfile(bool extensions_enabled) override;
  extensions::ExtensionService* extension_service() override;
  extensions::ManagementPolicy* management_policy() override;
  extensions::ServiceWorkerManager* service_worker_manager() override;
  extensions::UserScriptManager* user_script_manager() override;
  extensions::StateStore* state_store() override;
  extensions::StateStore* rules_store() override;
  extensions::StateStore* dynamic_user_scripts_store() override;
  scoped_refptr<value_store::ValueStoreFactory> store_factory() override;
  extensions::QuotaService* quota_service() override;
  extensions::AppSorting* app_sorting() override;
  const base::OneShotEvent& ready() const override;
  bool is_ready() const override;
  extensions::ContentVerifier* content_verifier() override;
  void InstallUpdate(const extensions::ExtensionId& extension_id,
                     const std::string& public_key,
                     const base::FilePath& unpacked_dir,
                     bool install_immediately,
                     InstallUpdateCallback install_update_callback) override;
  void PerformActionBasedOnOmahaAttributes(
      const extensions::ExtensionId& extension_id,
      const base::DictValue& attributes) override;

  // Signals that startup work (including the initial extension loads) has
  // completed. ProcessManager and UserScriptManager wait on this event.
  void SignalReady();

 private:
  raw_ptr<content::BrowserContext> context_;
  scoped_refptr<value_store::ValueStoreFactory> store_factory_;
  std::unique_ptr<extensions::StateStore> state_store_;
  std::unique_ptr<extensions::StateStore> rules_store_;
  std::unique_ptr<extensions::StateStore> dynamic_user_scripts_store_;
  std::unique_ptr<extensions::ServiceWorkerManager> service_worker_manager_;
  std::unique_ptr<extensions::UserScriptManager> user_script_manager_;
  std::unique_ptr<extensions::ManagementPolicy> management_policy_;
  std::unique_ptr<extensions::QuotaService> quota_service_;
  std::unique_ptr<extensions::AppSorting> app_sorting_;
  base::OneShotEvent ready_;
};

// Provides the ChromorphExtensionSystem as a per-BrowserContext keyed service.
class ChromorphExtensionSystemFactory : public extensions::ExtensionSystemProvider {
 public:
  static ChromorphExtensionSystemFactory* GetInstance();

  ChromorphExtensionSystemFactory(const ChromorphExtensionSystemFactory&) =
      delete;
  ChromorphExtensionSystemFactory& operator=(
      const ChromorphExtensionSystemFactory&) = delete;

  // extensions::ExtensionSystemProvider:
  ChromorphExtensionSystem* GetForBrowserContext(
      content::BrowserContext* context) override;

 private:
  friend base::NoDestructor<ChromorphExtensionSystemFactory>;

  ChromorphExtensionSystemFactory();
  ~ChromorphExtensionSystemFactory() override;

  // BrowserContextKeyedServiceFactory:
  std::unique_ptr<KeyedService> BuildServiceInstanceForBrowserContext(
      content::BrowserContext* context) const override;
  content::BrowserContext* GetBrowserContextToUse(
      content::BrowserContext* context) const override;
  bool ServiceIsCreatedWithBrowserContext() const override;
};

}  // namespace chromorph

#endif  // ENGINE_EXTENSION_APK_CHROMORPH_EXTENSION_SYSTEM_H_
