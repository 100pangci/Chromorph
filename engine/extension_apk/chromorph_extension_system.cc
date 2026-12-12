// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#include "engine/extension_apk/chromorph_extension_system.h"

#include <optional>
#include <utility>

#include "components/keyed_service/content/browser_context_dependency_manager.h"
#include "components/value_store/value_store_factory_impl.h"
#include "content/public/browser/browser_context.h"
#include "extensions/browser/extension_prefs_factory.h"
#include "extensions/browser/extension_registry_factory.h"
#include "extensions/browser/load_error_reporter.h"
#include "extensions/browser/management_policy.h"
#include "extensions/browser/null_app_sorting.h"
#include "extensions/browser/process_manager_factory.h"
#include "extensions/browser/quota_service.h"
#include "extensions/browser/renderer_startup_helper.h"
#include "extensions/browser/service_worker_manager.h"
#include "extensions/browser/state_store.h"
#include "extensions/browser/user_script_manager.h"

namespace chromorph {

ChromorphExtensionSystem::ChromorphExtensionSystem(
    content::BrowserContext* context)
    : context_(context) {
  store_factory_ = base::MakeRefCounted<value_store::ValueStoreFactoryImpl>(
      context_->GetPath());

  // Mirrors ChromeExtensionSystem::Shared::InitPrefs(): the STATE store is
  // deferred because startup is hot; rules and dynamic user scripts must be
  // readable before any network request is issued.
  state_store_ = std::make_unique<extensions::StateStore>(
      context_, store_factory_, extensions::StateStore::BackendType::STATE,
      /*deferred_load=*/true);
  rules_store_ = std::make_unique<extensions::StateStore>(
      context_, store_factory_, extensions::StateStore::BackendType::RULES,
      /*deferred_load=*/false);
  dynamic_user_scripts_store_ = std::make_unique<extensions::StateStore>(
      context_, store_factory_, extensions::StateStore::BackendType::SCRIPTS,
      /*deferred_load=*/false);
}

ChromorphExtensionSystem::~ChromorphExtensionSystem() = default;

void ChromorphExtensionSystem::InitForRegularProfile(bool extensions_enabled) {
  if (user_script_manager_) {
    return;  // Already initialized.
  }

  // ChromeExtensionSystem::Shared::Init() does this before anything can load
  // an extension. SandboxedUnpacker reports a parse/signature failure through
  // this singleton, which CHECKs if it was never initialized; there is no UI
  // to attach, so noisy errors stay off.
  extensions::LoadErrorReporter::Init(/*enable_noisy_errors=*/false);

  service_worker_manager_ =
      std::make_unique<extensions::ServiceWorkerManager>(context_);
  user_script_manager_ =
      std::make_unique<extensions::UserScriptManager>(context_);
  management_policy_ = std::make_unique<extensions::ManagementPolicy>();
  quota_service_ = std::make_unique<extensions::QuotaService>();
  app_sorting_ = std::make_unique<extensions::NullAppSorting>();
}

extensions::ExtensionService*
ChromorphExtensionSystem::extension_service() {
  return nullptr;
}

extensions::ManagementPolicy*
ChromorphExtensionSystem::management_policy() {
  return management_policy_.get();
}

extensions::ServiceWorkerManager*
ChromorphExtensionSystem::service_worker_manager() {
  return service_worker_manager_.get();
}

extensions::UserScriptManager*
ChromorphExtensionSystem::user_script_manager() {
  return user_script_manager_.get();
}

extensions::StateStore* ChromorphExtensionSystem::state_store() {
  return state_store_.get();
}

extensions::StateStore* ChromorphExtensionSystem::rules_store() {
  return rules_store_.get();
}

extensions::StateStore* ChromorphExtensionSystem::dynamic_user_scripts_store() {
  return dynamic_user_scripts_store_.get();
}

scoped_refptr<value_store::ValueStoreFactory>
ChromorphExtensionSystem::store_factory() {
  return store_factory_;
}

extensions::QuotaService* ChromorphExtensionSystem::quota_service() {
  return quota_service_.get();
}

extensions::AppSorting* ChromorphExtensionSystem::app_sorting() {
  return app_sorting_.get();
}

const base::OneShotEvent& ChromorphExtensionSystem::ready() const {
  return ready_;
}

bool ChromorphExtensionSystem::is_ready() const {
  return ready_.is_signaled();
}

extensions::ContentVerifier* ChromorphExtensionSystem::content_verifier() {
  return nullptr;
}

void ChromorphExtensionSystem::InstallUpdate(
    const extensions::ExtensionId& extension_id,
    const std::string& public_key,
    const base::FilePath& unpacked_dir,
    bool install_immediately,
    InstallUpdateCallback install_update_callback) {
  // There is no updater in the standalone runtime. Report "no update".
  std::move(install_update_callback).Run(std::nullopt);
}

void ChromorphExtensionSystem::PerformActionBasedOnOmahaAttributes(
    const extensions::ExtensionId& extension_id,
    const base::DictValue& attributes) {}

void ChromorphExtensionSystem::SignalReady() {
  ready_.Signal();
}

ChromorphExtensionSystemFactory::ChromorphExtensionSystemFactory()
    : ExtensionSystemProvider("ChromorphExtensionSystem",
                              BrowserContextDependencyManager::GetInstance()) {
  DependsOn(extensions::ExtensionPrefsFactory::GetInstance());
  DependsOn(extensions::ExtensionRegistryFactory::GetInstance());
  // Mirrors ChromeExtensionSystemSharedFactory: ProcessManager and
  // RendererStartupHelper are consulted while extensions are loaded and must
  // outlive the ExtensionSystem that owns their consumers.
  DependsOn(extensions::ProcessManagerFactory::GetInstance());
  DependsOn(extensions::RendererStartupHelperFactory::GetInstance());
}

ChromorphExtensionSystemFactory::~ChromorphExtensionSystemFactory() = default;

// static
ChromorphExtensionSystemFactory*
ChromorphExtensionSystemFactory::GetInstance() {
  static base::NoDestructor<ChromorphExtensionSystemFactory> instance;
  return instance.get();
}

ChromorphExtensionSystem*
ChromorphExtensionSystemFactory::GetForBrowserContext(
    content::BrowserContext* context) {
  return static_cast<ChromorphExtensionSystem*>(
      GetServiceForBrowserContext(context, /*create=*/true));
}

std::unique_ptr<KeyedService>
ChromorphExtensionSystemFactory::BuildServiceInstanceForBrowserContext(
    content::BrowserContext* context) const {
  return std::make_unique<ChromorphExtensionSystem>(context);
}

content::BrowserContext*
ChromorphExtensionSystemFactory::GetBrowserContextToUse(
    content::BrowserContext* context) const {
  return context;
}

bool ChromorphExtensionSystemFactory::ServiceIsCreatedWithBrowserContext()
    const {
  return true;
}

}  // namespace chromorph
