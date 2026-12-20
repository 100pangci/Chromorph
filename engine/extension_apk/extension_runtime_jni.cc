// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#include <jni.h>

#include <algorithm>
#include <array>
#include <cstdint>
#include <memory>
#include <optional>
#include <string>
#include <unordered_map>
#include <utility>
#include <variant>
#include <vector>

#include "base/android/jni_android.h"
#include "engine/extension_apk/chromorph_tabs_query.h"
#include "engine/extension_apk/chromorph_content_world.h"
#include "base/base64.h"
#include "base/base_paths.h"
#include "base/base_paths_android.h"
#include "base/check.h"
#include "base/containers/span.h"
#include "base/files/file.h"
#include "base/files/file_path.h"
#include "base/files/file_util.h"
#include "base/functional/bind.h"
#include "base/json/json_reader.h"
#include "base/json/json_writer.h"
#include "base/location.h"
#include "base/memory/scoped_refptr.h"
#include "base/no_destructor.h"
#include "base/task/single_thread_task_runner.h"
#include "base/unguessable_token.h"
#include "engine/extension_apk/chromorph_uninstall_confirmation.h"
#include "extensions/browser/extension_install_prompt_client.h"
#include "extensions/common/manifest_handlers/permissions_parser.h"
#include "extensions/common/permissions/permission_message_provider.h"
#include "extensions/common/permissions/permission_set.h"
#include "base/path_service.h"
#include "base/process/process_handle.h"
#include "base/strings/string_split.h"
#include "base/strings/string_util.h"
#include "base/strings/utf_string_conversions.h"
#include "base/synchronization/lock.h"
#include "base/task/sequenced_task_runner.h"
#include "base/task/task_traits.h"
#include "base/task/thread_pool.h"
#include "base/thread_annotations.h"
#include "base/threading/thread_checker.h"
#include "base/time/time.h"
#include "base/timer/timer.h"
#include "base/unguessable_token.h"
#include "base/values.h"
#include "components/crx_file/id_util.h"
#include "components/keyed_service/content/browser_context_dependency_manager.h"
#include "components/language/core/browser/language_prefs.h"
#include "components/pref_registry/pref_registry_syncable.h"
#include "components/prefs/pref_service.h"
#include "components/prefs/pref_service_factory.h"
#include "components/user_prefs/user_prefs.h"
#include "content/public/browser/browser_context.h"
#include "content/public/browser/browser_thread.h"
#include "content/public/browser/web_contents.h"
#include "engine/extension_apk/chromorph_browser_context.h"
#include "engine/extension_apk/chromorph_extension_loader.h"
#include "engine/extension_apk/chromorph_extension_system.h"
#include "engine/extension_apk/chromorph_extensions_browser_client.h"
#include "engine/extension_apk/chromorph_extensions_menu.h"
#include "engine/extension_apk/chromorph_extensions_ui.h"
#include "engine/extension_apk/chromorph_popup.h"
#include "extensions/browser/api/declarative_net_request/composite_matcher.h"
#include "extensions/browser/api/declarative_net_request/constants.h"
#include "extensions/browser/api/declarative_net_request/request_action.h"
#include "extensions/browser/api/declarative_net_request/request_params.h"
#include "extensions/browser/api/declarative_net_request/rule_counts.h"
#include "extensions/browser/api/declarative_net_request/rules_monitor_service.h"
#include "extensions/browser/api/declarative_net_request/ruleset_manager.h"
#include "extensions/browser/api/declarative_net_request/ruleset_matcher.h"
#include "extensions/browser/api/declarative_net_request/utils.h"
#include "extensions/browser/api/messaging/channel_endpoint.h"
#include "extensions/browser/api/messaging/message_port.h"
#include "extensions/browser/api/messaging/message_service.h"
#include "extensions/browser/api/web_request/permission_helper.h"
#include "extensions/browser/api/web_request/web_request_permissions.h"
#include "extensions/browser/api/storage/storage_area_namespace.h"
#include "extensions/browser/api/storage/storage_frontend.h"
#include "extensions/browser/browser_context_keyed_service_factories.h"
#include "extensions/browser/crx_installer.h"
#include "extensions/browser/delayed_install_manager_factory.h"
#include "extensions/browser/disable_reason.h"
#include "extensions/browser/event_router.h"
#include "extensions/browser/extension_action.h"
#include "extensions/browser/extension_action_icon_factory.h"
#include "extensions/browser/extension_action_manager.h"
#include "extensions/browser/extension_event_histogram_value.h"
#include "extensions/browser/extension_prefs.h"
#include "extensions/browser/extension_prefs_factory.h"
#include "extensions/browser/extension_registrar.h"
#include "extensions/browser/extension_registrar_factory.h"
#include "extensions/browser/extension_registry.h"
#include "extensions/browser/extension_registry_factory.h"
#include "extensions/browser/extensions_browser_client.h"
#include "extensions/browser/install/crx_install_error.h"
#include "extensions/browser/management_policy.h"
#include "extensions/browser/permissions_manager.h"
#include "extensions/browser/process_manager.h"
#include "extensions/browser/renderer_startup_helper.h"
#include "extensions/browser/service_worker/worker_id.h"
#include "extensions/browser/uninstall_reason.h"
#include "extensions/browser/unpacked_installer.h"
#include "extensions/browser/view_type_utils.h"
#include "extensions/common/api/declarative_net_request.h"
#include "extensions/common/api/declarative_net_request/dnr_manifest_data.h"
#include "extensions/common/api/extension_action/action_info.h"
#include "extensions/common/api/messaging/message.h"
#include "extensions/common/api/messaging/messaging_endpoint.h"
#include "extensions/common/api/messaging/port_id.h"
#include "extensions/common/constants.h"
#include "extensions/common/event_args.h"
#include "extensions/common/extension.h"
#include "extensions/common/manifest.h"
#include "extensions/common/mojom/view_type.mojom.h"
#include "extensions/common/permissions/permissions_data.h"
#include "extensions/common/url_pattern.h"
#include "ui/android/window_android.h"
#include "ui/gfx/codec/png_codec.h"
#include "url/gurl.h"
#include "url/origin.h"
#include "third_party/jni_zero/jni_zero.h"

// Must come after all headers that specialize FromJniType() / ToJniType().
#include "engine/extension_apk/extension_runtime_jni_headers/ExtensionRuntimeService_jni.h"

#if defined(CHROMORPH_TEST_DEVTOOLS)
#include "content/public/browser/android/devtools_auth.h"
#include "content/public/browser/devtools_agent_host.h"
#include "content/public/browser/devtools_socket_factory.h"
#include "net/base/net_errors.h"
#include "net/socket/unix_domain_server_socket_posix.h"
#endif

namespace org::chromorph::extension_runtime {
namespace {

#if defined(CHROMORPH_TEST_DEVTOOLS)
// Debug APK only. Follow the Android content shell's authenticated local
// socket path. No TCP, tethering, JS evaluation IPC or test extension hooks.
class TestSocketFactory final : public content::DevToolsSocketFactory {
 private:
  std::unique_ptr<net::ServerSocket> CreateForHttpServer() override {
    auto socket = std::make_unique<net::UnixDomainServerSocket>(
        base::BindRepeating(&content::CanUserConnectToDevTools), true);
    if (socket->BindAndListen("chromorph_test_devtools_remote", 4) != net::OK)
      return nullptr;
    return socket;
  }
  std::unique_ptr<net::ServerSocket> CreateForTethering(std::string*) override {
    return nullptr;
  }
};
#endif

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

  // IPC management and storage state. UI-thread only, like every registry
  // access: ExtensionRegistrar, UnpackedInstaller and StorageFrontend
  // complete their asynchronous work on the UI thread, and the JNI entry
  // points run there too.
  // Install and storage complete asynchronously on the UI thread while their
  // callers wait on separate IPC dispatcher threads. Each operation gets a
  // monotonically increasing id and its terminal result is stored under that
  // id until the caller consumes it: a single shared slot lets one completion
  // overwrite the other, or hands a waiter a stale result from an earlier
  // request with the same method name.
  base::DictValue operation_results;
  int next_operation_id = 1;
  bool install_in_progress = false;
  bool storage_in_progress = false;
  int unpacked_restores_in_progress = 0;
  // Ids restored by the current process, so the Java adapter can report the
  // real restore pass in a log tag the acceptance harness reads.
  base::ListValue restored_extension_ids;
  // CRX3 installs live under the INTERNAL location and are rebuilt from the
  // extension prefs by RestoreInstalledCrx; report them separately so the
  // unpacked restore evidence keeps its exact meaning.
  base::ListValue restored_crx_extension_ids;

  // G7 action popups. Each entry is a real popup WebContents owned by the
  // runtime; the loader's popup window only supplies the output Surface and
  // input events. UI-thread only. Destroyed on stop before the profile goes
  // away, because a WebContents is bound to the BrowserContext.
  std::unordered_map<std::string,
                     std::unique_ptr<::chromorph::ChromorphPopup>>
      popups;

