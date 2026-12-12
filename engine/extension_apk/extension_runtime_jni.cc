// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#include <jni.h>

#include <cstdint>
#include <memory>
#include <optional>
#include <string>
#include <utility>
#include <vector>

#include "base/android/jni_android.h"
#include "base/base_paths.h"
#include "base/base_paths_android.h"
#include "base/check.h"
#include "base/files/file_path.h"
#include "base/files/file_util.h"
#include "base/functional/bind.h"
#include "base/json/json_writer.h"
#include "base/location.h"
#include "base/memory/scoped_refptr.h"
#include "base/no_destructor.h"
#include "base/path_service.h"
#include "base/process/process_handle.h"
#include "base/synchronization/lock.h"
#include "base/task/sequenced_task_runner.h"
#include "base/task/task_traits.h"
#include "base/task/thread_pool.h"
#include "base/thread_annotations.h"
#include "base/threading/thread_checker.h"
#include "base/time/time.h"
#include "base/timer/timer.h"
#include "base/values.h"
#include "components/keyed_service/content/browser_context_dependency_manager.h"
#include "components/pref_registry/pref_registry_syncable.h"
#include "components/prefs/pref_service.h"
#include "components/prefs/pref_service_factory.h"
#include "components/user_prefs/user_prefs.h"
#include "content/public/browser/browser_context.h"
#include "content/public/browser/browser_thread.h"
#include "engine/extension_apk/chromorph_browser_context.h"
#include "engine/extension_apk/chromorph_extension_loader.h"
#include "engine/extension_apk/chromorph_extension_system.h"
#include "engine/extension_apk/chromorph_extensions_browser_client.h"
#include "extensions/browser/api/declarative_net_request/composite_matcher.h"
#include "extensions/browser/api/declarative_net_request/rule_counts.h"
#include "extensions/browser/api/declarative_net_request/rules_monitor_service.h"
#include "extensions/browser/api/declarative_net_request/ruleset_manager.h"
#include "extensions/browser/api/declarative_net_request/ruleset_matcher.h"
#include "extensions/browser/api/storage/storage_area_namespace.h"
#include "extensions/browser/api/storage/storage_frontend.h"
#include "extensions/browser/browser_context_keyed_service_factories.h"
#include "extensions/browser/delayed_install_manager_factory.h"
#include "extensions/browser/extension_prefs.h"
#include "extensions/browser/extension_prefs_factory.h"
#include "extensions/browser/extension_registrar.h"
#include "extensions/browser/extension_registrar_factory.h"
#include "extensions/browser/extension_registry.h"
#include "extensions/browser/extension_registry_factory.h"
#include "extensions/browser/extensions_browser_client.h"
#include "extensions/browser/permissions_manager.h"
#include "extensions/browser/process_manager.h"
#include "extensions/browser/renderer_startup_helper.h"
#include "extensions/browser/service_worker/worker_id.h"
#include "extensions/common/api/declarative_net_request/dnr_manifest_data.h"
#include "extensions/common/constants.h"
#include "extensions/common/extension.h"
#include "third_party/jni_zero/jni_zero.h"

// Must come after all headers that specialize FromJniType() / ToJniType().
#include "engine/extension_apk/extension_runtime_jni_headers/ExtensionRuntimeService_jni.h"

namespace org::chromorph::extension_runtime {
namespace {

using extensions::declarative_net_request::CompositeMatcher;
using extensions::declarative_net_request::DNRManifestData;
using extensions::declarative_net_request::RulesMonitorService;
using extensions::declarative_net_request::RulesetMatcher;

// Owns everything created by a successful (or partially successful) start.
// The content browser process intentionally leaks its core singletons; stop
// only tears down the extension profile so the service can be restarted within
// the same process.
struct RuntimeState {
  base::Lock lock;
  std::string status_json GUARDED_BY(lock) = R"({"ready":false})";
  // Invalidates callbacks from a start that has already been superseded or
  // stopped. Guarded by |lock|; the profile fields below are UI-thread only.
  uint64_t generation GUARDED_BY(lock) = 0;

  // UI-thread only.
  std::unique_ptr<::chromorph::ChromorphBrowserContext> context;
  std::unique_ptr<::chromorph::ChromorphExtensionLoader> loader;
  std::unique_ptr<PrefService> prefs;
  scoped_refptr<const extensions::Extension> extension;
  scoped_refptr<const extensions::Extension> g4_extension;

