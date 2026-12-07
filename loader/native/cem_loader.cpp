// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

#include "loader/native/cem_loader.h"

#include "loader/native/host_symbols.h"

#include <dlfcn.h>

#include <cstring>
#include <mutex>
#include <string>
#include <vector>

// Engine C ABI. The loader includes only the header; it must never link
// against the engine.
#include "engine/exports/cem_engine_api.h"

namespace cem_loader {
namespace {

std::mutex g_mutex;
LoadReport g_report;
void* g_engine = nullptr;
bool g_initialized = false;

// Engine entry points resolved once at Initialize().
struct EngineApi {
  uint32_t (*abi_version)() = nullptr;
  const char* (*build_id)() = nullptr;
  cem_status (*bind_host)(const cem_host_bindings*) = nullptr;
  cem_status (*probe)(const char*) = nullptr;
  cem_status (*init)(const cem_engine_config*) = nullptr;
  cem_status (*shutdown)() = nullptr;
  cem_status (*profile_create)(void*, int, cem_handle*) = nullptr;
  cem_status (*profile_destroy)(cem_handle) = nullptr;
  cem_status (*registry_get)(cem_handle, const char*, cem_handle*) = nullptr;
  int (*registry_get_ids)(cem_handle, const char**, int) = nullptr;
  cem_status (*install_unpacked)(cem_handle, const char*, const char**) = nullptr;
  cem_status (*set_enabled)(cem_handle, const char*, int) = nullptr;
  cem_status (*uninstall)(cem_handle, const char*) = nullptr;
};
EngineApi g_api;

// Host bindings handed to the engine. They forward to real host facilities
// when available and otherwise report failure rather than pretending.
cem_host_bindings g_host_bindings{};

void* (*g_host_alloc)(size_t) = nullptr;
void (*g_host_free)(void*) = nullptr;

void* HostAlloc(size_t size) {
  if (g_host_alloc) {
    return g_host_alloc(size);
  }
  return nullptr;
}

void HostFree(void* ptr) {
  if (g_host_free && ptr) {
    g_host_free(ptr);
  }
}

std::string Sanitize(const char* value) {
  return value ? std::string(value) : std::string();
}

template <typename T>
bool Bind(void* handle, const char* name, T* out) {
  void* symbol = dlsym(handle, name);
  if (!symbol) {
    return false;
  }
  *out = reinterpret_cast<T>(symbol);
  return true;
}

bool BindEngineApi(void* handle, LoadReport* report) {
  // Bind into a fresh struct, then publish it only on success. Binding in
  // place would leave g_api holding pointers into a library the caller is
  // about to dlclose on failure, and Shutdown() checks only g_api.shutdown,
  // never g_engine -- that is a use-after-unload.
  EngineApi api;
  bool ok = true;
  ok &= Bind(handle, "cem_engine_abi_version", &api.abi_version);
  ok &= Bind(handle, "cem_engine_build_id", &api.build_id);
  ok &= Bind(handle, "cem_host_bind_at_runtime", &api.bind_host);
  ok &= Bind(handle, "cem_host_probe", &api.probe);
  ok &= Bind(handle, "cem_engine_init", &api.init);
  ok &= Bind(handle, "cem_engine_shutdown", &api.shutdown);
  ok &= Bind(handle, "cem_profile_create", &api.profile_create);
  ok &= Bind(handle, "cem_profile_destroy", &api.profile_destroy);
  ok &= Bind(handle, "cem_extension_registry_get", &api.registry_get);
  ok &= Bind(handle, "cem_extension_registry_get_ids", &api.registry_get_ids);
  ok &= Bind(handle, "cem_extension_registry_install_unpacked",
              &api.install_unpacked);
  ok &= Bind(handle, "cem_extension_registry_set_enabled", &api.set_enabled);
  ok &= Bind(handle, "cem_extension_registry_uninstall", &api.uninstall);
  if (!ok) {
    report->status = LoaderStatus::kSymbolMissing;
    report->message = "engine is missing one or more exported entry points";
    return false;
  }
  g_api = api;
  return true;
}

// Maps a host logical symbol to a capability record.
//
// `required` mirrors HostSymbols.json's category flag. The allocator is the
// only hard requirement: every engine object crossing into the host must come
// from the host's allocator. Everything else (base facilities, content,
// extensions) is optional and reported as a gap when absent.
//
// This table lists capability names; the probe list itself is generated from
// HostSymbols.json (see host_symbols.inc), so a symbol missing from the JSON
// cannot reach this table either -- RecordCapabilities finds nothing and the
// capability is reported absent rather than silently "ok".
void RecordCapabilities(SymbolTable* table, LoadReport* report) {
  const struct {
    const char* capability;
    const char* symbol;
    bool required;
  } kMap[] = {
      {"host_allocator", "allocator_new", true},
      {"host_allocator_array", "allocator_new_array", true},
      {"host_delete", "allocator_delete", true},
      {"host_delete_array", "allocator_delete_array", true},
      {"host_commandline", "base_commandline", false},
      {"host_pathservice", "base_pathservice_get", false},
      {"host_featurelist", "base_featurelist_is_enabled", false},
      {"host_task_runner", "base_sequenced_task_runner", false},
      {"host_web_contents", "content_web_contents_from_java", false},
      {"host_extension_registry", "extensions_registry_get", false},
      {"host_extension_system", "extensions_system_get", false},
      {"host_extension_actions", "extensions_action_manager_get", false},
  };
  for (const auto& entry : kMap) {
    auto* probe = table->Find(entry.symbol);
    CapabilityRecord record;
    record.name = entry.capability;
    record.present = probe && probe->address != nullptr;
    record.required = entry.required;
    if (record.present) {
      record.detail = probe->source + ":" + probe->resolved_name;
    } else {
      record.detail = entry.required ? "MISSING (required)" : "absent";
    }
    report->capabilities.push_back(std::move(record));
  }
}

}  // namespace

LoadReport ProbeHost(const std::string& package_name,
                     const std::string& version_name,
                     int64_t version_code) {
  std::lock_guard<std::mutex> lock(g_mutex);
  LoadReport report;
  report.host.package_name = package_name;
  report.host.version_name = version_name;
  report.host.version_code = version_code;
  report.host.engine_expected_tag = CEM_EXPECTED_CHROMIUM_TAG;

  OpenHostLibraries();
  auto table = BuildSymbolTable(CEM_EXPECTED_CHROMIUM_TAG);
  ResolveAll(&table);
  RecordCapabilities(&table, &report);

  report.engine_abi = CEM_ENGINE_ABI_VERSION;

  // Reset first: a previous probe's success must not survive into a probe of a
  // different host state.
  g_host_alloc = nullptr;
  g_host_free = nullptr;
  void* alloc = nullptr;
  void* free_fn = nullptr;
  if (table.Resolve("allocator_new", &alloc)) {
    g_host_alloc = reinterpret_cast<void* (*)(size_t)>(alloc);
  }
  if (table.Resolve("allocator_delete", &free_fn)) {
    g_host_free = reinterpret_cast<void (*)(void*)>(free_fn);
  }

  // Required host facilities decide whether a probe is a success. Reporting
  // kOk while the allocator is missing would tell the caller the host is
  // usable when the engine would crash on its first allocation.
  size_t required_missing = 0;
  size_t required_total = 0;
  for (const auto& cap : report.capabilities) {
    if (!cap.required) {
      continue;
    }
    ++required_total;
    if (!cap.present) {
      ++required_missing;
    }
  }

  if (required_missing == 0) {
    report.status = LoaderStatus::kOk;
    report.message = "host probed: " +
                     std::to_string(table.ResolvedCount()) + "/" +
                     std::to_string(table.probes.size()) + " symbols resolved";
  } else {
    report.status = LoaderStatus::kHostUnsupported;
    report.message = "host is missing " + std::to_string(required_missing) +
                     "/" + std::to_string(required_total) +
                     " required symbols (" +
                     std::to_string(table.ResolvedCount()) + "/" +
                     std::to_string(table.probes.size()) + " total resolved)";
  }
  g_report = report;
  return report;
}

bool Initialize(const HostFingerprint& host,
                const std::string& engine_path,
                const std::string& data_dir,
                const std::string& resource_dir,
                LoadReport* report) {
  std::lock_guard<std::mutex> lock(g_mutex);
  if (g_initialized) {
    report->status = LoaderStatus::kOk;
    report->message = "already initialized";
    return true;
  }

  // Refuse to load an engine built for a different Chromium milestone. This is
  // the primary safety gate: a mismatched engine must never be dlopen'd.
  //
  // There are two independent comparisons:
  //   1. engine_expected_tag is the pin the loader was compiled against; a
  //      disagreement means this loader binary does not belong to this build.
  //   2. host.chromium_tag is what the *host* actually reported. When the Java
  //      layer can determine it, a mismatch means the engine artifacts were
  //      built for a different Chrome than the one running.
  // The second comparison only applies when the host tag is known; an empty
  // tag is "unknown", not "matches".
  if (host.engine_expected_tag != CEM_EXPECTED_CHROMIUM_TAG) {
    report->status = LoaderStatus::kHostUnsupported;
    report->message = "host expects " + host.engine_expected_tag +
                      ", CEM loader was built for " CEM_EXPECTED_CHROMIUM_TAG;
    return false;
  }
  if (!host.chromium_tag.empty() && host.chromium_tag != CEM_EXPECTED_CHROMIUM_TAG) {
    report->status = LoaderStatus::kHostUnsupported;
    report->message = "running host is Chromium " + host.chromium_tag +
                      ", CEM engine was built for " CEM_EXPECTED_CHROMIUM_TAG;
    return false;
  }

  void* handle = dlopen(engine_path.c_str(), RTLD_NOW | RTLD_LOCAL);
  if (!handle) {
    report->status = LoaderStatus::kEngineMissing;
    const char* err = dlerror();
    report->message = "dlopen failed for " + engine_path + ": " +
                      (err ? err : "unknown");
    return false;
  }
  g_engine = handle;

  if (!BindEngineApi(handle, report)) {
    dlclose(handle);
    g_engine = nullptr;
    return false;
  }

  uint32_t abi = g_api.abi_version();
  report->engine_abi = abi;
  if (abi != CEM_ENGINE_ABI_VERSION) {
    report->status = LoaderStatus::kEngineAbiMismatch;
    report->message = "engine ABI " + std::to_string(abi) +
                      " != loader ABI " + std::to_string(CEM_ENGINE_ABI_VERSION);
    dlclose(handle);
    g_engine = nullptr;
    return false;
  }
  report->engine_build_id = Sanitize(g_api.build_id());

  // Only advertise a host facility when it was actually resolved. Passing
  // HostAlloc unconditionally makes every capability look present even when
  // the host exported nothing: HostAlloc would silently return nullptr and the
  // engine's probe would still answer OK.
  g_host_bindings = cem_host_bindings{};
  if (g_host_alloc) {
    g_host_bindings.alloc = &HostAlloc;
  }
  if (g_host_free) {
    g_host_bindings.free = &HostFree;
  }
  // post_task and feature_enabled are deliberately left null: the host's
  // base::SequencedTaskRunner/FeatureList entry points need C++ types that
  // cannot cross this boundary, and a stub that always returns 0 would make
  // cem_host_probe report the capability as present. The engine treats a null
  // binding as CEM_ERR_UNSUPPORTED and degrades accordingly.
  g_api.bind_host(&g_host_bindings);

  cem_engine_config config{};
  config.abi_version = CEM_ENGINE_ABI_VERSION;
  // Copy into storage that outlives the call: the engine's config struct holds
  // raw pointers.
  static std::string s_package;
  static std::string s_version;
  static std::string s_data_dir;
  static std::string s_resource_dir;
  s_package = host.package_name;
  s_version = host.version_name;
  s_data_dir = data_dir;
  s_resource_dir = resource_dir;
  config.host_package = s_package.c_str();
  config.host_version = s_version.c_str();
  config.data_dir = s_data_dir.c_str();
  config.resource_dir = resource_dir.empty() ? nullptr : s_resource_dir.c_str();

  cem_status status = g_api.init(&config);
  if (status != CEM_OK) {
    report->status = LoaderStatus::kEngineInitFailed;
    report->message = "cem_engine_init failed with status " +
                      std::to_string(static_cast<int>(status));
    g_api.shutdown();
    dlclose(handle);
    g_engine = nullptr;
    return false;
  }

  g_initialized = true;
  report->status = LoaderStatus::kOk;
  report->message = "engine " + report->engine_build_id + " initialized";
  g_report = *report;
  return true;
}

bool IsInitialized() {
  std::lock_guard<std::mutex> lock(g_mutex);
  return g_initialized;
}

void Shutdown() {
  std::lock_guard<std::mutex> lock(g_mutex);
  // g_api.shutdown only exists while the engine library is loaded. After a
  // failed Initialize the library is already dlclosed and g_api is empty, but
  // guard on g_engine as well so no future edit can reintroduce the unload-
  // then-call sequence.
  if (g_engine && g_api.shutdown) {
    g_api.shutdown();
  }
  if (g_engine) {
    dlclose(g_engine);
    g_engine = nullptr;
  }
  g_api = EngineApi{};
  g_initialized = false;
}

LoadReport LastReport() {
  // Return by value: LastReport is called from JNI on arbitrary threads while
  // ProbeHost/Initialize may be replacing g_report. A const reference would
  // escape the lock and dangle as soon as the strings were reassigned.
  std::lock_guard<std::mutex> lock(g_mutex);
  return g_report;
}

std::string InstallUnpackedExtension(void* browser_context,
                                     const std::string& extension_path) {
  if (browser_context == nullptr) {
    return "browser context pointer is null";
  }
  if (extension_path.empty()) {
    return "extension path is empty";
  }
  // Hold the loader mutex for the whole call: it is what guards g_api's
  // lifetime against Shutdown() dlclosing the engine underneath us. The engine
  // call can be slow (it parses a manifest and runs install checks), but a
  // concurrent Shutdown during an install is not a case worth optimising for.
  std::lock_guard<std::mutex> lock(g_mutex);
  if (!g_initialized || !g_api.install_unpacked || !g_api.profile_create) {
    return "engine is not initialized";
  }
  cem_handle profile = 0;
  cem_status status = g_api.profile_create(browser_context, /*is_off_the_record=*/0,
                                           &profile);
  if (status != CEM_OK || profile == 0) {
    return "engine refused the browser context (status " +
           std::to_string(static_cast<int>(status)) + ")";
  }
  const char* error = nullptr;
  status = g_api.install_unpacked(profile, extension_path.c_str(), &error);
  std::string message;
  if (status != CEM_OK) {
    message = error && *error ? error
                              : "engine install_unpacked failed with status " +
                                    std::to_string(static_cast<int>(status));
  }
  // The profile binding is per-call: the engine tracks it by handle only for
  // the duration of the operation. Destroy it whether or not the install
  // succeeded so repeated calls do not accumulate bindings.
  g_api.profile_destroy(profile);
  return message;
}

std::string ListExtensions(void* browser_context) {
  if (browser_context == nullptr) {
    return "error:browser context pointer is null";
  }
  std::lock_guard<std::mutex> lock(g_mutex);
  if (!g_initialized || !g_api.profile_create || !g_api.registry_get_ids) {
    return "error:engine is not initialized";
  }
  cem_handle profile = 0;
  cem_status status = g_api.profile_create(browser_context, /*is_off_the_record=*/0,
                                           &profile);
  if (status != CEM_OK || profile == 0) {
    return "error:engine refused the browser context (status " +
           std::to_string(static_cast<int>(status)) + ")";
  }
  // Two-call protocol: the engine reports the count when out_ids is null, then
  // writes up to `capacity` pointers. Those pointers are engine-owned and lie
  // inside its own coalesced key strings; copy each into std::string before the
  // next engine call so the result does not depend on their lifetime.
  int count = g_api.registry_get_ids(profile, nullptr, 0);
  std::string out;
  if (count < 0) {
    // The two-call protocol returns a negative cem_status on failure. Empty
    // string means "no extensions", so a failure must be distinguishable.
    g_api.profile_destroy(profile);
    return "error:extension registry get_ids failed with status " +
           std::to_string(count);
  }
  if (count > 0) {
    std::vector<const char*> ids(static_cast<size_t>(count), nullptr);
    int written = g_api.registry_get_ids(profile, ids.data(), count);
    if (written < 0) {
      g_api.profile_destroy(profile);
      return "error:extension registry get_ids failed with status " +
             std::to_string(written);
    }
    for (int i = 0; i < written; ++i) {
      if (!ids[static_cast<size_t>(i)]) {
        continue;
      }
      if (!out.empty()) {
        out += ",";
      }
      out += ids[static_cast<size_t>(i)];
    }
  }
  g_api.profile_destroy(profile);
  return out;
}

}  // namespace cem_loader