  // Extensions menu bookkeeping (reload-required origins). Upstream stores
  // this on TabHelper; the runtime has no host tab, so the menu component keeps
  // it per profile and clears it on stop. UI-thread only.
  std::unique_ptr<::chromorph::ExtensionsMenuState> menu_state;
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

uint64_t CurrentGeneration() {
  RuntimeState* state = GetRuntimeState();
  base::AutoLock lock(state->lock);
  return state->generation;
}

// Stores the terminal result of one asynchronous operation under its id. The
// table is bounded, so a caller that never polls cannot grow it without
// limit; at most one install and one storage operation are in flight at once.
void RecordOperationResult(int operation_id, base::DictValue result) {
  RuntimeState* state = GetRuntimeState();
  state->operation_results.Set(std::to_string(operation_id),
                               std::move(result));
  while (state->operation_results.size() > 8) {
    state->operation_results.erase(state->operation_results.begin());
  }
}

// Records an operation result only after the profile prefs reach disk. The
// runtime owns its profile and can be stopped (or force-stopped) right after
// an operation returns, so installs and management changes must be durable
// before the caller is told they succeeded. Falls back to an immediate record
// when no pref service exists or the generation already changed.
void RecordOperationResultAfterPrefsFlush(uint64_t generation,
                                          int operation_id,
                                          base::DictValue result) {
  RuntimeState* state = GetRuntimeState();
  if (!IsCurrentGeneration(generation)) {
    return;
  }
  if (state->prefs) {
    state->prefs->CommitPendingWrite(base::BindOnce(
        [](uint64_t flush_generation, int flush_operation_id,
           base::DictValue flush_result) {
          if (!IsCurrentGeneration(flush_generation)) {
            return;
          }
          RecordOperationResult(flush_operation_id, std::move(flush_result));
        },
        generation, operation_id, std::move(result)));
    return;
  }
  RecordOperationResult(operation_id, std::move(result));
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

std::string ErrorJson(std::string_view detail) {
  base::DictValue dict;
  dict.Set("ok", false);
  dict.Set("detail", detail);
  return StatusJson(std::move(dict));
}

std::string_view LocationToString(extensions::mojom::ManifestLocation location) {
  switch (location) {
    case extensions::mojom::ManifestLocation::kInternal:
      return "internal";
    case extensions::mojom::ManifestLocation::kExternalPref:
      return "external_pref";
    case extensions::mojom::ManifestLocation::kExternalRegistry:
      return "external_registry";
    case extensions::mojom::ManifestLocation::kUnpacked:
      return "unpacked";
    case extensions::mojom::ManifestLocation::kComponent:
      return "component";
    case extensions::mojom::ManifestLocation::kExternalPrefDownload:
      return "external_pref_download";
    case extensions::mojom::ManifestLocation::kExternalPolicyDownload:
      return "external_policy_download";
    case extensions::mojom::ManifestLocation::kCommandLine:
      return "command_line";
    case extensions::mojom::ManifestLocation::kExternalPolicy:
      return "external_policy";
    case extensions::mojom::ManifestLocation::kExternalComponent:
      return "external_component";
    case extensions::mojom::ManifestLocation::kInvalidLocation:
      break;
  }
  return "invalid";
}

std::string_view TypeToString(extensions::Manifest::Type type) {
  switch (type) {
    case extensions::Manifest::Type::kExtension:
      return "extension";
    case extensions::Manifest::Type::kTheme:
      return "theme";
    case extensions::Manifest::Type::kUserScript:
      return "user_script";
    case extensions::Manifest::Type::kHostedApp:
      return "hosted_app";
    case extensions::Manifest::Type::kLegacyPackagedApp:
      return "legacy_packaged_app";
    case extensions::Manifest::Type::kPlatformApp:
      return "platform_app";
    case extensions::Manifest::Type::kSharedModule:
      return "shared_module";
    case extensions::Manifest::Type::kLoginScreenExtension:
      return "login_screen_extension";
    case extensions::Manifest::Type::kChromeOSSystemExtension:
      return "chromeos_system_extension";
    case extensions::Manifest::Type::kUnknown:
    case extensions::Manifest::Type::kNumLoadTypes:
      break;
  }
  return "unknown";
}

base::DictValue ExtensionToDict(const extensions::ExtensionRegistry& registry,
                                const extensions::Extension& extension) {
  base::DictValue dict;
  dict.Set("id", extension.id());
  dict.Set("name", extension.name());
  dict.Set("version", extension.VersionString());
  dict.Set("type", TypeToString(extension.GetType()));
  dict.Set("location", LocationToString(extension.location()));
  dict.Set("enabled", registry.enabled_extensions().Contains(extension.id()));
  // The toolbar's pinned list, read from the same ExtensionPrefs pref the
  // upstream browser-layer ToolbarActionsModel consumes
  // (extensions.pinned_extensions). The loader paints toolbar buttons only for
  // pinned actions, in this pref's order; it does not keep a second pinned
  // model of its own.
  if (extensions::ExtensionPrefs* prefs =
          extensions::ExtensionPrefs::Get(registry.browser_context())) {
    extensions::ExtensionIdList pinned = prefs->GetPinnedExtensions();
    auto position = std::find(pinned.begin(), pinned.end(), extension.id());
    dict.Set("pinned", position != pinned.end());
    dict.Set("pinned_index", position == pinned.end()
                                 ? -1
                                 : static_cast<int>(
                                       std::distance(pinned.begin(), position)));
  }
  // The manifest action (action/browser_action/page_action) is the real
  // upstream ExtensionAction; the extensions menu uses these fields to decide
  // whether a row can execute that action and whether execution opens a popup
  // instead of dispatching action.onClicked.
  if (extensions::ExtensionActionManager* action_manager =
          extensions::ExtensionActionManager::Get(registry.browser_context())) {
    extensions::ExtensionAction* action =
        action_manager->GetExtensionAction(extension);
    dict.Set("has_action", action != nullptr);
    if (action) {
      dict.Set("has_popup", action->HasPopup(
                                 extensions::ExtensionAction::kDefaultTabId));
    }
  }
  // The active permission set is the one the API surface is allowed to use;
  // reading it from PermissionsData keeps a withheld host permission out of
  // the answer instead of reporting the manifest's request.
  const extensions::PermissionsData* permissions = extension.permissions_data();
  if (!permissions) {
    return dict;
  }
  const extensions::PermissionSet& active = permissions->active_permissions();
  base::ListValue api_permissions;
  for (const std::string& permission : active.GetAPIsAsStrings()) {
    api_permissions.Append(permission);
  }
  dict.Set("api_permissions", std::move(api_permissions));
  base::ListValue host_permissions;
  for (const URLPattern& pattern : active.explicit_hosts()) {
    host_permissions.Append(pattern.GetAsString());
  }
  dict.Set("host_permissions", std::move(host_permissions));
  return dict;
}

// ---------------------------------------------------------------------------
// Management / storage / events / messaging helpers.
//
// These mirror the Phase 7 engine-host bridge, but every object comes from the
// standalone runtime's own BrowserContext instead of a Chrome Profile. No
// state is stored in this file that Chromium does not already own; the record
// file below only names unpacked install directories, which Chromium itself
// does not restore for IPC-installed extensions.
// ---------------------------------------------------------------------------

constexpr char kUnpackedRecordName[] = "cem-ipc-unpacked.txt";

// Chrome's developer-mode preference, registered by
// chrome/browser/ui/webui/extensions/extensions_ui_prefs.cc and read through
// chrome/common/pref_names.h. The standalone runtime cannot depend on those
// product layers, so it registers the same persisted key in its own profile.
// It is set when an unpacked install is accepted, exactly like the Phase 7
// bridge; official Chrome's profile is never touched.
constexpr char kDeveloperModePref[] = "extensions.ui.developer_mode";

// chrome/browser/ui/webui/extensions/extensions_ui_prefs.cc also registers
// this preference (default true) for the chrome://extensions page's "pin new
// extensions by default" toggle. It is the same persisted key
// chrome/common/pref_names.h defines, so the runtime keeps the profile
// compatible with Chrome.
constexpr char kExtensionsPinnedByDefaultPref[] =
    "extensions.pinned_by_default";

// chrome/browser/ui/toolbar/toolbar_actions_model.cc pins a newly installed
// extension when the profile's pin-by-default preference is set. The
// standalone runtime deliberately has no browser product layer, so this one
// browser-model default is mirrored at the end of a successful install; the
// pinned list itself stays the real extensions.pinned_extensions pref that
// ExtensionPrefs persists and that the ported extensions menu and the loader's
// toolbar both read.
void PinInstalledExtensionIfDefault(content::BrowserContext* context,
                                    const extensions::Extension* extension) {
  if (!context || !extension) {
    return;
  }
  extensions::ExtensionPrefs* prefs = extensions::ExtensionPrefs::Get(context);
  PrefService* profile_prefs = user_prefs::UserPrefs::Get(context);
  const bool toggle =
      profile_prefs &&
      profile_prefs->GetBoolean(kExtensionsPinnedByDefaultPref);
  extensions::ExtensionActionManager* manager =
      extensions::ExtensionActionManager::Get(context);
  extensions::ExtensionAction* action =
      manager ? manager->GetExtensionAction(*extension) : nullptr;
  // Pin-by-default only applies to extensions that expose a toolbar action,
  // matching toolbar_actions_model.cc's is_pinned_by_feature branch. The
  // preference itself is upstream's persisted user choice: a profile that has
  // the toggle off keeps its extensions unpinned.
  if (!prefs || !toggle || !action) {
    return;
  }
  extensions::ExtensionIdList pinned = prefs->GetPinnedExtensions();
  if (std::find(pinned.begin(), pinned.end(), extension->id()) ==
      pinned.end()) {
    pinned.push_back(extension->id());
    prefs->SetPinnedExtensions(pinned);
    LOG(INFO) << "Chromorph default pin applied id=" << extension->id()
              << " pinned_count=" << pinned.size();
  }
}

base::FilePath UnpackedRecordPath(content::BrowserContext* context) {
  return context->GetPath().AppendASCII(kUnpackedRecordName);
}

std::vector<base::FilePath> ReadUnpackedRecord(content::BrowserContext* context) {
  std::string text;
  if (!base::ReadFileToString(UnpackedRecordPath(context), &text)) {
    return {};
  }
  std::vector<base::FilePath> paths;
  for (const std::string& line :
       base::SplitString(text, "\n", base::TRIM_WHITESPACE,
                         base::SPLIT_WANT_NONEMPTY)) {
    paths.push_back(base::FilePath::FromUTF8Unsafe(line));
  }
  return paths;
}

void WriteUnpackedRecord(content::BrowserContext* context,
                         const std::vector<base::FilePath>& paths) {
  std::string text;
  for (const base::FilePath& path : paths) {
    text += path.AsUTF8Unsafe();
    text += '\n';
  }
  if (!base::WriteFile(UnpackedRecordPath(context), text)) {
    LOG(ERROR) << "Chromorph runtime cannot write the unpacked restore record";
  }
}

void RecordUnpackedPath(content::BrowserContext* context,
                        const base::FilePath& path) {
  std::vector<base::FilePath> paths = ReadUnpackedRecord(context);
  if (std::find(paths.begin(), paths.end(), path) == paths.end()) {
    paths.push_back(path);
    WriteUnpackedRecord(context, paths);
  }
}

void ForgetUnpackedPath(content::BrowserContext* context,
                        const base::FilePath& path) {
  std::vector<base::FilePath> paths = ReadUnpackedRecord(context);
  auto it = std::find(paths.begin(), paths.end(), path);
  if (it != paths.end()) {
    paths.erase(it);
    WriteUnpackedRecord(context, paths);
  }
}

// Only directories created by this runtime's Java staging layer may be
// removed on uninstall; a mis-recorded path must never turn uninstall into a
// recursive delete somewhere else.
bool IsStagingInstallPath(const base::FilePath& path) {
  return path.AsUTF8Unsafe().find("/cem/extension-staging/") !=
         std::string::npos;
}

extensions::ExtensionRegistry* GetRegistry(content::BrowserContext* context) {
  return context ? extensions::ExtensionRegistry::Get(context) : nullptr;
}

extensions::ExtensionSystem* GetExtensionSystem(
    content::BrowserContext* context) {
  return context ? extensions::ExtensionSystem::Get(context) : nullptr;
}

bool RuntimeReady(content::BrowserContext* context) {
  extensions::ExtensionSystem* system = GetExtensionSystem(context);
  return system && system->is_ready();
}

// Reports the registry's current view of `id` after a management call.
std::string ManagementResultJson(content::BrowserContext* context,
                                 bool ok,
                                 std::string_view detail,
                                 const std::string& id) {
  base::DictValue dict;
  dict.Set("ok", ok);
  if (!detail.empty()) {
    dict.Set("detail", detail);
  }
  if (!id.empty()) {
    dict.Set("id", id);
  }
  extensions::ExtensionRegistry* registry = ok ? GetRegistry(context) : nullptr;
  if (registry) {
    extensions::ExtensionSet installed =
        registry->GenerateInstalledExtensionsSet();
    const extensions::Extension* extension = installed.GetByID(id);
    if (extension) {
      dict.Set("extension", ExtensionToDict(*registry, *extension));
    } else {
      dict.Set("extension", base::Value());
    }
    dict.Set("installed_count", static_cast<int>(installed.size()));
    dict.Set("enabled_count",
             static_cast<int>(registry->enabled_extensions().size()));
  }
  RuntimeState* state = GetRuntimeState();
  dict.Set("operation_in_progress", state->install_in_progress);
  dict.Set("unpacked_restores_in_progress", state->unpacked_restores_in_progress);
  return StatusJson(std::move(dict));
}

std::string_view ActionTypeName(extensions::ActionInfo::Type type) {
  switch (type) {
    case extensions::ActionInfo::Type::kAction:
      return "action";
    case extensions::ActionInfo::Type::kBrowser:
      return "browser_action";
    case extensions::ActionInfo::Type::kPage:
      return "page_action";
  }
  return "unknown";
}

std::string_view RequestActionTypeName(
    extensions::declarative_net_request::RequestAction::Type type) {
  using Type = extensions::declarative_net_request::RequestAction::Type;
  switch (type) {
    case Type::BLOCK:
      return "block";
    case Type::COLLAPSE:
      return "collapse";
    case Type::ALLOW:
      return "allow";
    case Type::REDIRECT:
      return "redirect";
    case Type::UPGRADE:
      return "upgrade";
    case Type::ALLOW_ALL_REQUESTS:
      return "allow_all_requests";
    case Type::MODIFY_HEADERS:
      return "modify_headers";
  }
  return "unknown";
}

std::optional<base::DictValue> ParseRequest(const std::string& request,
                                            std::string* error) {
  std::optional<base::Value> parsed =
      base::JSONReader::Read(request, base::JSON_PARSE_RFC);
  if (!parsed || !parsed->is_dict()) {
    *error = "request is not a JSON object";
    return std::nullopt;
  }
  return std::move(parsed->GetDict());
}

// Event names handed to the event router follow the extension API convention
// "<namespace>.<event>" with ASCII alphanumerics and dots. The dispatcher is
// reachable only through the authenticated ACL, but a malformed name must
// still be rejected here rather than reaching histogram code.
bool IsValidExtensionEventName(std::string_view name) {
  if (name.empty() || name.size() > 128) {
    return false;
  }
  bool has_dot = false;
  bool has_segment = false;
  for (char c : name) {
    if (c == '.') {
      if (!has_segment) {
        return false;
      }
      has_dot = true;
      has_segment = false;
      continue;
    }
    if (!base::IsAsciiAlphaNumeric(c)) {
      return false;
    }
    has_segment = true;
  }
  return has_dot && has_segment;
}

// Dispatches one event through the real upstream EventRouter. The event is
// delivered to the extension's registered listeners (starting a lazy MV3
// service worker if needed); `listener` reports whether one was known at
// dispatch time so a race with worker startup is observable.
std::string DispatchExtensionEventJson(
    content::BrowserContext* context,
    const extensions::Extension& extension,
    const std::string& event_name,
    base::ListValue args,
    extensions::events::HistogramValue histogram) {
  auto* router = extensions::EventRouter::Get(context);
  if (!router) {
    base::DictValue dict;
    dict.Set("ok", false);
    dict.Set("code", "UNAVAILABLE");
    dict.Set("detail", "no event router exists for the runtime context");
    return StatusJson(std::move(dict));
  }
  const bool listener =
      router->ExtensionHasEventListener(extension.id(), event_name);
  auto event_args = base::MakeRefCounted<extensions::EventArgs>();
  event_args->data = std::move(args);
  auto event = std::make_unique<extensions::Event>(
      histogram, event_name, std::move(event_args), context);
  router->DispatchEventToExtension(extension.id(), std::move(event));

  base::DictValue dict;
  dict.Set("ok", true);
  dict.Set("id", extension.id());
  dict.Set("event", event_name);
  dict.Set("dispatched", true);
  dict.Set("listener", listener);
  return StatusJson(std::move(dict));
}

// One end of a real extension message channel hosted by the runtime itself.
// `MessageService` accepts a native endpoint, so the extension's worker sees a
// real `runtime.onMessageExternal` channel and `sendResponse` returns through
// the same upstream path. The answer is recorded asynchronously: the Android
// message pump does not support a nested RunLoop, so the JNI call returns a
// request id and the caller polls for the result on later transactions.
class EngineNativeMessagePort : public extensions::MessagePort {
 public:
  struct State {
    base::Lock lock;
    bool done = false;
    bool ok = false;
    bool timed_out = false;
    std::string response;
    std::string error;
    base::TimeTicks created = base::TimeTicks::Now();

    bool IsDone() {
      base::AutoLock guard(lock);
      return done;
    }
  };

  EngineNativeMessagePort(
      base::WeakPtr<extensions::MessagePort::ChannelDelegate> delegate,
      const extensions::PortId& port_id,
      std::shared_ptr<State> state)
      : extensions::MessagePort(std::move(delegate), port_id),
        state_(std::move(state)) {}

  bool IsValidPort() override { return !state_->IsDone(); }

  void DispatchOnMessage(extensions::Message message) override {
    base::AutoLock guard(state_->lock);
    if (state_->done) {
      return;
    }
    state_->done = true;
    if (!std::holds_alternative<std::string>(message.message_data())) {
      state_->ok = false;
      state_->error =
          "structured-clone responses are not supported by the runtime bridge";
    } else {
      state_->ok = true;
      state_->response = message.data();
    }
  }

  void DispatchOnDisconnect(const std::string& error_message) override {
    base::AutoLock guard(state_->lock);
    if (state_->done) {
      return;
    }
    state_->done = true;
    state_->ok = false;
    state_->error = error_message;
  }

 private:
  std::shared_ptr<State> state_;
};

// A pending send keeps the real channel's opener PortId so cancel, timeout and
// capacity eviction can close the MessageService channel. Erasing the record
// alone would leave the upstream channel (and its lazy keepalive) alive.
struct PendingMessage {
  std::shared_ptr<EngineNativeMessagePort::State> state;
  extensions::PortId port_id;
};

base::Lock g_pending_messages_lock;
std::unordered_map<std::string, PendingMessage> g_pending_messages;
constexpr size_t kMaxPendingMessages = 16;
constexpr base::TimeDelta kPendingMessageTtl = base::Seconds(60);

// Callers hold g_pending_messages_lock. Returns the channels of expired
// entries; the caller closes them after releasing the lock, because
// CloseChannel dispatches back into EngineNativeMessagePort.
std::vector<extensions::PortId> PrunePendingMessagesLocked() {
  std::vector<extensions::PortId> expired;
  const base::TimeTicks now = base::TimeTicks::Now();
  for (auto it = g_pending_messages.begin();
       it != g_pending_messages.end();) {
    bool stale = false;
    {
      base::AutoLock guard(it->second.state->lock);
      stale = !it->second.state->done &&
              now - it->second.state->created > kPendingMessageTtl;
    }
    if (stale) {
      expired.push_back(it->second.port_id);
      it = g_pending_messages.erase(it);
    } else {
      ++it;
    }
  }
  return expired;
}

void ClosePendingChannels(extensions::MessageService* service,
                          const std::vector<extensions::PortId>& port_ids,
                          const std::string& error_message) {
  if (!service) {
    return;
  }
  for (const extensions::PortId& port_id : port_ids) {
    service->CloseChannel(port_id, error_message);
  }
}

// Enforces the timeout the send transaction advertised to the caller. The
// delayed task runs on the UI thread; a stopped runtime invalidates the
// generation, and a completed or cancelled request is no longer in the map.
void OnPendingMessageTimeout(uint64_t generation,
                             const std::string& request_id,
                             int timeout_ms) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  RuntimeState* state = GetRuntimeState();
  if (!IsCurrentGeneration(generation) || !state->context) {
    return;
  }
  std::optional<extensions::PortId> port_id;
  {
    base::AutoLock guard(g_pending_messages_lock);
    auto it = g_pending_messages.find(request_id);
    if (it == g_pending_messages.end()) {
      return;
    }
    {
      base::AutoLock state_guard(it->second.state->lock);
      if (it->second.state->done) {
        return;
      }
      it->second.state->done = true;
      it->second.state->ok = false;
      it->second.state->timed_out = true;
      it->second.state->error = "the extension did not answer within " +
                                std::to_string(timeout_ms) + " ms";
    }
    port_id = it->second.port_id;
  }
  // Keep the completed record so the caller's next `result` poll receives the
  // timeout; it is removed there (or by the TTL prune if never polled).
  ClosePendingChannels(extensions::MessageService::Get(state->context.get()),
                       {*port_id}, "the external message channel timed out");
}

void FinishStorageOperation(int operation_id,
                            const std::string& op,
                            const std::string& id,
                            bool ok,
                            std::optional<base::DictValue> data,
                            std::optional<base::ListValue> keys,
                            const std::optional<std::string>& error) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  RuntimeState* state = GetRuntimeState();
  base::DictValue dict;
  dict.Set("operation_id", operation_id);
  dict.Set("method", "engine.extension.storage");
  dict.Set("op", op);
  dict.Set("id", id);
  dict.Set("state", ok ? "done" : "failed");
  dict.Set("ok", ok);
  if (data) {
    dict.Set("data", std::move(*data));
  }
  if (keys) {
    dict.Set("keys", std::move(*keys));
  }
  if (!ok && error) {
    dict.Set("detail", *error);
  }
  RecordOperationResult(operation_id, std::move(dict));
  state->storage_in_progress = false;
}

void OnStorageGetFinished(int operation_id,
                          const std::string& id,
                          extensions::StorageFrontend::GetResult result) {
  std::optional<base::DictValue> data;
  if (result.data) {
    data = std::move(*result.data);
  }
  FinishStorageOperation(operation_id, "get", id, result.status.success,
                         std::move(data), std::nullopt, result.status.error);
}

void OnStorageKeysFinished(int operation_id,
                           const std::string& id,
                           extensions::StorageFrontend::GetKeysResult result) {
  std::optional<base::ListValue> keys;
  if (result.data) {
    keys = std::move(*result.data);
  }
  FinishStorageOperation(operation_id, "keys", id, result.status.success,
                         std::nullopt, std::move(keys), result.status.error);
}

void OnStorageWriteFinished(int operation_id,
                            const std::string& op,
                            const std::string& id,
                            extensions::StorageFrontend::ResultStatus status) {
  FinishStorageOperation(operation_id, op, id, status.success, std::nullopt,
                         std::nullopt, status.error);
}

// Reloads every recorded unpacked install after the extension system became
// ready. Chromium has no startup provider for IPC-installed unpacked
// extensions, so the runtime keeps this record and re-runs the real
// UnpackedInstaller for it. The count is exposed to the IPC caller so READY
// is not reported before the restored extensions are in the registry.
void RestoreUnpacked(uint64_t generation) {
  RuntimeState* state = GetRuntimeState();
  if (!IsCurrentGeneration(generation) || !state->context) {
    return;
  }
  content::BrowserContext* context = state->context.get();
  extensions::ExtensionRegistry* registry = GetRegistry(context);
  if (!registry) {
    return;
  }
  const std::vector<base::FilePath> recorded = ReadUnpackedRecord(context);
  std::vector<base::FilePath> kept;
  const extensions::ExtensionSet installed =
      registry->GenerateInstalledExtensionsSet();
  int loaded = 0;
  int already_installed = 0;
  int dropped = 0;
  for (const base::FilePath& directory : recorded) {
    if (!base::PathExists(directory.AppendASCII("manifest.json"))) {
      LOG(WARNING) << "Chromorph runtime drops unpacked record without a"
                      " manifest: "
                   << directory.AsUTF8Unsafe();
      ++dropped;
      continue;
    }
    kept.push_back(directory);
    bool present = false;
    for (const auto& extension : installed) {
      if (extension->path() == directory) {
        present = true;
        break;
      }
    }
    if (present) {
      ++already_installed;
      continue;
    }
    ++state->unpacked_restores_in_progress;
    scoped_refptr<extensions::UnpackedInstaller> installer =
        extensions::UnpackedInstaller::Create(context);
    installer->set_completion_callback(base::BindOnce(
        [](uint64_t generation, const extensions::Extension* extension,
           const base::FilePath& path, const std::u16string& error) {
          if (IsCurrentGeneration(generation)) {
            RuntimeState* owner = GetRuntimeState();
            if (owner->unpacked_restores_in_progress > 0) {
              --owner->unpacked_restores_in_progress;
            }
            if (extension) {
              owner->restored_extension_ids.Append(extension->id());
            }
          }
          if (extension) {
            LOG(INFO) << "Chromorph runtime restored unpacked extension "
                      << extension->id();
          } else {
            LOG(ERROR) << "Chromorph runtime cannot restore unpacked extension"
                          " at "
                       << path.AsUTF8Unsafe() << ": "
                       << base::UTF16ToUTF8(error);
          }
        },
        generation));
    installer->Load(directory);
    ++loaded;
  }
  if (kept.size() != recorded.size()) {
    WriteUnpackedRecord(context, kept);
  }
  LOG(INFO) << "Chromorph runtime restore pass: loaded=" << loaded
            << " already_installed=" << already_installed
            << " dropped=" << dropped << " recorded=" << kept.size();
}

// Reads the sanitized manifest SandboxedUnpacker wrote into the install
// directory. Used only when the pref record has no manifest copy (a crash
// before the pref flush); the manifest already carries the verified public
// key, so REQUIRE_KEY still holds.
std::optional<base::DictValue> ReadInstalledManifest(
    const base::FilePath& extension_path) {
  std::string contents;
  if (!base::ReadFileToString(
          extension_path.Append(extensions::kManifestFilename), &contents)) {
    return std::nullopt;
  }
  std::optional<base::Value> value =
      base::JSONReader::Read(contents, base::JSON_PARSE_RFC);
  if (!value || !value->is_dict()) {
    return std::nullopt;
  }
  return std::move(*value).TakeDict();
}

// Rebuilds the INTERNAL (CRX-installed) extensions recorded in the profile
// prefs. The runtime deliberately has no Chrome ExtensionService, so the
// upstream InstalledLoader (which requires a chrome::Profile) is unavailable.
// This pass mirrors its essential steps for the only internal location this
// runtime can create - CrxInstaller's kInternal: read the stored manifest and
// creation flags from ExtensionPrefs, re-create the Extension object, and
// register it through the real ExtensionRegistrar, which restores the
// enabled/disabled state from those same prefs. No CRX signature is rechecked
// here: the archive was verified before it was written under the install
// directory, and this is the same trust model Chrome uses when reloading an
// installed extension on startup.
void RestoreInstalledCrx(uint64_t generation) {
  RuntimeState* state = GetRuntimeState();
  if (!IsCurrentGeneration(generation) || !state->context) {
    return;
  }
  content::BrowserContext* context = state->context.get();
  auto* prefs = extensions::ExtensionPrefs::Get(context);
  auto* registrar = extensions::ExtensionRegistrar::Get(context);
  auto* extension_system = extensions::ExtensionSystem::Get(context);
  extensions::ExtensionRegistry* registry = GetRegistry(context);
  if (!prefs || !registrar || !extension_system || !registry) {
    LOG(WARNING) << "Chromorph runtime CRX restore skipped: extension services"
                    " are unavailable";
    return;
  }

  int restored = 0;
  int already_installed = 0;
  int failed = 0;
  for (extensions::ExtensionPrefs::InstallRecord& info :
       prefs->GetInstalledExtensionsInfo()) {
    if (info.extension_location !=
        extensions::mojom::ManifestLocation::kInternal) {
      continue;
    }
    if (registry->GetInstalledExtension(info.extension_id)) {
      ++already_installed;
      continue;
    }
    // The install-time pref record carries the manifest for non-unpacked
    // locations. A crash before the pref flush can leave only the on-disk
    // manifest; SandboxedUnpacker's rewritten copy is authoritative then.
    std::optional<base::DictValue> stored_manifest;
    if (info.extension_manifest) {
      stored_manifest = info.extension_manifest->Clone();
    } else {
      stored_manifest = ReadInstalledManifest(info.extension_path);
    }
    if (!stored_manifest) {
      LOG(WARNING) << "Chromorph runtime CRX restore skips record without a"
                      " readable manifest: "
                   << info.extension_id;
      ++failed;
      continue;
    }

    int creation_flags = prefs->GetCreationFlags(info.extension_id) |
                         extensions::Extension::REQUIRE_KEY;
    // Upstream InstalledLoader::GetCreationFlags(): the AllowFileAccess pref
    // is the source of truth, not any previously stored flag bit.
    creation_flags &= ~extensions::Extension::ALLOW_FILE_ACCESS;
    if (prefs->AllowFileAccess(info.extension_id)) {
      creation_flags |= extensions::Extension::ALLOW_FILE_ACCESS;
    }

    std::u16string error;
    // The stored manifest was localized when SandboxedUnpacker wrote it, so
    // re-creating the Extension from it matches upstream's common path
    // (locale unchanged). InstalledLoader's locale-change relocalization
    // needs file_util::LoadExtension under base::ScopedAllowBlocking, whose
    // constructor is friend-only and unavailable outside the product layer;
    // this runtime does not take a dependency on that layer.
    scoped_refptr<const extensions::Extension> extension =
        extensions::Extension::Create(
            info.extension_path, info.extension_location, *stored_manifest,
            creation_flags, &error);

    if (!extension || extension->id() != info.extension_id) {
      LOG(ERROR) << "Chromorph runtime cannot restore CRX extension "
                 << info.extension_id << " at "
                 << info.extension_path.AsUTF8Unsafe() << ": "
                 << (extension ? "id mismatch" : base::UTF16ToUTF8(error));
      ++failed;
      continue;
    }

    if (!prefs->IsExtensionDisabled(extension->id())) {
      extensions::disable_reason::DisableReason reason =
          extensions::disable_reason::DISABLE_NONE;
      if (extension_system->management_policy()->MustRemainDisabled(
              extension.get(), &reason) &&
          reason != extensions::disable_reason::DISABLE_NONE) {
        prefs->AddDisableReason(extension->id(), reason);
      }
    }

    registrar->AddExtension(extension);
    state->restored_crx_extension_ids.Append(extension->id());
    ++restored;
    LOG(INFO) << "Chromorph runtime restored CRX extension " << extension->id()
              << " version=" << extension->VersionString();
  }
  LOG(INFO) << "Chromorph runtime CRX restore pass: restored=" << restored
            << " already_installed=" << already_installed
            << " failed=" << failed;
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
  state->operation_results.clear();
  state->install_in_progress = false;
  state->storage_in_progress = false;
  state->unpacked_restores_in_progress = 0;
  state->restored_extension_ids.clear();
  state->restored_crx_extension_ids.clear();

  // The production path starts with no bootstrap extension: extensions come
  // from the real registry (and later IPC installs), not from a fixture. The
  // smoke path still supplies a directory and gets the original validation.
  const bool has_bootstrap_extension = !extension_dir_utf8.empty();
  const base::FilePath extension_dir =
      base::FilePath::FromUTF8Unsafe(extension_dir_utf8);
  if (has_bootstrap_extension && !base::DirectoryExists(extension_dir)) {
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
  // i18n.getAcceptLanguages reads this profile as soon as a worker starts.
  // Use Chromium's localized defaults before constructing the PrefService.
  language::LanguagePrefs::RegisterProfilePrefs(registry.get());
  // The IPC management surface is this profile's developer mode: there is no
  // user-facing extensions UI to toggle the preference. Register the same
  // persisted key Chrome uses so the profile stays compatible and the
  // upstream unpacked-install policies see a consistent value.
  registry->RegisterBooleanPref(
      kDeveloperModePref, false,
      user_prefs::PrefRegistrySyncable::SYNCABLE_PREF);
  registry->RegisterBooleanPref(
      kExtensionsPinnedByDefaultPref, true,
      user_prefs::PrefRegistrySyncable::SYNCABLE_PREF);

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
  // The runtime has no extensions UI toggle; accepting unpacked installs over
  // the authenticated IPC surface is the developer-mode decision. Persist the
  // same key Chrome's developer-mode switch writes.
  state->prefs->SetBoolean(kDeveloperModePref, true);
  // chrome://extensions reads the same preference for its developer-mode
  // toolbar. Install it before the page can be created.
  ::chromorph::SetExtensionsUIPrefs(state->prefs.get());

  // 2. BrowserContext + keyed service factories.
  state->context =
      std::make_unique<::chromorph::ChromorphBrowserContext>(profile_dir);
  state->menu_state = std::make_unique<::chromorph::ExtensionsMenuState>();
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

  // The upstream chrome://extensions page refreshes through
  // developerPrivate events. The router observes the keyed services created
  // above, so it starts only now; events broadcast before the page registers
  // its listeners are simply not delivered.
  extension_browser_client->StartDeveloperPrivateEventRouter();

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

  if (has_bootstrap_extension) {
    scoped_refptr<const extensions::Extension> extension =
        state->loader->LoadUnpacked(extension_dir);
    if (!extension) {
      return FailureStatus("load-unpacked", state->loader->last_error());
    }
    state->extension = extension;
  }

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

  // 5. Reinstall the extensions this runtime's own IPC installed in an
  // earlier process. Unpacked installs replay through the real
  // UnpackedInstaller (asynchronous); CRX3 installs are rebuilt synchronously
  // from their INTERNAL install records in prefs.
  RestoreUnpacked(generation);
  RestoreInstalledCrx(generation);

#if defined(CHROMORPH_TEST_DEVTOOLS)
  content::DevToolsAgentHost::StartRemoteDebuggingServer(
      std::make_unique<TestSocketFactory>(), profile_dir, base::FilePath());
#endif

  base::DictValue dict;
  dict.Set("ready", true);
  dict.Set("pid", static_cast<int>(base::GetCurrentProcId()));
  dict.Set("profile_path", profile_dir.value());
  dict.Set("prefs_path", prefs_file.value());
  dict.Set("install_dir", install_dir.value());
  dict.Set("unpacked_install_dir", unpacked_install_dir.value());
  if (state->extension) {
    dict.Set("extension_path", state->extension->path().value());
    dict.Set("extension_id", state->extension->id());
    dict.Set("extension_name", state->extension->name());
    dict.Set("extension_version", state->extension->VersionString());
    dict.Set("manifest_version", state->extension->manifest_version());
    dict.Set("location",
             static_cast<int>(state->extension->location()));
    dict.Set("enabled", true);
  }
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

std::string JNI_ExtensionRuntimeService_NativeListExtensions(JNIEnv* env) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  RuntimeState* state = GetRuntimeState();
  if (!state->context) {
    return ErrorJson("extension runtime is not started");
  }
  auto* registry = extensions::ExtensionRegistry::Get(state->context.get());
  if (!registry) {
    return ErrorJson("no extension registry exists for the runtime context");
  }
  base::ListValue list;
  // The union of every registry state: disabled and blocked extensions are
  // part of the installed set, and each row's "enabled" flag says which.
  for (const auto& extension : registry->GenerateInstalledExtensionsSet()) {
    list.Append(ExtensionToDict(*registry, *extension));
  }
  base::DictValue dict;
  dict.Set("ok", true);
  dict.Set("count", static_cast<int>(list.size()));
  dict.Set("extensions", std::move(list));
  return StatusJson(std::move(dict));
}

std::string JNI_ExtensionRuntimeService_NativeGetExtension(
    JNIEnv* env,
    const std::string& id) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  RuntimeState* state = GetRuntimeState();
  if (!state->context) {
    return ErrorJson("extension runtime is not started");
  }
  auto* registry = extensions::ExtensionRegistry::Get(state->context.get());
  if (!registry) {
    return ErrorJson("no extension registry exists for the runtime context");
  }
  extensions::ExtensionSet installed = registry->GenerateInstalledExtensionsSet();
  const extensions::Extension* extension = installed.GetByID(id);
  if (!extension) {
    base::DictValue dict;
    dict.Set("ok", false);
    dict.Set("code", "NOT_FOUND");
    dict.Set("detail", "no installed extension has id " + id);
    return StatusJson(std::move(dict));
  }
  base::DictValue dict;
  dict.Set("ok", true);
  auto row = ExtensionToDict(*registry, *extension);
  // A registry entry alone does not establish that an MV3 worker runs.
  // Expose only a count, never process identities or pointers.
  if (auto* manager = extensions::ProcessManager::Get(state->context.get())) {
    row.Set("active_workers", static_cast<int>(
        manager->GetServiceWorkersForExtension(id).size()));
  }
  dict.Set("extension", std::move(row));
  return StatusJson(std::move(dict));
}

std::string JNI_ExtensionRuntimeService_NativeManagementState(JNIEnv* env) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  RuntimeState* state = GetRuntimeState();
  base::DictValue dict;
  dict.Set("ok", true);
  dict.Set("started", state->context != nullptr);
  dict.Set("ready", state->context && RuntimeReady(state->context.get()));
  dict.Set("operation_in_progress", state->install_in_progress);
  dict.Set("storage_operation_in_progress", state->storage_in_progress);
  dict.Set("unpacked_restores_in_progress", state->unpacked_restores_in_progress);
  if (!state->restored_extension_ids.empty()) {
    dict.Set("restored_extension_ids", state->restored_extension_ids.Clone());
  }
  if (!state->restored_crx_extension_ids.empty()) {
    dict.Set("restored_crx_extension_ids",
             state->restored_crx_extension_ids.Clone());
  }
  if (!state->operation_results.empty()) {
    dict.Set("operation_results", state->operation_results.Clone());
  }
  if (state->context) {
    extensions::ExtensionRegistry* registry = GetRegistry(state->context.get());
    if (registry) {
      dict.Set(
          "installed_count",
          static_cast<int>(registry->GenerateInstalledExtensionsSet().size()));
      dict.Set("enabled_count",
               static_cast<int>(registry->enabled_extensions().size()));
    }
  }
  return StatusJson(std::move(dict));
}