  // Status without the G4 probe fields. The probe timer merges its own
  // dictionary in before publishing, so the G3 fields stay stable while the
  // storage result arrives asynchronously.
  base::DictValue status_base;
  base::DictValue g4_status;
  std::unique_ptr<base::RepeatingTimer> probe_timer;
  bool storage_probe_in_flight = false;
};

RuntimeState* GetRuntimeState() {
  static base::NoDestructor<RuntimeState> state;
  return state.get();
}

void StoreStatus(const std::string& json) {
  RuntimeState* state = GetRuntimeState();
  base::AutoLock lock(state->lock);
  state->status_json = json;
}

uint64_t BeginGeneration() {
  RuntimeState* state = GetRuntimeState();
  base::AutoLock lock(state->lock);
  return ++state->generation;
}

void InvalidateGeneration() {
  RuntimeState* state = GetRuntimeState();
  base::AutoLock lock(state->lock);
  ++state->generation;
}

bool IsCurrentGeneration(uint64_t generation) {
  RuntimeState* state = GetRuntimeState();
  base::AutoLock lock(state->lock);
  return state->generation == generation;
}

void StoreStatusForGeneration(uint64_t generation, const std::string& json) {
  RuntimeState* state = GetRuntimeState();
  base::AutoLock lock(state->lock);
  if (state->generation != generation) {
    return;
  }
  state->status_json = json;
}

std::string StatusJson(base::DictValue dict) {
  std::optional<std::string> json =
      base::WriteJson(base::Value(std::move(dict)));
  return json.value_or(R"({"ready":false,"error":"json serialization failed"})");
}

void PublishStatusForGeneration(uint64_t generation) {
  RuntimeState* state = GetRuntimeState();
  if (!IsCurrentGeneration(generation)) {
    return;
  }
  base::DictValue dict = state->status_base.Clone();
  if (state->g4_extension) {
    dict.Set("g4", state->g4_status.Clone());
  }
  StoreStatusForGeneration(generation, StatusJson(std::move(dict)));
}

void SetBaseStatusAndPublish(uint64_t generation, base::DictValue base) {
  if (!IsCurrentGeneration(generation)) {
    return;
  }
  RuntimeState* state = GetRuntimeState();
  state->status_base = std::move(base);
  PublishStatusForGeneration(generation);
}

void OnStorageProbeDone(uint64_t generation,
                        extensions::StorageFrontend::GetResult result) {
  if (!IsCurrentGeneration(generation)) {
    return;
  }
  RuntimeState* state = GetRuntimeState();
  state->storage_probe_in_flight = false;
  if (!state->g4_extension) {
    return;
  }
  if (result.status.success && result.data) {
    state->g4_status.Set("storage_local", std::move(*result.data));
  } else {
    state->g4_status.Set(
        "storage_error",
        result.status.error.value_or("storage read returned no data"));
  }
  PublishStatusForGeneration(generation);
}

void ProbeG4Status(uint64_t generation) {
  RuntimeState* state = GetRuntimeState();
  if (!IsCurrentGeneration(generation) || !state->context ||
      !state->g4_extension) {
    return;
  }

  base::DictValue g4;
  g4.Set("extension_id", state->g4_extension->id());
  g4.Set("extension_name", state->g4_extension->name());
  g4.Set("extension_version", state->g4_extension->VersionString());
  // Preserve the last storage result while refreshing worker and DNR state.
  for (const char* key : {"storage_local", "storage_error"}) {
    if (const base::Value* value = state->g4_status.Find(key)) {
      g4.Set(key, value->Clone());
    }
  }

  extensions::ProcessManager* process_manager =
      extensions::ProcessManager::Get(state->context.get());
  base::ListValue workers;
  if (process_manager) {
    for (const extensions::WorkerId& worker :
         process_manager->GetServiceWorkersForExtension(
             state->g4_extension->id())) {
      base::DictValue entry;
      entry.Set("render_process_id",
                static_cast<int>(worker.render_process_id.GetUnsafeValue()));
      // WorkerId::version_id is int64; base::DictValue only has int/double
      // numeric overloads, so widen it explicitly.
      entry.Set("version_id", static_cast<double>(worker.version_id));
      entry.Set("thread_id", worker.thread_id);
      workers.Append(std::move(entry));
    }
  }
  g4.Set("worker_count", static_cast<int>(workers.size()));
  g4.Set("workers", std::move(workers));

  base::ListValue rulesets;
  if (RulesMonitorService* rules_monitor =
          RulesMonitorService::Get(state->context.get())) {
    if (CompositeMatcher* matcher =
            rules_monitor->ruleset_manager()->GetMatcherForExtension(
                state->g4_extension->id())) {
      for (const std::unique_ptr<RulesetMatcher>& ruleset :
           matcher->matchers()) {
        base::DictValue entry;
        const extensions::declarative_net_request::RuleCounts counts =
            ruleset->GetRuleCounts();
        entry.Set("ruleset_id", ruleset->id().GetUnsafeValue());
        entry.Set("rule_count", static_cast<int>(counts.rule_count));
        entry.Set("regex_rule_count", static_cast<int>(counts.regex_rule_count));
        for (const DNRManifestData::RulesetInfo& info :
             DNRManifestData::GetRulesets(*state->g4_extension)) {
          if (info.id == ruleset->id()) {
            entry.Set("manifest_id", info.manifest_id);
            break;
          }
        }
        rulesets.Append(std::move(entry));
      }
    }
  }
  g4.Set("dnr_rulesets", std::move(rulesets));

  state->g4_status = std::move(g4);
  PublishStatusForGeneration(generation);

  if (state->storage_probe_in_flight) {
    return;
  }
  extensions::StorageFrontend* storage_frontend =
      extensions::StorageFrontend::Get(state->context.get());
  if (!storage_frontend) {
    state->g4_status.Set("storage_error", "StorageFrontend unavailable");
    PublishStatusForGeneration(generation);
    return;
  }
  state->storage_probe_in_flight = true;
  storage_frontend->GetValues(
      state->g4_extension, extensions::StorageAreaNamespace::kLocal,
      std::nullopt,
      base::BindOnce(&OnStorageProbeDone, generation));
}

std::string FailureStatus(const std::string& stage,
                          const std::string& error) {
  base::DictValue dict;
  dict.Set("ready", false);
  dict.Set("pid", static_cast<int>(base::GetCurrentProcId()));
  dict.Set("stage", stage);
  dict.Set("error", error);
  std::string json = StatusJson(std::move(dict));
  StoreStatus(json);
  return json;
}

std::string StartExtensionRuntime(const std::string& extension_dir_utf8,
                                  const std::string& g4_extension_dir_utf8) {
  RuntimeState* state = GetRuntimeState();
  // A redelivered start intent (or a second `am start-foreground-service`)
  // must not replace a live profile. Report it without clobbering the status
  // the running instance already published.
  if (state->context) {
    base::DictValue dict;
    dict.Set("ready", false);
    dict.Set("stage", "already-started");
    dict.Set("error", "extension runtime already started in this process");
    return StatusJson(std::move(dict));
  }
  // Any callback still queued by a previous start must not publish its status
  // into this run.
  const uint64_t generation = BeginGeneration();

  const base::FilePath extension_dir =
      base::FilePath::FromUTF8Unsafe(extension_dir_utf8);
  if (!base::DirectoryExists(extension_dir)) {
    return FailureStatus("validate-extension-dir",
                         "extension directory does not exist");
  }
  base::FilePath g4_extension_dir;
  if (!g4_extension_dir_utf8.empty()) {
    g4_extension_dir = base::FilePath::FromUTF8Unsafe(g4_extension_dir_utf8);
    if (!base::DirectoryExists(g4_extension_dir)) {
      return FailureStatus("validate-g4-extension-dir",
                           "G4 extension directory does not exist");
    }
  }

  base::FilePath app_data_dir;
  if (!base::PathService::Get(base::DIR_ANDROID_APP_DATA, &app_data_dir)) {
    return FailureStatus("path-service", "DIR_ANDROID_APP_DATA unavailable");
  }

  const base::FilePath profile_dir =
      app_data_dir.AppendASCII("extension_profile");
  const base::FilePath install_dir =
      profile_dir.AppendASCII(extensions::kInstallDirectoryName);
  const base::FilePath unpacked_install_dir =
      profile_dir.AppendASCII(extensions::kUnpackedInstallDirectoryName);
  const base::FilePath prefs_file = profile_dir.AppendASCII("Preferences");
  if (!base::CreateDirectory(install_dir) ||
      !base::CreateDirectory(unpacked_install_dir)) {
    return FailureStatus("create-profile-dir", "failed to create profile dirs");
  }

  // 1. Profile prefs.
  scoped_refptr<user_prefs::PrefRegistrySyncable> registry =
      base::MakeRefCounted<user_prefs::PrefRegistrySyncable>();
  extensions::ExtensionPrefs::RegisterProfilePrefs(registry.get());
  extensions::PermissionsManager::RegisterProfilePrefs(registry.get());

  PrefServiceFactory pref_service_factory;
  pref_service_factory.set_async(false);
  scoped_refptr<base::SequencedTaskRunner> file_task_runner =
      base::ThreadPool::CreateSequencedTaskRunner(
          {base::MayBlock(), base::TaskPriority::USER_VISIBLE,
           base::TaskShutdownBehavior::SKIP_ON_SHUTDOWN});
  pref_service_factory.SetUserPrefsFile(prefs_file, file_task_runner.get());
  state->prefs = pref_service_factory.Create(registry);
  if (!state->prefs) {
    return FailureStatus("pref-service", "failed to create PrefService");
  }

  // 2. BrowserContext + keyed service factories.
  state->context =
      std::make_unique<::chromorph::ChromorphBrowserContext>(profile_dir);
  user_prefs::UserPrefs::Set(state->context.get(), state->prefs.get());

  // ExtensionPrefsFactory, ExtensionRegistryFactory, ExtensionRegistrarFactory
  // and friends redirect every lookup through
  // ExtensionsBrowserClient::GetContextRedirectedToOriginal(). Without a main
  // context those factories return nullptr, so their keyed services are never
  // created and ExtensionRegistrar::Get() stays null. Register the single
  // regular context before any keyed service is instantiated.
  auto* extension_browser_client =
      static_cast<::chromorph::ChromorphExtensionsBrowserClient*>(
          extensions::ExtensionsBrowserClient::Get());
  extension_browser_client->SetMainContext(state->context.get());

  // Registers the core and API keyed services (storage, runtime, DNR, service
  // worker task queue, messaging, ...). Chrome does this once during profile
  // startup; the standalone runtime has no profile bootstrap layer, so it must
  // be done explicitly before CreateBrowserContextServices().
  extensions::EnsureBrowserContextKeyedServiceFactoriesBuilt();
  ::chromorph::ChromorphExtensionSystemFactory::GetInstance();

  // Mirrors Profile's lifecycle registration before services are created.
  BrowserContextDependencyManager::GetInstance()->MarkBrowserContextLive(
      state->context.get());
  BrowserContextDependencyManager::GetInstance()
      ->CreateBrowserContextServices(state->context.get());

  // The redirect-based factories silently return no service when the main
  // context is missing, so fail with a concrete stage instead of letting the
  // loader discover a null registrar later.
  if (!extensions::ExtensionPrefs::Get(state->context.get()) ||
      !extensions::ExtensionRegistry::Get(state->context.get()) ||
      !extensions::ExtensionRegistrar::Get(state->context.get())) {
    return FailureStatus("keyed-services",
                         "extension keyed services are unavailable");
  }

  auto* extension_system =
      ::chromorph::ChromorphExtensionSystemFactory::GetInstance()
          ->GetForBrowserContext(state->context.get());
  if (!extension_system) {
    return FailureStatus("extension-system", "ExtensionSystem is unavailable");
  }
  extension_system->InitForRegularProfile(/*extensions_enabled=*/true);

  // 3. Register and load the unpacked extensions. The G3 sample is always
  // loaded so the minimal smoke test keeps exercising the original path; the
  // G4 sample is opt-in and adds a real MV3 service worker.
  state->loader = std::make_unique<::chromorph::ChromorphExtensionLoader>(
      state->context.get(), install_dir, unpacked_install_dir);
  if (!state->loader->Init()) {
    return FailureStatus("registrar-init", state->loader->last_error());
  }

  scoped_refptr<const extensions::Extension> extension =
      state->loader->LoadUnpacked(extension_dir);
  if (!extension) {
    return FailureStatus("load-unpacked", state->loader->last_error());
  }
  state->extension = extension;

  if (!g4_extension_dir.empty()) {
    scoped_refptr<const extensions::Extension> g4_extension =
        state->loader->LoadUnpacked(g4_extension_dir);
    if (!g4_extension) {
      return FailureStatus("load-unpacked-g4", state->loader->last_error());
    }
    state->g4_extension = std::move(g4_extension);
  }

  // 4. Flush prefs and let the system become ready. MessagePumpAndroid is
  // driven by the Java Looper and does not support nested Run() calls, so the
  // reply callback publishes the ready status once the write lands instead of
  // blocking Service.onCreate on a RunLoop.
  extension_system->SignalReady();

  base::DictValue dict;
  dict.Set("ready", true);
  dict.Set("pid", static_cast<int>(base::GetCurrentProcId()));
  dict.Set("profile_path", profile_dir.value());
  dict.Set("prefs_path", prefs_file.value());
  dict.Set("install_dir", install_dir.value());
  dict.Set("unpacked_install_dir", unpacked_install_dir.value());
  dict.Set("extension_path", extension->path().value());
  dict.Set("extension_id", extension->id());
  dict.Set("extension_name", extension->name());
  dict.Set("extension_version", extension->VersionString());
  dict.Set("manifest_version", extension->manifest_version());
  dict.Set("location", static_cast<int>(extension->location()));
  dict.Set("enabled", true);
  if (state->g4_extension) {
    dict.Set("g4_extension_id", state->g4_extension->id());
    dict.Set("g4_extension_name", state->g4_extension->name());
  }

  base::DictValue starting;
  starting.Set("ready", false);
  starting.Set("starting", true);
  starting.Set("pid", static_cast<int>(base::GetCurrentProcId()));
  state->status_base = starting.Clone();
  state->probe_timer = std::make_unique<base::RepeatingTimer>();
  state->probe_timer->Start(FROM_HERE, base::Seconds(1),
                            base::BindRepeating(&ProbeG4Status, generation));
  ProbeG4Status(generation);

  state->prefs->CommitPendingWrite(
      base::BindOnce(&SetBaseStatusAndPublish, generation, std::move(dict)));

  const std::string starting_json = StatusJson(std::move(starting));
  StoreStatusForGeneration(generation, starting_json);
  return starting_json;
}

}  // namespace

std::string JNI_ExtensionRuntimeService_NativeStart(
    JNIEnv* env,
    const std::string& extension_dir,
    const std::string& g4_extension_dir) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  return StartExtensionRuntime(extension_dir, g4_extension_dir);
}

