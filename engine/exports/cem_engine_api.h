// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

/*
 * CEM 2.0 engine C ABI.
 *
 * This header is the ONLY contract between libcem_engine.so and the CEM
 * loader. It is deliberately C, deliberately small, and deliberately opaque:
 * no C++ type crosses the boundary, because the loader and the engine may be
 * compiled by different toolchains against different Chromium revisions.
 *
 * Ownership rules
 *   - Strings returned by `const char*` APIs are engine-owned and remain valid
 *     until the next call on the same thread, or until shutdown.
 *   - Handles (`cem_handle`) are opaque integers; 0 means invalid.
 *   - All functions are thread-safe unless documented otherwise.
 *
 * Copyright 2026 Chromorph contributors.
 *
 * Chromorph is free software: you can redistribute it and/or modify it under
 * the terms of the GNU General Public License as published by the Free
 * Software Foundation, either version 3 of the License, or (at your option)
 * any later version. See the LICENSE file at the repository root.
 */

#ifndef CEM_ENGINE_API_H_
#define CEM_ENGINE_API_H_

#include <stddef.h>
#include <stdint.h>

/*
 * Export visibility.
 *
 * The engine is compiled with Chromium's default `-fvisibility=hidden`, which
 * applies to extern "C" functions too. The version script only *filters* the
 * dynamic symbol table; it cannot promote a hidden symbol into it. Without an
 * explicit default-visibility attribute on the declaration, every entry point
 * listed in cem_engine.map would be absent from .dynsym and dlsym() would fail
 * for all of them (measured: the first successful link produced a .dynsym of
 * 427 entries, all UND, zero cem_* symbols).
 *
 * The declaration is what carries the attribute: a definition that follows a
 * declaration with default visibility inherits it. Every export is therefore
 * declared below with CEM_EXPORT.
 */
#if defined(__GNUC__) || defined(__clang__)
#define CEM_EXPORT __attribute__((visibility("default")))
#elif defined(_WIN32)
#define CEM_EXPORT __declspec(dllexport)
#else
#define CEM_EXPORT
#endif