// Reads one varint from a protobuf message without pulling in the generated
// crx3 message classes. The runtime only needs SignedData.crx_id, so the
// top-level and SignedData fields are walked with the wire-format rules from
// components/crx_file/crx3.proto.
bool ReadProtoVarint(base::span<const uint8_t> message,
                     size_t* offset,
                     uint64_t* value) {
  uint64_t result = 0;
  int shift = 0;
  while (*offset < message.size() && shift <= 63) {
    const uint8_t byte = message[(*offset)++];
    result |= static_cast<uint64_t>(byte & 0x7f) << shift;
    if ((byte & 0x80) == 0) {
      *value = result;
      return true;
    }
    shift += 7;
  }
  return false;
}

// Finds one length-delimited (wire type 2) field in a protobuf message.
//
// Protobuf merge semantics keep the *last* occurrence of a singular field.
// The CRX verifier parses the header with the generated protobuf classes, so
// this parser must match: a header that repeats signed_header_data or crx_id
// is interpreted with its final value, not its first one. Returning the first
// value would let a crafted archive present one id to this precheck and a
// different, verifier-approved id to CrxInstaller.
bool FindLengthDelimitedField(base::span<const uint8_t> message,
                              uint64_t wanted_field,
                              base::span<const uint8_t>* out) {
  size_t offset = 0;
  bool found = false;
  while (offset < message.size()) {
    uint64_t tag = 0;
    if (!ReadProtoVarint(message, &offset, &tag)) {
      return false;
    }
    const uint64_t field = tag >> 3;
    const uint64_t wire = tag & 0x7;
    if (wire == 2) {
      uint64_t size = 0;
      if (!ReadProtoVarint(message, &offset, &size) ||
          size > message.size() - offset) {
        return false;
      }
      if (field == wanted_field) {
        *out = message.subspan(offset, static_cast<size_t>(size));
        found = true;
      }
      offset += static_cast<size_t>(size);
    } else if (wire == 0) {
      uint64_t skipped = 0;
      if (!ReadProtoVarint(message, &offset, &skipped)) {
        return false;
      }
    } else if (wire == 1 || wire == 5) {
      const size_t width = wire == 1 ? 8 : 4;
      if (message.size() - offset < width) {
        return false;
      }
      offset += width;
    } else {
      return false;
    }
  }
  return found;
}