std::string JNI_ExtensionRuntimeService_NativeStatus(JNIEnv* env) {
  RuntimeState* state = GetRuntimeState();
  base::AutoLock lock(state->lock);
  return state->status_json;
}

void JNI_ExtensionRuntimeService_NativeStop(JNIEnv* env) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  RuntimeState* state = GetRuntimeState();
  // A pending prefs-write reply or probe callback from this run must not
  // republish "ready" after the profile has been torn down.
  if (state->probe_timer) {
    state->probe_timer->Stop();
    state->probe_timer.reset();
  }
  InvalidateGeneration();
  state->storage_probe_in_flight = false;
  state->extension = nullptr;
  state->g4_extension = nullptr;
  state->status_base.clear();
  state->g4_status.clear();
  state->loader.reset();
  state->context.reset();
  state->prefs.reset();

  // The process-level ExtensionsBrowserClient outlives the profile. Drop the
  // raw_ptr before the context memory can be reused, otherwise a later start
  // in the same process would observe a dangling main context.
  if (extensions::ExtensionsBrowserClient* client =
          extensions::ExtensionsBrowserClient::Get()) {
    static_cast<::chromorph::ChromorphExtensionsBrowserClient*>(client)
        ->ClearMainContext();
  }
  StoreStatus(R"({"ready":false,"stopped":true})");
}

}  // namespace org::chromorph::extension_runtime

DEFINE_JNI(ExtensionRuntimeService)