#ifdef __cplusplus
extern "C" {
#endif

#define CEM_ENGINE_ABI_VERSION 1u

/* Codes returned by every entry point. */
typedef enum cem_status {
  CEM_OK = 0,
  CEM_ERR_INVALID_ARGUMENT = 1,
  CEM_ERR_NOT_INITIALIZED = 2,
  CEM_ERR_ALREADY_INITIALIZED = 3,
  CEM_ERR_HOST_MISMATCH = 4,
  CEM_ERR_UNSUPPORTED = 5,
  CEM_ERR_NOT_FOUND = 6,
  CEM_ERR_IO = 7,
  CEM_ERR_INTERNAL = 8,
  /* The call requires a specific thread and was made on another one. No state
   * was read or changed. */
  CEM_ERR_WRONG_THREAD = 9,
} cem_status;

/* Opaque handles. Zero is the invalid value for all of them. */
typedef uint64_t cem_handle;

typedef struct cem_engine_config {
  /* Must equal CEM_ENGINE_ABI_VERSION; loader refuses a mismatch. */
  uint32_t abi_version;
  /* Host package name, e.g. "com.android.chrome". Diagnostics only. */
  const char* host_package;
  /* Host version string, e.g. "159.0.8154.58". Used for cache keys. */
  const char* host_version;
  /* Directory the engine may write to (extension state, caches). */
  const char* data_dir;
  /* Directory holding engine .pak resources. NULL means appended to the lib. */
  const char* resource_dir;
  /* Reserved for future use; must be zero. */
  uint64_t reserved[4];
} cem_engine_config;

typedef struct cem_host_bindings {
  /* Allocator the engine MUST use for memory handed back to the host. */
  void* (*alloc)(size_t size);
  void (*free)(void* ptr);
  /* Provides host task-runner posting; see HostSymbols.json. */
  int (*post_task)(int task_runner_id, void (*fn)(void*), void* user_data);
  /* Host feature state, so the engine sees the same field trials. */
  int (*feature_enabled)(const char* feature_name);
  /* Reserved for future use; must be zero. */
  uint64_t reserved[8];
} cem_host_bindings;

/* ------------------------------------------------------------------------- */
/* Lifecycle                                                                  */
/* ------------------------------------------------------------------------- */

/* Returns the ABI version the library was built with. Safe before init. */
CEM_EXPORT uint32_t cem_engine_abi_version(void);

/* Returns a stable build id (hex string) identifying this engine binary. */
CEM_EXPORT const char* cem_engine_build_id(void);

/* Binds host-provided facilities. Must be called before cem_engine_init.
 * Passing NULL bindings makes the engine use its own allocator, which is only
 * correct when the engine owns every object it hands out. */
CEM_EXPORT cem_status cem_host_bind_at_runtime(const cem_host_bindings* bindings);

/* Probes the host for a capability. Returns CEM_OK when present.
 * Capability names are listed in engine/exports/HostSymbols.json. */
CEM_EXPORT cem_status cem_host_probe(const char* capability);

/* Last error message for the calling thread. Never returns NULL. */
CEM_EXPORT const char* cem_host_last_error(void);

/* Initialises engine singletons. Must be called on the host's UI thread. */
CEM_EXPORT cem_status cem_engine_init(const cem_engine_config* config);

/* Shuts the engine down and releases every handle. Idempotent. */
CEM_EXPORT cem_status cem_engine_shutdown(void);

/*
 * Initialisation ladder.
 *
 * One boolean cannot describe an engine that has loaded but not initialised,
 * or whose Chromium runtime is up but whose extension system is not. Callers
 * that treated "cem_engine_init returned 0" as "extensions are running" made
 * exactly that mistake. Each rung below is a state this binary can *observe*;
 * none is inferred from the success of a previous call alone:
 *
 *   CEM_STATE_LIBRARY_LOADED
 *       A dlopen()-visible symbol is reachable. True from the first call.
 *   CEM_STATE_ABI_VERIFIED
 *       The caller supplied an ABI that matches this binary, and host bindings
 *       passed the probe. cem_engine_init() rejects a mismatch before this
 *       rung is reached.
 *   CEM_STATE_CEM_INITIALIZED
 *       The CEM wrapper's own singletons exist. This is all cem_engine_init()
 *       guarantees; it says nothing about Chromium.
 *   CEM_STATE_CHROMIUM_RUNTIME_INITIALIZED
 *       The browser UI thread is live and the profile was bound from it. The
 *       engine never advances this rung from a background thread.
 *   CEM_STATE_EXTENSION_SYSTEM_READY
 *       The bound profile really has extension services: both
 *       ExtensionSystem::Get(profile) and ExtensionRegistry::Get(profile)
 *       resolve. ExtensionsBrowserClient::Get() being non-null is not enough;
 *       that only says the code exists in the build, not that this profile
 *       has a live extension system.
 *   CEM_STATE_EXTENSION_REGISTERED
 *       At least one extension id is present in a bound profile's registry.
 *   CEM_STATE_EXTENSION_RUNNING
 *       Not yet observable through this ABI: proving a service worker or
 *       content script executed needs a host-side signal (a rendered page, a
 *       runtime message). The engine reports this rung only when the host
 *       bridge reports it; it is never advanced by install success.
 *
 * The ladder only moves forward while initialised. A profile bind advances to
 * EXTENSION_SYSTEM_READY; shutdown resets it to LIBRARY_LOADED so the next
 * run starts honest again.
 */
typedef enum cem_engine_state {
  CEM_STATE_LIBRARY_LOADED = 0,
  CEM_STATE_ABI_VERIFIED = 1,
  CEM_STATE_CEM_INITIALIZED = 2,
  CEM_STATE_CHROMIUM_RUNTIME_INITIALIZED = 3,
  CEM_STATE_EXTENSION_SYSTEM_READY = 4,
  CEM_STATE_EXTENSION_REGISTERED = 5,
  CEM_STATE_EXTENSION_RUNNING = 6,
} cem_engine_state;

/* Returns the highest rung this engine can currently prove. Safe before init.
 * `out_state` is never advanced by a merely successful previous call. */
CEM_EXPORT cem_status cem_engine_get_state(cem_engine_state* out_state);

/* Returns a static, human-readable name for a state. Never NULL. */
CEM_EXPORT const char* cem_engine_state_name(cem_engine_state state);

/* ------------------------------------------------------------------------- */
/* Profile / BrowserContext binding                                           */
/* ------------------------------------------------------------------------- */

/* Binds one profile and returns an engine-owned logical handle.
 *
 * Threading: must be called on the process's browser UI thread. A call from
 * any other thread returns CEM_ERR_WRONG_THREAD and changes no state, because
 * the extension services this function observes are UI-thread objects.
 *
 * Readiness: this call advances CEM_STATE_CHROMIUM_RUNTIME_INITIALIZED only
 * after it is on the UI thread, and CEM_STATE_EXTENSION_SYSTEM_READY only
 * after the profile itself yields a live ExtensionSystem and
 * ExtensionRegistry. A non-null ExtensionsBrowserClient alone is not evidence
 * and no longer advances the ladder.
 *
 * `browser_context` is still a host-owned content::BrowserContext* passed as
 * void*: its layout never crosses the boundary. The pointer cannot be
 * validated here (Profile::FromBrowserContext is a static_cast outside DCHECK
 * builds), so supplying a real Profile* from this same process remains the
 * caller's contract. Moving profile ownership fully into the engine — the
 * independent engine host creating its own Profile instead of receiving one —
 * is tracked in docs/architecture/engine-host-graft.md and is not claimed by
 * this ABI yet. */
CEM_EXPORT cem_status cem_profile_create(void* browser_context, int is_off_the_record,
                              cem_handle* out_profile);
CEM_EXPORT cem_status cem_profile_destroy(cem_handle profile);
CEM_EXPORT cem_status cem_profile_get_pref_service(cem_handle profile, cem_handle* out_prefs);

/* ------------------------------------------------------------------------- */
/* Extension registry                                                         */
/* ------------------------------------------------------------------------- */

CEM_EXPORT cem_status cem_extension_registry_get(cem_handle profile, const char* extension_id,
                                      cem_handle* out_extension);
/* Returns the number of extensions written, or a negative cem_status.
 * If `out_ids` is NULL, returns the count needed. */
CEM_EXPORT int cem_extension_registry_get_ids(cem_handle profile, const char** out_ids,
                                   int capacity);
CEM_EXPORT cem_status cem_extension_registry_install_unpacked(cem_handle profile,
                                                   const char* path,
                                                   const char** out_error);
CEM_EXPORT cem_status cem_extension_registry_uninstall(cem_handle profile,
                                            const char* extension_id);
CEM_EXPORT cem_status cem_extension_registry_set_enabled(cem_handle profile,
                                              const char* extension_id,
                                              int enabled);

/* ------------------------------------------------------------------------- */
/* Extension action (toolbar)                                                 */
/* ------------------------------------------------------------------------- */

typedef struct cem_action_state {
  uint32_t struct_size; /* caller sets to sizeof(cem_action_state) */
  int visible;
  int enabled;
  int has_popup;
  const char* title;
  const char* icon_path; /* engine-owned; may be NULL */
} cem_action_state;

CEM_EXPORT cem_status cem_extension_action_get(cem_handle profile, const char* extension_id,
                                    cem_action_state* out_state);
CEM_EXPORT cem_status cem_extension_action_click(cem_handle profile, const char* extension_id);
CEM_EXPORT cem_status cem_extension_action_popup_show(cem_handle profile,
                                           const char* extension_id,
                                           void* host_window_anchor);
CEM_EXPORT cem_status cem_extension_action_popup_close(cem_handle profile,
                                            const char* extension_id);

/* ------------------------------------------------------------------------- */
/* WebUI / resources                                                          */
/* ------------------------------------------------------------------------- */

CEM_EXPORT cem_status cem_webui_register_bindings(void);
/* Writes the chrome://extensions equivalent URL into `buf`. */
CEM_EXPORT cem_status cem_webui_get_extension_page_url(char* buf, size_t buf_len);

CEM_EXPORT cem_status cem_mojom_register_interfaces(void);
CEM_EXPORT cem_status cem_messages_init(void);

CEM_EXPORT cem_status cem_resource_load_pak(const char* pak_path);
/* Returns bytes written, or a negative cem_status. */
CEM_EXPORT int cem_resource_get_by_id(uint32_t resource_id, void* buf, size_t buf_len);

#ifdef __cplusplus
} /* extern "C" */
#endif

#endif /* CEM_ENGINE_API_H_ */