// Extracts the crx id that the CRX3 SignedData block declares. It is the same
// value crx_file::Verify derives, so the installer callback can name the
// expected extension instead of diffing the registry before and after.
std::string ReadCrx3ExtensionId(const base::FilePath& path) {
  base::File file(path, base::File::FLAG_OPEN | base::File::FLAG_READ);
  if (!file.IsValid()) {
    return std::string();
  }
  std::array<uint8_t, 12> prefix;
  if (!file.ReadAndCheck(0, prefix)) {
    return std::string();
  }
  constexpr std::array<uint8_t, 4> kMagic = {'C', 'r', '2', '4'};
  if (!std::equal(kMagic.begin(), kMagic.end(), prefix.begin())) {
    return std::string();
  }
  constexpr uint32_t kCrx3Version = 3;
  constexpr uint32_t kMaxHeaderBytes = 1024 * 1024;
  const uint32_t version =
      static_cast<uint32_t>(prefix[4]) |
      (static_cast<uint32_t>(prefix[5]) << 8) |
      (static_cast<uint32_t>(prefix[6]) << 16) |
      (static_cast<uint32_t>(prefix[7]) << 24);
  if (version != kCrx3Version) {
    return std::string();
  }
  const uint32_t header_size =
      static_cast<uint32_t>(prefix[8]) |
      (static_cast<uint32_t>(prefix[9]) << 8) |
      (static_cast<uint32_t>(prefix[10]) << 16) |
      (static_cast<uint32_t>(prefix[11]) << 24);
  if (header_size == 0 || header_size > kMaxHeaderBytes) {
    return std::string();
  }
  std::vector<uint8_t> header(header_size);
  if (!file.ReadAndCheck(12, header)) {
    return std::string();
  }
  base::span<const uint8_t> signed_data;
  if (!FindLengthDelimitedField(header, 10000, &signed_data)) {
    return std::string();
  }
  base::span<const uint8_t> crx_id;
  if (!FindLengthDelimitedField(signed_data, 1, &crx_id) ||
      crx_id.size() != crx_file::id_util::kIdSize) {
    return std::string();
  }
  return crx_file::id_util::GenerateIdFromHex(base::HexEncode(crx_id));
}

// Installs one unpacked extension through Chromium's real UnpackedInstaller.
// The call answers "pending"; the completion callback records the terminal
// operation that the IPC adapter polls through NativeManagementState().
std::string JNI_ExtensionRuntimeService_NativeInstallUnpacked(
    JNIEnv* env,
    const std::string& path) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  RuntimeState* state = GetRuntimeState();
  if (!state->context) {
    return ErrorJson("extension runtime is not started");
  }
  if (!RuntimeReady(state->context.get())) {
    return ErrorJson("extension system is not ready");
  }
  if (state->install_in_progress) {
    return ErrorJson("another unpacked install is still in progress");
  }
  base::FilePath directory = base::FilePath::FromUTF8Unsafe(path);
  if (!base::DirectoryExists(directory)) {
    return ErrorJson("install path is not a directory: " + path);
  }
  if (!base::PathExists(directory.AppendASCII("manifest.json"))) {
    return ErrorJson("install path has no manifest.json: " + path);
  }

  const int operation_id = state->next_operation_id++;
  const uint64_t generation = CurrentGeneration();
  state->install_in_progress = true;

  // The real upstream unpacked installer: manifest parsing, permission and
  // preload checks, DNR ruleset indexing and ExtensionRegistrar notifications
  // all run inside Chromium. The completion callback fires on the UI thread
  // after the registry has the extension (or explains why it does not).
  scoped_refptr<extensions::UnpackedInstaller> installer =
      extensions::UnpackedInstaller::Create(state->context.get());
  installer->set_completion_callback(base::BindOnce(
      [](uint64_t generation, int operation_id,
         const extensions::Extension* extension, const base::FilePath& path,
         const std::u16string& error) {
        // A completion posted before Stop/Start belongs to the previous
        // profile generation: it must not clear the new run's install flag or
        // record into its result table.
        if (!IsCurrentGeneration(generation)) {
          LOG(INFO) << "Chromorph runtime drops stale unpacked install"
                       " completion for "
                    << path.AsUTF8Unsafe();
          return;
        }
        RuntimeState* owner = GetRuntimeState();
        owner->install_in_progress = false;
        base::DictValue result;
        result.Set("operation_id", operation_id);
        result.Set("method", "engine.extension.install");
        result.Set("state", extension ? "done" : "failed");
        result.Set("ok", extension != nullptr);
        result.Set("path", path.AsUTF8Unsafe());
        if (extension) {
          result.Set("id", extension->id());
          result.Set("name", extension->name());
          result.Set("version", extension->VersionString());
          PinInstalledExtensionIfDefault(owner->context.get(), extension);
          // Persist the source directory only for staging installs this
          // runtime performed, and only after Chromium accepted them.
          if (owner->context && IsStagingInstallPath(path)) {
            RecordUnpackedPath(owner->context.get(), path);
          }
        } else {
          result.Set("detail", base::UTF16ToUTF8(error));
        }
        RecordOperationResultAfterPrefsFlush(generation, operation_id,
                                            std::move(result));
      },
      generation, operation_id));
  installer->Load(directory);

  base::DictValue dict;
  dict.Set("ok", true);
  dict.Set("state", "pending");
  dict.Set("accepted", true);
  dict.Set("operation_id", operation_id);
  dict.Set("path", path);
  return StatusJson(std::move(dict));
}

namespace {

struct PendingConfirmation {
  std::string id;
  base::OnceCallback<void(bool)> reply;
  base::OneShotTimer timer;
};

PendingConfirmation& CurrentPrompt() {
  static base::NoDestructor<PendingConfirmation> pending;
  return *pending;
}

void ResolveConfirmation(std::string id, bool accepted) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  auto& pending = CurrentPrompt();
  if (!pending.reply || id != pending.id) return;
  pending.timer.Stop();
  pending.id.clear();
  std::move(pending.reply).Run(accepted);
}

class HostInstallPrompt final : public extensions::ExtensionInstallPromptClient {
 public:
  explicit HostInstallPrompt(std::string session) : session_(std::move(session)) {}

  void OnInstallSuccess(scoped_refptr<const extensions::Extension>, SkBitmap*) override {}
  void OnInstallFailure(const extensions::CrxInstallError&) override {}
  void SetUseAppInstalledBubble(bool) override {}
  void SetSkipPostInstallUI(bool) override {}

  void ConfirmInstall(DoneCallback callback,
                      const extensions::Extension* extension) override {
    Show("install", std::move(callback), extension);
  }

  void ConfirmReEnable(DoneCallback callback,
                       const extensions::Extension* extension,
                       content::BrowserContext* context) override {
    Show("reenable", std::move(callback), extension);
  }

  void ShowInstallDialog(DoneCallback callback,
                         const extensions::Extension* extension,
                         const SkBitmap*) override {
    ConfirmInstall(std::move(callback), extension);
  }

  void ConfirmPermissions(DoneCallback callback,
                          const extensions::Extension*,
                          std::unique_ptr<const extensions::PermissionSet>) override {
    // chrome.permissions.request is a separate flow.
    std::move(callback).Run(DoneCallbackPayload(Result::ABORTED));
  }

 private:
  void Show(const char* kind, DoneCallback callback,
            const extensions::Extension* extension) {
    RequestExtensionConfirmation(
        GetRuntimeState()->context.get(), session_, kind, {extension},
        base::BindOnce([](DoneCallback done, bool accepted) {
          std::move(done).Run(DoneCallbackPayload(
              accepted ? Result::ACCEPTED : Result::USER_CANCELED));
        }, std::move(callback)));
  }
  const std::string session_;
};

}  // namespace

void JNI_ExtensionRuntimeService_NativeResolvePrompt(
    JNIEnv*, const std::string& id, bool accepted) {
  ResolveConfirmation(id, accepted);
}

void RequestExtensionConfirmation(
    content::BrowserContext* context,
    std::string session,
    std::string kind,
    std::vector<scoped_refptr<const extensions::Extension>> targets,
    base::OnceCallback<void(bool)> callback) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  auto& pending = CurrentPrompt();
  auto reject = [&]() {
    base::SingleThreadTaskRunner::GetCurrentDefault()->PostTask(
        FROM_HERE, base::BindOnce(std::move(callback), false));
  };
  if (pending.reply || !context || GetRuntimeState()->context.get() != context ||
      targets.empty() || targets.size() > 32) {
    reject();
    return;
  }
  base::ListValue items;
  for (const auto& target : targets) {
    if (!target || !target->is_extension()) {
      reject();
      return;
    }
    base::DictValue item;
    item.Set("id", target->id());
    item.Set("name", target->name());
    item.Set("version", target->VersionString());
    base::ListValue warnings;
    if (kind == "install" || kind == "reenable" || kind == "grant") {
      const auto* provider = extensions::PermissionMessageProvider::Get();
      if (!provider) {
        reject();
        return;
      }
      const auto& permissions =
          extensions::PermissionsParser::GetRequiredPermissions(target.get());
      for (const auto& message : provider->GetPermissionMessages(
               provider->GetAllPermissionIDs(permissions, target->GetType()))) {
        warnings.Append(base::UTF16ToUTF8(message.message()));
        for (const auto& detail : message.submessages())
          warnings.Append(base::UTF16ToUTF8(detail));
      }
    }
    item.Set("warnings", std::move(warnings));
    items.Append(std::move(item));
  }
  base::DictValue payload;
  payload.Set("kind", kind);
  payload.Set("items", std::move(items));
  auto json = base::WriteJson(std::move(payload));
  std::string id = base::UnguessableToken::Create().ToString();
  if (!json || json->size() > 48 * 1024 ||
      !Java_ExtensionRuntimeService_onExtensionPrompt(
          base::android::AttachCurrentThread(), session, id, *json)) {
    reject();
    return;
  }
  pending.id = id;
  pending.reply = base::BindOnce(
      [](uint64_t generation, bool installing,
         std::vector<scoped_refptr<const extensions::Extension>> originals,
         base::OnceCallback<void(bool)> done, bool accepted) {
        if (!IsCurrentGeneration(generation)) return;
        auto* registry = GetRegistry(GetRuntimeState()->context.get());
        for (const auto& original : originals) {
          if (!registry || registry->GetInstalledExtension(original->id()) !=
                               (installing ? nullptr : original.get())) {
            accepted = false;
          }
        }
        std::move(done).Run(accepted);
      }, CurrentGeneration(), kind == "install", std::move(targets), std::move(callback));
  pending.timer.Start(FROM_HERE, base::Seconds(22),
                      base::BindOnce(&ResolveConfirmation, id, false));
}

// Installs one CRX3 archive through Chromium's real CrxInstaller. The file was
// written by the runtime's own Java layer inside its private staging
// directory; this entry point accepts only a real CRX3, the verifier checks
// the RSA proof over the signed header and archive, and the derived id binds
// the completion callback to the extension it may look up.
std::string JNI_ExtensionRuntimeService_NativeInstallCrx(
    JNIEnv* env,
    const std::string& path,
    const std::string& session) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  RuntimeState* state = GetRuntimeState();
  if (!state->context) {
    return ErrorJson("extension runtime is not started");
  }
  if (!RuntimeReady(state->context.get())) {
    return ErrorJson("extension system is not ready");
  }
  if (state->install_in_progress) {
    return ErrorJson("another install is still in progress");
  }
  base::FilePath file = base::FilePath::FromUTF8Unsafe(path);
  if (!base::PathExists(file) || base::DirectoryExists(file)) {
    return ErrorJson("install path is not a CRX file: " + path);
  }
  std::string expected_id = ReadCrx3ExtensionId(file);
  if (expected_id.empty()) {
    return ErrorJson("install file is not a CRX3 with a signed extension id: " +
                     path);
  }

  const int operation_id = state->next_operation_id++;
  const uint64_t generation = CurrentGeneration();
  state->install_in_progress = true;
  LOG(INFO) << "Chromorph runtime installing CRX3 " << path
            << " expected_id=" << expected_id;

  // Off-store install is the same trust level as the unpacked install this
  // runtime already supports: the caller supplied a local file. The verifier
  // format stays CRX3, so the signature over the embedded key is mandatory;
  // no webstore publisher-key check is bypassed.
  scoped_refptr<extensions::CrxInstaller> installer;
  if (session.empty()) {
    // Only the separately authorized acceptance driver has this route.
    installer = extensions::CrxInstaller::CreateSilent(state->context.get());
  } else {
    installer = extensions::CrxInstaller::Create(
        state->context.get(), std::make_unique<HostInstallPrompt>(session));
    installer->set_was_triggered_by_user_download();
    installer->set_expected_id(expected_id);
  }
  installer->set_off_store_install_allow_reason(
      extensions::CrxInstaller::OffStoreInstallAllowedFromSettingsPage);
  installer->AddInstallerCallback(base::BindOnce(
      [](uint64_t generation, int operation_id, std::string expected_id,
         base::FilePath path,
         const std::optional<extensions::CrxInstallError>& error) {
        // CrxInstaller completes through tasks posted to the UI thread; a
        // completion from before Stop/Start must not mutate the new profile's
        // install flag or result table.
        if (!IsCurrentGeneration(generation)) {
          LOG(INFO) << "Chromorph runtime drops stale CRX3 install completion"
                       " for "
                    << expected_id;
          return;
        }
        RuntimeState* owner = GetRuntimeState();
        owner->install_in_progress = false;
        base::DictValue result;
        result.Set("operation_id", operation_id);
        result.Set("method", "engine.extension.install");
        result.Set("format", "crx");
        result.Set("path", path.AsUTF8Unsafe());
        result.Set("expected_id", expected_id);
        if (error) {
          result.Set("state", "failed");
          result.Set("ok", false);
          const extensions::CrxInstallErrorType error_type = error->type();
          result.Set("error_type", static_cast<int>(error_type));
          // CrxInstallError::detail() is only valid for non-sandbox errors;
          // an unpacker failure (which is what a bad CRX signature produces)
          // carries its reason in sandbox_failure_detail() instead. Reading
          // detail() here would DCHECK-crash a dcheck build and silently
          // report NONE in release, losing the real verification reason.
          if (error_type ==
              extensions::CrxInstallErrorType::SANDBOXED_UNPACKER_FAILURE) {
            result.Set(
                "sandbox_failure_detail",
                static_cast<int>(error->sandbox_failure_detail()));
          } else {
            result.Set("error_detail", static_cast<int>(error->detail()));
          }
          result.Set("detail", base::UTF16ToUTF8(error->message()));
          LOG(WARNING) << "Chromorph runtime CRX3 install failed for "
                       << expected_id << ": "
                       << base::UTF16ToUTF8(error->message());
        } else {
          const extensions::Extension* extension = nullptr;
          if (owner->context) {
            if (extensions::ExtensionRegistry* registry =
                    GetRegistry(owner->context.get())) {
              extension = registry->GetInstalledExtension(expected_id);
            }
          }
          result.Set("state", extension ? "done" : "failed");
          result.Set("ok", extension != nullptr);
          if (extension) {
            result.Set("id", extension->id());
            result.Set("name", extension->name());
            result.Set("version", extension->VersionString());
            PinInstalledExtensionIfDefault(owner->context.get(), extension);
            LOG(INFO) << "Chromorph runtime CRX3 install done id="
                      << extension->id()
                      << " version=" << extension->VersionString();
            // Finish the operation only after the INTERNAL install record
            // reaches disk, so "installed" also means "survives a restart".
            RecordOperationResultAfterPrefsFlush(generation, operation_id,
                                                std::move(result));
            return;
          }
          result.Set("detail",
                     "CRX3 verified but the registry has no extension " +
                         expected_id);
        }
        RecordOperationResultAfterPrefsFlush(generation, operation_id,
                                            std::move(result));
      },
      generation, operation_id, expected_id, file));
  const auto* installed = GetRegistry(state->context.get())->GetInstalledExtension(expected_id);
  if (!session.empty() && installed) {
    // Chromium treats a settings-page update as already requested by the
    // user. Bind that decision to the current installed instance first.
    // The header only selects the candidate. CrxInstaller verifies its proof,
    // blocks downgrades and handles increased permissions via ConfirmReEnable.
    auto start = base::BindOnce(
        [](uint64_t gen, int operation, scoped_refptr<extensions::CrxInstaller> crx,
           base::FilePath source, bool allowed) {
          if (!IsCurrentGeneration(gen)) return;
          if (allowed) {
            crx->InstallCrx(source);
            return;
          }
          GetRuntimeState()->install_in_progress = false;
          base::DictValue result;
          result.Set("ok", false);
          result.Set("state", "failed");
          result.Set("detail", "Update declined or unavailable");
          RecordOperationResultAfterPrefsFlush(gen, operation, std::move(result));
        }, generation, operation_id, installer, file);
    if (installed->location() != extensions::mojom::ManifestLocation::kInternal) {
      std::move(start).Run(false);
    } else {
      RequestExtensionConfirmation(state->context.get(), session, "update",
                                   {installed}, std::move(start));
    }
  } else {
    installer->InstallCrx(file);
  }

  base::DictValue dict;
  dict.Set("ok", true);
  dict.Set("state", "pending");
  dict.Set("accepted", true);
  dict.Set("operation_id", operation_id);
  dict.Set("format", "crx");
  dict.Set("expected_id", expected_id);
  dict.Set("path", path);
  return StatusJson(std::move(dict));
}

std::string JNI_ExtensionRuntimeService_NativeUninstall(
    JNIEnv* env,
    const std::string& id) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  RuntimeState* state = GetRuntimeState();
  if (!state->context) {
    return ErrorJson("extension runtime is not started");
  }
  extensions::ExtensionRegistry* registry = GetRegistry(state->context.get());
  if (!registry) {
    return ErrorJson("no extension registry exists for the runtime context");
  }
  extensions::ExtensionSet installed = registry->GenerateInstalledExtensionsSet();
  const extensions::Extension* extension = installed.GetByID(id);
  if (!extension) {
    base::DictValue dict;
    dict.Set("ok", false);
    dict.Set("code", "NOT_FOUND");
    dict.Set("id", id);
    dict.Set("detail", "no installed extension has id " + id);
    return StatusJson(std::move(dict));
  }
  base::FilePath install_path = extension->path();
  extensions::ExtensionRegistrar* registrar =
      extensions::ExtensionRegistrar::Get(state->context.get());
  if (!registrar) {
    return ErrorJson("no extension registrar exists for the runtime context");
  }
  std::u16string error;
  bool ok = registrar->UninstallExtension(
      id, extensions::UNINSTALL_REASON_USER_INITIATED, &error,
      base::NullCallback());
  std::string detail = ok ? "" : base::UTF16ToUTF8(error);
  if (ok && IsStagingInstallPath(install_path)) {
    // Drop the persisted record first: a stale entry must never resurrect the
    // extension at the next start. The files are this runtime's staging copy,
    // so removing them is part of the uninstall.
    ForgetUnpackedPath(state->context.get(), install_path);
    if (!base::DeletePathRecursively(install_path)) {
      LOG(WARNING) << "Chromorph runtime cannot remove staging directory for "
                   << id;
    }
  }
  if (ok && state->prefs) {
    // A force-stop after uninstall must not leave the pref record behind for
    // the next startup's restore pass to revive.
    state->prefs->CommitPendingWrite();
  }
  return ManagementResultJson(state->context.get(), ok, detail, id);
}

std::string JNI_ExtensionRuntimeService_NativeSetEnabled(
    JNIEnv* env,
    const std::string& id,
    bool enabled) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  RuntimeState* state = GetRuntimeState();
  if (!state->context) {
    return ErrorJson("extension runtime is not started");
  }
  extensions::ExtensionRegistry* registry = GetRegistry(state->context.get());
  if (!registry) {
    return ErrorJson("no extension registry exists for the runtime context");
  }
  if (!registry->GenerateInstalledExtensionsSet().GetByID(id)) {
    base::DictValue dict;
    dict.Set("ok", false);
    dict.Set("code", "NOT_FOUND");
    dict.Set("id", id);
    dict.Set("detail", "no installed extension has id " + id);
    return StatusJson(std::move(dict));
  }
  extensions::ExtensionRegistrar* registrar =
      extensions::ExtensionRegistrar::Get(state->context.get());
  if (!registrar) {
    return ErrorJson("no extension registrar exists for the runtime context");
  }
  if (enabled) {
    if (extensions::ExtensionPrefs::Get(state->context.get())
            ->DidExtensionEscalatePermissions(id)) {
      return ErrorJson("permission increase requires a management page prompt");
    }
    registrar->EnableExtension(id);
  } else {
    registrar->DisableExtension(
        id, {extensions::disable_reason::DISABLE_USER_ACTION});
  }
  bool now_enabled = registry->enabled_extensions().Contains(id);
  bool ok = now_enabled == enabled;
  std::string detail =
      ok ? "" : (enabled ? "extension did not become enabled"
                         : "extension did not become disabled");
  if (ok && state->prefs) {
    // Disable reasons are persisted by the registrar; force the write so a
    // restart cannot silently re-enable an extension the user just disabled.
    state->prefs->CommitPendingWrite();
  }
  return ManagementResultJson(state->context.get(), ok, detail, id);
}

std::string JNI_ExtensionRuntimeService_NativeReload(
    JNIEnv* env,
    const std::string& id) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  RuntimeState* state = GetRuntimeState();
  if (!state->context) {
    return ErrorJson("extension runtime is not started");
  }
  extensions::ExtensionRegistry* registry = GetRegistry(state->context.get());
  if (!registry) {
    return ErrorJson("no extension registry exists for the runtime context");
  }
  if (!registry->GenerateInstalledExtensionsSet().GetByID(id)) {
    base::DictValue dict;
    dict.Set("ok", false);
    dict.Set("code", "NOT_FOUND");
    dict.Set("id", id);
    dict.Set("detail", "no installed extension has id " + id);
    return StatusJson(std::move(dict));
  }
  extensions::ExtensionRegistrar* registrar =
      extensions::ExtensionRegistrar::Get(state->context.get());
  if (!registrar) {
    return ErrorJson("no extension registrar exists for the runtime context");
  }
  // Reload is asynchronous: the registrar unloads and re-adds the extension
  // from its recorded path. Answer "accepted" and let the caller re-read the
  // registry; a follow-up get shows the reloaded instance.
  registrar->ReloadExtension(id);
  return ManagementResultJson(state->context.get(), true, "", id);
}

std::string JNI_ExtensionRuntimeService_NativeStorage(
    JNIEnv* env,
    const std::string& request) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  RuntimeState* state = GetRuntimeState();
  if (!state->context) {
    return ErrorJson("extension runtime is not started");
  }
  extensions::ExtensionRegistry* registry = GetRegistry(state->context.get());
  if (!registry) {
    return ErrorJson("no extension registry exists for the runtime context");
  }
  std::string parse_error;
  std::optional<base::DictValue> parsed = ParseRequest(request, &parse_error);
  if (!parsed) {
    return ErrorJson("storage " + parse_error);
  }
  const base::DictValue& req = *parsed;
  const std::string* op = req.FindString("op");
  const std::string* id = req.FindString("id");
  if (!op || !id) {
    return ErrorJson("storage request needs op and id");
  }
  if (state->storage_in_progress) {
    return ErrorJson("another storage operation is in progress");
  }
  const extensions::Extension* extension =
      registry->GenerateInstalledExtensionsSet().GetByID(*id);
  if (!extension) {
    base::DictValue dict;
    dict.Set("ok", false);
    dict.Set("code", "NOT_FOUND");
    dict.Set("id", *id);
    dict.Set("detail", "no installed extension has id " + *id);
    return StatusJson(std::move(dict));
  }
  // The real upstream storage service: the same StorageFrontend and
  // per-profile ValueStore (<profile>/Local Extension Settings/<id>) that
  // chrome.storage.local uses inside the runtime. No state is kept here.
  auto* frontend = extensions::StorageFrontend::Get(state->context.get());
  if (!frontend) {
    return ErrorJson("no storage frontend exists for the runtime context");
  }
  const std::string operation = *op;
  const std::string extension_id = *id;
  if (operation != "get" && operation != "set" && operation != "remove" &&
      operation != "keys") {
    return ErrorJson("unknown storage op: " + operation);
  }

  std::optional<std::vector<std::string>> keys;
  if (const base::ListValue* list = req.FindList("keys")) {
    std::vector<std::string> parsed_keys;
    for (const base::Value& item : *list) {
      if (!item.is_string()) {
        return ErrorJson("storage 'keys' must contain strings");
      }
      parsed_keys.push_back(item.GetString());
    }
    keys = std::move(parsed_keys);
  }
  const base::DictValue* values = nullptr;
  if (operation == "set") {
    values = req.FindDict("values");
    if (!values) {
      return ErrorJson("storage set needs a 'values' object");
    }
  }
  if (operation == "remove" && !keys) {
    return ErrorJson("storage remove needs a 'keys' array");
  }

  scoped_refptr<const extensions::Extension> extension_ref =
      base::WrapRefCounted(extension);
  // `storage_in_progress` already guarantees a single storage operation, but
  // the id still binds this waiter to this completion: a stale slot from an
  // earlier request cannot satisfy it.
  const int operation_id = state->next_operation_id++;
  state->storage_in_progress = true;

  if (operation == "get") {
    frontend->GetValues(
        extension_ref, extensions::StorageAreaNamespace::kLocal,
        std::move(keys),
        base::BindOnce(&OnStorageGetFinished, operation_id, extension_id));
  } else if (operation == "keys") {
    frontend->GetKeys(
        extension_ref, extensions::StorageAreaNamespace::kLocal,
        base::BindOnce(&OnStorageKeysFinished, operation_id, extension_id));
  } else if (operation == "set") {
    frontend->Set(
        extension_ref, extensions::StorageAreaNamespace::kLocal,
        values->Clone(),
        base::BindOnce(&OnStorageWriteFinished, operation_id, operation,
                       extension_id));
  } else {
    frontend->Remove(
        extension_ref, extensions::StorageAreaNamespace::kLocal,
        std::move(*keys),
        base::BindOnce(&OnStorageWriteFinished, operation_id, operation,
                       extension_id));
  }

  base::DictValue accepted;
  accepted.Set("ok", true);
  accepted.Set("state", "pending");
  accepted.Set("accepted", true);
  accepted.Set("operation_id", operation_id);
  accepted.Set("op", operation);
  accepted.Set("id", extension_id);
  return StatusJson(std::move(accepted));
}

std::string JNI_ExtensionRuntimeService_NativeAction(
    JNIEnv* env,
    const std::string& request) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  RuntimeState* state = GetRuntimeState();
  if (!state->context) {
    return ErrorJson("extension runtime is not started");
  }
  extensions::ExtensionRegistry* registry = GetRegistry(state->context.get());
  if (!registry) {
    return ErrorJson("no extension registry exists for the runtime context");
  }
  std::string parse_error;
  std::optional<base::DictValue> parsed = ParseRequest(request, &parse_error);
  if (!parsed) {
    return ErrorJson("action " + parse_error);
  }
  const base::DictValue& req = *parsed;
  const std::string* op = req.FindString("op");
  const std::string* id = req.FindString("id");
  if (!op || !id) {
    return ErrorJson("action request needs op and id");
  }
  const extensions::Extension* extension = registry->GetInstalledExtension(*id);
  if (!extension) {
    base::DictValue dict;
    dict.Set("ok", false);
    dict.Set("code", "NOT_FOUND");
    dict.Set("id", *id);
    dict.Set("detail", "no installed extension has id " + *id);
    return StatusJson(std::move(dict));
  }
  auto* manager =
      extensions::ExtensionActionManager::Get(state->context.get());
  if (!manager) {
    return ErrorJson("no extension action manager exists for the runtime");
  }
  // The real upstream ExtensionAction parsed from the manifest (action,
  // browser_action or page_action); its default-tab state is what a toolbar
  // would read.
  extensions::ExtensionAction* action = manager->GetExtensionAction(*extension);
  if (!action) {
    base::DictValue dict;
    dict.Set("ok", false);
    dict.Set("code", "NOT_FOUND");
    dict.Set("id", *id);
    dict.Set("detail", "extension " + *id + " has no manifest action");
    return StatusJson(std::move(dict));
  }
  if (*op == "get") {
    const int tab = extensions::ExtensionAction::kDefaultTabId;
    const bool has_popup = action->HasPopup(tab);
    base::DictValue action_state;
    action_state.Set("type", ActionTypeName(action->action_type()));
    action_state.Set("visible", action->GetIsVisible(tab));
    action_state.Set("title", action->GetTitle(tab));
    action_state.Set("has_popup", has_popup);
    if (has_popup) {
      action_state.Set("popup_url", action->GetPopupUrl(tab).spec());
    }
    // The toolbar reads the same composite text the upstream icon source
    // paints: explicit badge text wins, otherwise the DNR matched count.
    action_state.Set("badge_text", action->GetDisplayBadgeText(tab));
    action_state.Set("badge_background_color",
                     static_cast<int>(action->GetBadgeBackgroundColor(tab)));
    action_state.Set("has_badge_background_color",
                     action->HasBadgeBackgroundColor(tab));
    action_state.Set("badge_text_color",
                     static_cast<int>(action->GetBadgeTextColor(tab)));
    action_state.Set("has_badge_text_color",
                     action->HasBadgeTextColor(tab));

    // ExtensionActionManager loads the manifest icon through IconImage; the
    // factory returns the same image the upstream toolbar would use. The icon
    // may still be empty on the first call while IconImage loads, so callers
    // retry instead of substituting a local asset.
    extensions::ExtensionActionIconFactory icon_factory(extension, action,
                                                        nullptr);
    const gfx::Image icon = icon_factory.GetIcon(tab);
    if (!icon.IsEmpty()) {
      std::optional<std::vector<uint8_t>> png =
          gfx::PNGCodec::EncodeBGRASkBitmap(icon.AsBitmap(),
                                            /*discard_transparency=*/false);
      if (png) {
        action_state.Set("icon_png_base64", base::Base64Encode(*png));
        action_state.Set("icon_width", icon.Width());
        action_state.Set("icon_height", icon.Height());
      }
    }

    base::DictValue dict;
    dict.Set("ok", true);
    dict.Set("id", *id);
    dict.Set("action", std::move(action_state));
    return StatusJson(std::move(dict));
  }
  if (*op == "click") {
    // The runtime profile has no browser window of its own, so this click has
    // no tab attached. Upstream always passes a tabs.Tab as the single
    // argument of action.onClicked; with no tab there is no honest object to
    // pass, so the event is dispatched with no arguments and listeners see
    // `undefined`. Everything else is the real upstream path.
    return DispatchExtensionEventJson(
        state->context.get(), *extension, "action.onClicked", base::ListValue(),
        extensions::events::ACTION_ON_CLICKED);
  }
  return ErrorJson("unknown action op: " + *op);
}

// The upstream extensions menu view model, computed from the runtime's real
// registry/permissions/action objects. See chromorph_extensions_menu.h for the
// WebContents adaptations.
std::string JNI_ExtensionRuntimeService_NativeExtensionMenu(
    JNIEnv* env,
    const std::string& request) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  RuntimeState* state = GetRuntimeState();
  if (!state->context) {
    return ErrorJson("extension runtime is not started");
  }
  return ::chromorph::HandleExtensionsMenuRequest(
      state->context.get(), state->menu_state.get(), request);
}

std::string JNI_ExtensionRuntimeService_NativeDispatchEvent(
    JNIEnv* env,
    const std::string& request) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  RuntimeState* state = GetRuntimeState();
  if (!state->context) {
    return ErrorJson("extension runtime is not started");
  }
  extensions::ExtensionRegistry* registry = GetRegistry(state->context.get());
  if (!registry) {
    return ErrorJson("no extension registry exists for the runtime context");
  }
  std::string parse_error;
  std::optional<base::DictValue> parsed = ParseRequest(request, &parse_error);
  if (!parsed) {
    return ErrorJson("event.dispatch " + parse_error);
  }
  const base::DictValue& req = *parsed;
  const std::string* id = req.FindString("id");
  const std::string* event_name = req.FindString("event");
  if (!id || !event_name) {
    return ErrorJson("event.dispatch request needs id and event");
  }
  if (!IsValidExtensionEventName(*event_name)) {
    return ErrorJson("invalid extension event name: " + *event_name);
  }
  const extensions::Extension* extension = registry->GetInstalledExtension(*id);
  if (!extension) {
    base::DictValue dict;
    dict.Set("ok", false);
    dict.Set("code", "NOT_FOUND");
    dict.Set("id", *id);
    dict.Set("detail", "no installed extension has id " + *id);
    return StatusJson(std::move(dict));
  }
  base::ListValue args;
  if (const base::ListValue* list = req.FindList("args")) {
    args = list->Clone();
  }
  return DispatchExtensionEventJson(state->context.get(), *extension,
                                    *event_name, std::move(args),
                                    extensions::events::UNKNOWN);
}

std::string JNI_ExtensionRuntimeService_NativeBroadcastEvent(
    JNIEnv* env,
    const std::string& request) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  RuntimeState* state = GetRuntimeState();
  if (!state->context) {
    return ErrorJson("extension runtime is not started");
  }
  extensions::ExtensionRegistry* registry = GetRegistry(state->context.get());
  if (!registry) {
    return ErrorJson("no extension registry exists for the runtime context");
  }
  auto* router = extensions::EventRouter::Get(state->context.get());
  if (!router) {
    return ErrorJson("no event router exists for the runtime context");
  }
  std::string parse_error;
  std::optional<base::DictValue> parsed = ParseRequest(request, &parse_error);
  if (!parsed) {
    return ErrorJson("event.broadcast " + parse_error);
  }
  const base::DictValue& req = *parsed;
  const std::string* event_name = req.FindString("event");
  if (!event_name || !IsValidExtensionEventName(*event_name)) {
    return ErrorJson("event.broadcast needs a valid event name");
  }
  base::ListValue args;
  if (const base::ListValue* list = req.FindList("args")) {
    args = list->Clone();
  }
  // The host observed a real Chrome event and hands it to the runtime.
  // Fan-out is per listener, exactly like EventRouter's own dispatch:
  // disabled extensions are skipped, and only extensions whose API surface
  // registered a listener for this event are woken.
  base::ListValue delivered;
  base::ListValue skipped;
  for (const auto& extension : registry->GenerateInstalledExtensionsSet()) {
    if (!registry->enabled_extensions().Contains(extension->id())) {
      skipped.Append(extension->id());
      continue;
    }
    if (!router->ExtensionHasEventListener(extension->id(), *event_name)) {
      continue;
    }
    auto event_args = base::MakeRefCounted<extensions::EventArgs>();
    event_args->data = args.Clone();
    auto event = std::make_unique<extensions::Event>(
        extensions::events::UNKNOWN, *event_name, std::move(event_args),
        state->context.get());
    router->DispatchEventToExtension(extension->id(), std::move(event));
    delivered.Append(extension->id());
  }
  base::DictValue dict;
  dict.Set("ok", true);
  dict.Set("event", *event_name);
  dict.Set("delivered", std::move(delivered));
  dict.Set("skipped", std::move(skipped));
  return StatusJson(std::move(dict));
}

std::string JNI_ExtensionRuntimeService_NativeContentExchange(
    JNIEnv* env, const std::string& request) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  RuntimeState* state = GetRuntimeState();
  std::string error;
  auto parsed = ParseRequest(request, &error);
  if (!state->context || !parsed) {
    return ErrorJson("Content channel is unavailable");
  }
  return StatusJson(::chromorph::ExchangeContent(state->context.get(), *parsed));
}

std::string JNI_ExtensionRuntimeService_NativeRuntimeMessage(
    JNIEnv* env,
    const std::string& request) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  RuntimeState* state = GetRuntimeState();
  if (!state->context) {
    return ErrorJson("extension runtime is not started");
  }
  extensions::ExtensionRegistry* registry = GetRegistry(state->context.get());
  if (!registry) {
    return ErrorJson("no extension registry exists for the runtime context");
  }
  std::string parse_error;
  std::optional<base::DictValue> parsed = ParseRequest(request, &parse_error);
  if (!parsed) {
    return ErrorJson("runtime.message " + parse_error);
  }
  const base::DictValue& req = *parsed;
  const std::string* id = req.FindString("id");
  if (!id) {
    return ErrorJson("runtime.message request needs id");
  }
  const std::string* action = req.FindString("action");
  const std::string op = action ? *action : "send";

  // Polling leg: the send transaction returned a request id and recorded the
  // port state; this reads it without running a nested message loop.
  if (op == "result" || op == "cancel") {
    const std::string* request_id = req.FindString("request_id");
    if (!request_id) {
      return ErrorJson("runtime.message result needs request_id");
    }
    extensions::MessageService* service =
        extensions::MessageService::Get(state->context.get());
    std::shared_ptr<EngineNativeMessagePort::State> port_state;
    std::vector<extensions::PortId> expired;
    std::optional<extensions::PortId> cancelled_port;
    bool done = false;
    bool ok = false;
    bool timed_out = false;
    std::string response;
    std::string error;
    {
      base::AutoLock guard(g_pending_messages_lock);
      expired = PrunePendingMessagesLocked();
      auto it = g_pending_messages.find(*request_id);
      if (it != g_pending_messages.end()) {
        port_state = it->second.state;
        {
          base::AutoLock state_guard(port_state->lock);
          if (!port_state->done && op == "cancel") {
            port_state->done = true;
            port_state->ok = false;
            port_state->error = "cancelled by the caller";
            cancelled_port = it->second.port_id;
          }
          done = port_state->done;
          ok = port_state->ok;
          timed_out = port_state->timed_out;
          response = port_state->response;
          error = port_state->error;
        }
        if (done) {
          g_pending_messages.erase(it);
        }
      }
    }
    // Close abandoned channels only after both locks are released:
    // CloseChannel dispatches back into EngineNativeMessagePort, which takes
    // the state lock.
    ClosePendingChannels(service, expired,
                         "the external message channel expired");
    if (cancelled_port) {
      ClosePendingChannels(service, {*cancelled_port},
                           "cancelled by the caller");
    }
    if (!port_state) {
      base::DictValue dict;
      dict.Set("ok", false);
      dict.Set("code", "UNKNOWN_REQUEST");
      dict.Set("id", *id);
      dict.Set("request_id", *request_id);
      dict.Set("detail", "no pending message has this request id");
      return StatusJson(std::move(dict));
    }
    base::DictValue dict;
    dict.Set("id", *id);
    dict.Set("request_id", *request_id);
    if (!done) {
      dict.Set("ok", true);
      dict.Set("state", "pending");
    } else if (ok) {
      dict.Set("ok", true);
      dict.Set("state", "done");
      dict.Set("delivered", true);
      dict.Set("response_json", response);
      std::optional<base::Value> parsed_response =
          base::JSONReader::Read(response, base::JSON_PARSE_RFC);
      dict.Set("response", parsed_response ? std::move(*parsed_response)
                                           : base::Value(response));
    } else {
      dict.Set("ok", false);
      dict.Set("state", "failed");
      dict.Set("code", timed_out ? "TIMEOUT" : "DISCONNECTED");
      dict.Set("detail", error);
    }
    return StatusJson(std::move(dict));
  }
  if (op != "send") {
    return ErrorJson("unknown runtime.message action: " + op);
  }

  const std::string* message = req.FindString("message");
  if (!message) {
    return ErrorJson("runtime.message send needs message");
  }
  const extensions::Extension* extension =
      registry->enabled_extensions().GetByID(*id);
  if (!extension) {
    base::DictValue dict;
    dict.Set("ok", false);
    dict.Set("code", "NOT_ENABLED");
    dict.Set("id", *id);
    dict.Set("detail", "no enabled extension has id " + *id);
    return StatusJson(std::move(dict));
  }
  extensions::MessageService* service =
      extensions::MessageService::Get(state->context.get());
  if (!service) {
    return ErrorJson("no message service exists for the runtime context");
  }
  int timeout_ms = 8000;
  if (std::optional<int> value = req.FindInt("timeout_ms")) {
    timeout_ms = std::clamp(*value, 1000, 15000);
  }
  auto port_state = std::make_shared<EngineNativeMessagePort::State>();
  const std::string request_id = base::UnguessableToken::Create().ToString();
  const extensions::PortId port_id(base::UnguessableToken::Create(),
                                   /*port_number=*/1, /*is_opener=*/true,
                                   extensions::mojom::SerializationFormat::kJson);
  std::vector<extensions::PortId> evicted;
  {
    base::AutoLock guard(g_pending_messages_lock);
    evicted = PrunePendingMessagesLocked();
    if (g_pending_messages.size() >= kMaxPendingMessages) {
      auto oldest = g_pending_messages.begin();
      for (auto it = g_pending_messages.begin(); it != g_pending_messages.end();
           ++it) {
        if (it->second.state->created < oldest->second.state->created) {
          oldest = it;
        }
      }
      bool oldest_done = false;
      {
        base::AutoLock state_guard(oldest->second.state->lock);
        oldest_done = oldest->second.state->done;
      }
      if (!oldest_done) {
        evicted.push_back(oldest->second.port_id);
      }
      g_pending_messages.erase(oldest);
    }
    g_pending_messages[request_id] = PendingMessage{port_state, port_id};
  }
  ClosePendingChannels(service, evicted,
                       "the external message channel was evicted");
  auto port = std::make_unique<EngineNativeMessagePort>(
      service->GetChannelDelegate(), port_id, port_state);
  // A native-app endpoint is how MessageService expresses a channel whose
  // opener has no render process. The extension sees a real external message
  // channel and can answer; the response is recorded on `port_state`.
  service->OpenChannelToExtension(
      extensions::ChannelEndpoint(state->context.get()), port_id,
      extensions::MessagingEndpoint::ForNativeApp(
          "org.chromorph.extension_runtime"),
      std::move(port), *id, GURL(),
      extensions::mojom::ChannelType::kSendMessage, "cem-host");
  if (!port_state->IsDone()) {
    // The channel may still be waiting for a lazy worker; MessageService
    // queues the payload until the receiver port exists.
    service->PostMessage(port_id,
                         extensions::Message(std::string(*message), false));
    // Enforce the advertised timeout even if the caller disappears without
    // polling or cancelling; the task only acts while this runtime generation
    // is alive and the request is still pending.
    base::SequencedTaskRunner::GetCurrentDefault()->PostDelayedTask(
        FROM_HERE,
        base::BindOnce(&OnPendingMessageTimeout, CurrentGeneration(),
                       request_id, timeout_ms),
        base::Milliseconds(timeout_ms));
  }
  base::DictValue dict;
  dict.Set("ok", true);
  dict.Set("state", "pending");
  dict.Set("accepted", true);
  dict.Set("id", *id);
  dict.Set("request_id", request_id);
  dict.Set("timeout_ms", timeout_ms);
  return StatusJson(std::move(dict));
}

std::string JNI_ExtensionRuntimeService_NativeDnrEvaluate(
    JNIEnv* env,
    const std::string& request) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  RuntimeState* state = GetRuntimeState();
  if (!state->context) {
    return ErrorJson("extension runtime is not started");
  }
  extensions::ExtensionRegistry* registry = GetRegistry(state->context.get());
  if (!registry) {
    return ErrorJson("no extension registry exists for the runtime context");
  }
  std::string parse_error;
  std::optional<base::DictValue> parsed = ParseRequest(request, &parse_error);
  if (!parsed) {
    return ErrorJson("dnr.evaluate " + parse_error);
  }
  const base::DictValue& req = *parsed;
  const std::string* id = req.FindString("id");
  const std::string* url_string = req.FindString("url");
  if (!id || !url_string) {
    return ErrorJson("dnr.evaluate request needs id and url");
  }
  // An install record survives disable. A queued host request must not use
  // a matcher belonging to a disabled extension during ruleset teardown.
  const extensions::Extension* extension =
      registry->enabled_extensions().GetByID(*id);
  if (!extension) {
    base::DictValue dict;
    dict.Set("ok", false);
    dict.Set("code", "NOT_FOUND");
    dict.Set("id", *id);
    dict.Set("detail", "no installed extension has id " + *id);
    return StatusJson(std::move(dict));
  }
  GURL url(*url_string);
  if (!url.is_valid() || !url.SchemeIsHTTPOrHTTPS()) {
    return ErrorJson("dnr.evaluate url must be a valid http(s) URL");
  }
  std::string type_string = "main_frame";
  if (const std::string* value = req.FindString("type")) {
    type_string = *value;
  }
  namespace dnr_api = extensions::api::declarative_net_request;
  dnr_api::ResourceType resource_type = dnr_api::ParseResourceType(type_string);
  if (resource_type == dnr_api::ResourceType::kNone) {
    return ErrorJson("unknown DNR request type: " + type_string);
  }
  std::string method_string = "get";
  if (const std::string* value = req.FindString("method")) {
    method_string = *value;
  }
  dnr_api::RequestMethod request_method =
      dnr_api::ParseRequestMethod(method_string);
  if (request_method == dnr_api::RequestMethod::kNone) {
    return ErrorJson("unknown DNR request method: " + method_string);
  }
  url::Origin initiator;
  std::optional<url::Origin> initiator_for_permissions;
  if (const std::string* value = req.FindString("initiator")) {
    GURL initiator_url(*value);
    if (!initiator_url.is_valid()) {
      return ErrorJson("dnr.evaluate initiator is not a valid URL: " + *value);
    }
    initiator = url::Origin::Create(initiator_url);
    initiator_for_permissions = initiator;
  }
  url::Origin top_origin = initiator;
  if (const std::string* value = req.FindString("top_origin")) {
    GURL top_url(*value);
    if (!top_url.is_valid()) {
      return ErrorJson("dnr.evaluate top_origin is not a valid URL: " + *value);
    }
    top_origin = url::Origin::Create(top_url);
  }
  auto* service =
      extensions::declarative_net_request::RulesMonitorService::Get(
          state->context.get());
  if (!service || !service->ruleset_manager()) {
    return ErrorJson("no DNR rules monitor service exists for the runtime");
  }
  // Static rulesets load asynchronously after an install, so "no matcher yet"
  // is a distinct, retryable state rather than a negative match.
  const extensions::declarative_net_request::CompositeMatcher* matcher =
      service->ruleset_manager()->GetMatcherForExtension(*id);
  if (!matcher) {
    base::DictValue dict;
    dict.Set("ok", false);
    dict.Set("code", "NO_RULESETS");
    dict.Set("id", *id);
    dict.Set("detail", "the extension has no loaded ruleset yet");
    return StatusJson(std::move(dict));
  }
  // Evaluate exactly like the production network path: RulesetManager only
  // matches a ruleset after asking WebRequestPermissions for the extension's
  // real page access, and the upstream testMatchOutcome API feeds the same
  // value to CompositeMatcher::GetAction. The caller's Binder identity does
  // not stand in for the extension's host permission.
  extensions::PermissionHelper* permission_helper =
      extensions::PermissionHelper::Get(state->context.get());
  if (!permission_helper) {
    return ErrorJson("no web request permission helper exists for the runtime");
  }
  const extensions::WebRequestResourceType web_request_type =
      extensions::declarative_net_request::GetWebRequestResourceType(
          resource_type);
  using extensions::PermissionsData;
  PermissionsData::PageAccess page_access =
      WebRequestPermissions::CanExtensionAccessURL(
          permission_helper, *id, url, extension_misc::kUnknownTabId,
          /*crosses_incognito=*/false,
          WebRequestPermissions::HostPermissionsCheck::
              REQUIRE_HOST_PERMISSION_FOR_URL_AND_INITIATOR,
          initiator_for_permissions, web_request_type);

  bool evaluate = true;
  if (matcher->host_permissions_always_required() ==
      extensions::declarative_net_request::HostPermissionsAlwaysRequired::
          kTrue) {
    // Mirror ShouldEvaluateRulesetForRequest: a denied host permission means
    // the ruleset never sees the request at all.
    evaluate = page_access != PermissionsData::PageAccess::kDenied;
  } else {
    // Block/allow rules match without host permission, but policy- or
    // user-blocked initiators still hide the request from extensions.
    PermissionsData::PageAccess visibility =
        WebRequestPermissions::CanExtensionAccessURL(
            permission_helper, *id, url, extension_misc::kUnknownTabId,
            /*crosses_incognito=*/false,
            WebRequestPermissions::HostPermissionsCheck::DO_NOT_CHECK_HOST,
            initiator_for_permissions, web_request_type);
    evaluate = visibility != PermissionsData::PageAccess::kDenied;
  }

  extensions::declarative_net_request::CompositeMatcher::ActionInfo info;
  if (evaluate) {
    extensions::declarative_net_request::RequestParams params(
        url, initiator, top_origin, resource_type, request_method,
        extension_misc::kUnknownTabId, nullptr);
    info = matcher->GetAction(
        params,
        extensions::declarative_net_request::RulesetMatchingStage::
            kOnBeforeRequest,
        page_access);
  }

  base::DictValue dict;
  dict.Set("ok", true);
  dict.Set("id", *id);
  dict.Set("url", url.spec());
  dict.Set("type", type_string);
  dict.Set("method", method_string);
  dict.Set("evaluated", evaluate);
  dict.Set("page_access", page_access == PermissionsData::PageAccess::kAllowed
                              ? "allowed"
                              : (page_access ==
                                         PermissionsData::PageAccess::kWithheld
                                     ? "withheld"
                                     : "denied"));
  dict.Set("matched", info.action.has_value());
  dict.Set("notify_request_withheld", info.notify_request_withheld);
  if (info.action) {
    base::DictValue dnr_action;
    dnr_action.Set("type", RequestActionTypeName(info.action->type));
    dnr_action.Set("rule_id", static_cast<int>(info.action->rule_id));
    dnr_action.Set("ruleset_id", info.action->ruleset_id.value());
    dnr_action.Set("index_priority",
                   static_cast<double>(info.action->index_priority));
    if (info.action->redirect_url) {
      dnr_action.Set("redirect_url", info.action->redirect_url->spec());
    }
    dnr_action.Set("extension_id", info.action->extension_id);
    dict.Set("action", std::move(dnr_action));
  }
  return StatusJson(std::move(dict));
}

// ---------------------------------------------------------------------------
// G7 action popup
// ---------------------------------------------------------------------------
//
// The popup is a real WebContents in this process, navigated to the manifest
// action's popup URL. Java (ExtensionPopupController) installs the real
// ContentView/WindowAndroid delegates; official Chrome only supplies a Surface
// and input events across the authenticated Binder session. No WebView and no
// local HTML mirror are involved.

namespace {

::chromorph::ChromorphPopup* GetPopup(RuntimeState* state,
                                      const std::string& popup_id) {
  auto it = state->popups.find(popup_id);
  return it == state->popups.end() ? nullptr : it->second.get();
}

std::string PopupNotFoundJson(const std::string& popup_id) {
  base::DictValue dict;
  dict.Set("ok", false);
  dict.Set("code", "NOT_FOUND");
  dict.Set("popup_id", popup_id);
  dict.Set("detail", "no popup is open with id " + popup_id);
  return StatusJson(std::move(dict));
}

}  // namespace

std::string JNI_ExtensionRuntimeService_NativePopupCreate(
    JNIEnv* env,
    const std::string& popup_id,
    const std::string& extension_id,
    ui::WindowAndroid* window_android) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  if (popup_id.empty()) {
    return ErrorJson("popup create needs a popup id");
  }
  RuntimeState* state = GetRuntimeState();
  if (!state->context) {
    return ErrorJson("extension runtime is not started");
  }
  if (!window_android) {
    return ErrorJson("popup create needs a WindowAndroid");
  }
  extensions::ExtensionRegistry* registry = GetRegistry(state->context.get());
  if (!registry) {
    return ErrorJson("no extension registry exists for the runtime context");
  }
  // Only an enabled extension can show an action popup; a disabled extension
  // has no live toolbar action.
  const extensions::Extension* extension =
      registry->enabled_extensions().GetByID(extension_id);
  if (!extension) {
    base::DictValue dict;
    dict.Set("ok", false);
    dict.Set("code", "NOT_FOUND");
    dict.Set("id", extension_id);
    dict.Set("detail",
             "extension " + extension_id + " is not installed and enabled");
    return StatusJson(std::move(dict));
  }
  auto* manager =
      extensions::ExtensionActionManager::Get(state->context.get());
  extensions::ExtensionAction* action =
      manager ? manager->GetExtensionAction(*extension) : nullptr;
  if (!action) {
    base::DictValue dict;
    dict.Set("ok", false);
    dict.Set("code", "NOT_FOUND");
    dict.Set("id", extension_id);
    dict.Set("detail", "extension " + extension_id + " has no manifest action");
    return StatusJson(std::move(dict));
  }
  // The URL is the real manifest popup through the same ExtensionAction the
  // toolbar icon reads, never a caller-supplied string.
  const GURL popup_url =
      action->GetPopupUrl(extensions::ExtensionAction::kDefaultTabId);
  if (popup_url.is_empty() ||
      !popup_url.SchemeIs(extensions::kExtensionScheme) ||
      popup_url.host() != extension->id()) {
    base::DictValue dict;
    dict.Set("ok", false);
    dict.Set("code", "NO_POPUP");
    dict.Set("id", extension_id);
    dict.Set("detail", "the manifest action declares no resolvable popup");
    return StatusJson(std::move(dict));
  }
  // A popup id is single-use; recreating it would orphan the previous
  // WebContents if a caller retried after a lost reply.
  state->popups.erase(popup_id);
  auto popup = std::make_unique<::chromorph::ChromorphPopup>(
      state->context.get(), popup_id, extension, popup_url, window_android);
  // As in ExtensionHost, publish the view type before the first navigation.
  // Only this checked action path creates popups. Ticketed documents are tabs.
  extensions::SetViewType(popup->web_contents(),
                          extensions::mojom::ViewType::kExtensionPopup);
  const gfx::Size preferred = popup->preferred_size();
  state->popups.emplace(popup_id, std::move(popup));

  base::DictValue dict;
  dict.Set("ok", true);
  dict.Set("popup_id", popup_id);
  dict.Set("id", extension_id);
  dict.Set("url", popup_url.spec());
  dict.Set("width", preferred.width());
  dict.Set("height", preferred.height());
  return StatusJson(std::move(dict));
}

std::string JNI_ExtensionRuntimeService_NativePopupCreatePage(
    JNIEnv* env,
    const std::string& popup_id,
    ui::WindowAndroid* window_android,
    const std::string& url,
    const std::string& ticket) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  if (popup_id.empty()) {
    return ErrorJson("page create needs a page id");
  }
  RuntimeState* state = GetRuntimeState();
  if (!state->context) {
    return ErrorJson("extension runtime is not started");
  }
  if (!window_android) {
    return ErrorJson("page create needs a WindowAndroid");
  }
  // The management page is a real chrome://extensions WebContents served by
  // ChromorphExtensionsUI (the upstream Thorium page/data source). It shares
  // the popup host: the loader supplies a Surface and forwards input, and the
  // runtime renders it through the same Compositor. Auto-resize stays off
  // because the host window owns the page size.
  //
  // The page's own router reads ?id= / ?activity= / ?options= from the query
  // (extensions.js GetCurrentPage), so the loader opens the upstream details
  // view by deep-linking here instead of drawing a second management UI.
  GURL page_url(url.empty() ? "chrome://extensions/" : url);
  if (!page_url.is_valid() || !page_url.SchemeIs("chrome") ||
      page_url.host() != "extensions") {
    return ErrorJson("page url must be a chrome://extensions/ URL");
  }
  std::unique_ptr<::chromorph::ExtensionDocument> document;
  if (!ticket.empty()) {
    document = ::chromorph::TakeDocument(state->context.get(), ticket);
    if (!document) return ErrorJson("invalid or expired extension document");
    page_url = document->url;
  }
  state->popups.erase(popup_id);
  auto page = std::make_unique<::chromorph::ChromorphPopup>(
      state->context.get(), popup_id, document ? document->owner.get() : nullptr, page_url,
      window_android, /*auto_resize=*/false);
  if (document) ::chromorph::BindDocument(page->web_contents(), *document);
  state->popups.emplace(popup_id, std::move(page));

  base::DictValue dict;
  dict.Set("ok", true);
  dict.Set("popup_id", popup_id);
  dict.Set("url", document ? url : page_url.spec());
  return StatusJson(std::move(dict));
}

content::WebContents* JNI_ExtensionRuntimeService_NativePopupWebContents(
    JNIEnv* env,
    const std::string& popup_id) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  ::chromorph::ChromorphPopup* popup = GetPopup(GetRuntimeState(), popup_id);
  return popup ? popup->web_contents() : nullptr;
}

bool JNI_ExtensionRuntimeService_NativePopupLoad(
    JNIEnv* env,
    const std::string& popup_id) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  ::chromorph::ChromorphPopup* popup = GetPopup(GetRuntimeState(), popup_id);
  if (!popup) {
    return false;
  }
  popup->LoadInitialPage();
  return true;
}

bool JNI_ExtensionRuntimeService_NativePopupNavigatePage(
    JNIEnv* env,
    const std::string& popup_id,
    const std::string& url,
    int64_t entry_id) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  ::chromorph::ChromorphPopup* popup = GetPopup(GetRuntimeState(), popup_id);
  // Only the chrome://extensions page host may be navigated by the host. An
  // action popup keeps the manifest URL chosen by ChromorphPopup::Create.
  if (!popup || !popup->extension_id().empty()) {
    return false;
  }
  GURL page_url(url);
  if (!page_url.is_valid() || !page_url.SchemeIs("chrome") ||
      page_url.host() != "extensions") {
    return false;
  }
  return popup->Navigate(page_url, entry_id);
}

bool JNI_ExtensionRuntimeService_NativePopupReload(
    JNIEnv* env,
    const std::string& popup_id) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  ::chromorph::ChromorphPopup* popup = GetPopup(GetRuntimeState(), popup_id);
  return popup && popup->Reload();
}

bool JNI_ExtensionRuntimeService_NativePopupAttachSurface(
    JNIEnv* env,
    const std::string& popup_id,
    const base::android::JavaRef<jobject>& surface,
    int width,
    int height) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  ::chromorph::ChromorphPopup* popup = GetPopup(GetRuntimeState(), popup_id);
  return popup && popup->AttachSurface(surface, width, height);
}

bool JNI_ExtensionRuntimeService_NativePopupDetachSurface(
    JNIEnv* env,
    const std::string& popup_id) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  ::chromorph::ChromorphPopup* popup = GetPopup(GetRuntimeState(), popup_id);
  if (!popup) {
    return false;
  }
  popup->DetachSurface();
  return true;
}

void JNI_ExtensionRuntimeService_NativePopupResize(
    JNIEnv* env,
    const std::string& popup_id,
    int width,
    int height) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  ::chromorph::ChromorphPopup* popup = GetPopup(GetRuntimeState(), popup_id);
  if (popup) {
    popup->Resize(width, height);
  }
}

std::string JNI_ExtensionRuntimeService_NativePopupState(
    JNIEnv* env,
    const std::string& popup_id) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  ::chromorph::ChromorphPopup* popup = GetPopup(GetRuntimeState(), popup_id);
  if (!popup) {
    return PopupNotFoundJson(popup_id);
  }
  const gfx::Size& preferred = popup->preferred_size();
  base::DictValue dict;
  dict.Set("ok", true);
  dict.Set("popup_id", popup_id);
  dict.Set("id", popup->extension_id());
  dict.Set("url", popup->url().spec());
  dict.Set("loaded", popup->loaded());
  dict.Set("closed", popup->closed());
  // This is structured evidence from the live runtime WebContents.  It is
  // returned through the existing authenticated IPC operation and contains no
  // native pointer, address, or process handle.  The host uses it to
  // distinguish a real extension renderer from a surface-only placeholder.
  const auto& renderer = popup->renderer_evidence();
  dict.Set("renderer_is_extension_view", renderer.is_extension_view);
  dict.Set("renderer_live", renderer.renderer_live);
  dict.Set("renderer_context_matches", renderer.browser_context_matches);
  dict.Set("renderer_process_map_member", renderer.process_map_member);
  dict.Set("renderer_same_origin", renderer.same_origin);
  dict.Set("renderer_verified", renderer.verified);
  dict.Set("renderer_origin", renderer.committed_origin);
  dict.Set("renderer_site_url", renderer.site_url);
  // The page's own document title is the source of truth for the host tab's
  // title; the loader pushes it into the TabImpl native-page navigation entry.
  std::string title;
  if (content::WebContents* contents = popup->web_contents()) {
    title = base::UTF16ToUTF8(contents->GetTitle());
  }
  dict.Set("title", title);
  dict.Set("width", preferred.width());
  dict.Set("height", preferred.height());
  return StatusJson(std::move(dict));
}

void JNI_ExtensionRuntimeService_NativePopupDestroy(
    JNIEnv* env,
    const std::string& popup_id) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  RuntimeState* state = GetRuntimeState();
  state->popups.erase(popup_id);
}

void JNI_ExtensionRuntimeService_NativeHostTabs(JNIEnv* env,
                                               int64_t request_id,
                                               const std::string& result) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  ::chromorph::CompleteTabsQuery(request_id, result);
}

void JNI_ExtensionRuntimeService_NativeStop(JNIEnv* env) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  ResolveConfirmation(CurrentPrompt().id, false);
  RuntimeState* state = GetRuntimeState();
  // A pending prefs-write reply or probe callback from this run must not
  // republish "ready" after the profile has been torn down.
  if (state->probe_timer) {
    state->probe_timer->Stop();
    state->probe_timer.reset();
  }
  InvalidateGeneration();
  ::chromorph::CancelTabsQueries();
  ::chromorph::CloseContentWorlds(state->context.get());
#if defined(CHROMORPH_TEST_DEVTOOLS)
  content::DevToolsAgentHost::StopRemoteDebuggingServer();
#endif
  // Popups own WebContents bound to the profile; they must go before the
  // profile is torn down. Each destructor detaches its compositor surface and
  // removes the WebContents view from its WindowAndroid.
  state->popups.clear();
  state->storage_probe_in_flight = false;
  state->operation_results.clear();
  state->install_in_progress = false;
  state->storage_in_progress = false;
  state->unpacked_restores_in_progress = 0;
  state->restored_extension_ids.clear();
  state->restored_crx_extension_ids.clear();
  {
    base::AutoLock guard(g_pending_messages_lock);
    g_pending_messages.clear();
  }
  state->extension = nullptr;
  state->g4_extension = nullptr;
  state->status_base.clear();
  state->g4_status.clear();
  state->loader.reset();
  state->menu_state.reset();

  // ChromorphBrowserContext owns the ordering of client observer teardown,
  // keyed-service shutdown and removing the profile redirect.
  state->context.reset();
  // The management page must never observe a destroyed PrefService.
  ::chromorph::SetExtensionsUIPrefs(nullptr);
  state->prefs.reset();
  StoreStatus(R"({"ready":false,"stopped":true})");
}

}  // namespace org::chromorph::extension_runtime

DEFINE_JNI(ExtensionRuntimeService)
