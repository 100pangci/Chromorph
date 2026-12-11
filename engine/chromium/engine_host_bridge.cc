// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

#include <algorithm>
#include <memory>
#include <optional>
#include <string>
#include <unordered_map>
#include <utility>
#include <vector>

#include "base/feature_list.h"
#include "base/files/file_path.h"
#include "base/files/file_util.h"
#include "base/json/json_reader.h"
#include "base/json/json_writer.h"
#include "base/logging.h"
#include "base/memory/weak_ptr.h"
#include "base/run_loop.h"
#include "base/strings/string_split.h"
#include "base/synchronization/lock.h"
#include "base/time/time.h"
#include "base/timer/timer.h"
#include "base/unguessable_token.h"
#include "base/strings/string_util.h"
#include "base/strings/utf_string_conversions.h"
#include "base/values.h"
#include "build/build_config.h"
#include "chrome/browser/profiles/profile.h"
#include "chrome/common/pref_names.h"
#include "components/prefs/pref_service.h"
#include "content/public/browser/browser_context.h"
#include "content/public/browser/browser_thread.h"
#include "extensions/browser/api/declarative_net_request/composite_matcher.h"
#include "extensions/browser/api/declarative_net_request/constants.h"
#include "extensions/browser/api/declarative_net_request/request_action.h"
#include "extensions/browser/api/declarative_net_request/request_params.h"
#include "extensions/browser/api/declarative_net_request/rules_monitor_service.h"
#include "extensions/browser/api/declarative_net_request/ruleset_manager.h"
#include "extensions/browser/api/messaging/channel_endpoint.h"
#include "extensions/browser/api/messaging/message_port.h"
#include "extensions/browser/api/messaging/message_service.h"
#include "extensions/browser/api/storage/storage_area_namespace.h"
#include "extensions/browser/api/storage/storage_frontend.h"
#include "extensions/browser/disable_reason.h"
#include "extensions/browser/event_router.h"
#include "extensions/browser/extension_action.h"
#include "extensions/browser/extension_action_manager.h"
#include "extensions/browser/extension_event_histogram_value.h"
#include "extensions/browser/extension_registrar.h"
#include "extensions/browser/extension_registry.h"
#include "extensions/browser/extension_system.h"
#include "extensions/browser/uninstall_reason.h"
#include "extensions/browser/unpacked_installer.h"
#include "extensions/common/api/declarative_net_request.h"
#include "extensions/common/api/extension_action/action_info.h"
#include "extensions/common/api/messaging/message.h"
#include "extensions/common/api/messaging/messaging_endpoint.h"
#include "extensions/common/api/messaging/port_id.h"
#include "extensions/common/constants.h"
#include "extensions/common/event_args.h"
#include "extensions/common/extension.h"
#include "extensions/common/extension_features.h"
#include "extensions/common/mojom/manifest.mojom-shared.h"
#include "extensions/common/permissions/permissions_data.h"
#include "url/gurl.h"
#include "url/origin.h"

// Must come after all headers that specialize FromJniType() / ToJniType().
// EngineHostBridge.java is part of //chrome/android:chrome_jni_headers (one
// jni_zero srcjar per Java compilation; a second one would emit a duplicate
// placeholder GEN_JNI), so its header lands under that target's directory.
#include "chrome/android/chrome_jni_headers/EngineHostBridge_jni.h"

namespace {

// The regular profile created by this app's browser process. UI thread only:
// browser startup sets it and every registry access runs on the same thread.
// Weak because the browser owns the profile; a stale pointer must read as
// "runtime unavailable", not as memory to dereference.
base::WeakPtr<Profile> g_profile;

// Result of the most recent asynchronous management operation, if any.
// UnpackedInstaller completes on a background task runner and reports through
// this dict; Java polls `status` for it. UI thread only, like every other
// field here.
base::DictValue g_last_operation;

// True between UnpackedInstaller::Load and its completion callback. Only one
// unpacked install may hold state at a time (UnpackedInstaller requires one
// Load per instance, and the Java runtime serializes calls anyway).
bool g_install_in_progress = false;

// Unpacked extensions installed through the IPC live in a staging directory
// and Chromium does not restore them on its own: unlike command-line or
// external-pref extensions, no startup provider knows about them. The engine
// therefore keeps its own list of install directories inside the profile and
// reloads them once the extension system is ready. Without this, every
// management call would fail with NOT_FOUND after a process restart even
// though the files are still on disk. UI thread only, like the rest.
constexpr char kUnpackedRecordName[] = "cem-ipc-unpacked.txt";
int g_unpacked_restores_in_progress = 0;

// True between a StorageFrontend call and its callback. StorageFrontend
// serializes work per area; one outstanding request keeps the reported
// last_operation unambiguous for the polling caller.
bool g_storage_in_progress = false;

base::FilePath UnpackedRecordPath(Profile* profile) {
  return profile->GetPath().AppendASCII(kUnpackedRecordName);
}

std::vector<base::FilePath> ReadUnpackedRecord(Profile* profile) {
  std::string text;
  if (!base::ReadFileToString(UnpackedRecordPath(profile), &text)) {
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

void WriteUnpackedRecord(Profile* profile,
                         const std::vector<base::FilePath>& paths) {
  std::string text;
  for (const base::FilePath& path : paths) {
    text += path.AsUTF8Unsafe();
    text += '\n';
  }
  if (!base::WriteFile(UnpackedRecordPath(profile), text)) {
    LOG(ERROR) << "CEM cannot write the unpacked restore record";
  }
}

void RecordUnpackedPath(Profile* profile, const base::FilePath& path) {
  std::vector<base::FilePath> paths = ReadUnpackedRecord(profile);
  if (std::find(paths.begin(), paths.end(), path) == paths.end()) {
    paths.push_back(path);
    WriteUnpackedRecord(profile, paths);
  }
}

void ForgetUnpackedPath(Profile* profile, const base::FilePath& path) {
  std::vector<base::FilePath> paths = ReadUnpackedRecord(profile);
  auto it = std::find(paths.begin(), paths.end(), path);
  if (it != paths.end()) {
    paths.erase(it);
    WriteUnpackedRecord(profile, paths);
  }
}

// Only directories this engine created under its own staging root may be
// removed when an extension is uninstalled. A mis-recorded path must never
// turn uninstall into a recursive delete somewhere else.
bool IsStagingInstallPath(const base::FilePath& path) {
  return path.AsUTF8Unsafe().find("/cem/extension-staging/") !=
         std::string::npos;
}

std::string ToJson(const base::DictValue& dict) {
  return base::WriteJson(dict).value_or(
      R"({"ok":false,"state":"FAILED","reason":"json serialization failed"})");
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

bool IsExtensionEnabled(const extensions::ExtensionRegistry& registry,
                        const extensions::ExtensionId& id) {
  return registry.enabled_extensions().Contains(id);
}

base::DictValue ExtensionToDict(const extensions::ExtensionRegistry& registry,
                                  const extensions::Extension& extension) {
  base::DictValue dict;
  dict.Set("id", extension.id());
  dict.Set("name", extension.name());
  dict.Set("version", extension.VersionString());
  dict.Set("type", TypeToString(extension.GetType()));
  dict.Set("location", LocationToString(extension.location()));
  dict.Set("enabled", IsExtensionEnabled(registry, extension.id()));
  // The granted permission set is what the rendered API surface and the host
  // bridge both have to respect. It is read from PermissionsData rather than
  // from the manifest so a withheld host permission never appears as granted.
  const extensions::PermissionSet& active =
      extension.permissions_data()->active_permissions();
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

// Returns nullopt when no profile is attached or the extension system has not
// been created for it yet.
extensions::ExtensionSystem* GetExtensionSystem() {
  if (!g_profile) {
    return nullptr;
  }
  return extensions::ExtensionSystem::Get(g_profile.get());
}

std::string_view RuntimeStateName(extensions::ExtensionSystem* system) {
  if (!system || !system->extension_service()) {
    return "INITIALIZING";
  }
  return system->is_ready() ? "READY" : "INITIALIZING";
}

void SetCommonRuntimeFields(base::DictValue& dict,
                            extensions::ExtensionSystem* system) {
  Profile* profile = g_profile.get();
  dict.Set("profile_attached", profile != nullptr);
  if (profile) {
    dict.Set("profile", profile->IsOffTheRecord() ? "off_the_record" : "regular");
  }
  bool initialized = system && system->extension_service() != nullptr;
  bool ready = system && system->is_ready();
  dict.Set("extension_system_initialized", initialized);
  dict.Set("extension_system_ready", ready);
#if BUILDFLAG(IS_ANDROID)
  dict.Set("features_android_extension_enabled",
           base::FeatureList::IsEnabled(
               extensions_features::kEnableExtensionsAndroid));
#endif
  if (profile) {
    if (auto* registry = extensions::ExtensionRegistry::Get(profile)) {
      dict.Set("installed_count",
               static_cast<int>(registry->GenerateInstalledExtensionsSet().size()));
      dict.Set("enabled_count",
               static_cast<int>(registry->enabled_extensions().size()));
      dict.Set("disabled_count",
               static_cast<int>(registry->disabled_extensions().size()));
      dict.Set("terminated_count",
               static_cast<int>(registry->terminated_extensions().size()));
      dict.Set("blocked_count",
               static_cast<int>(registry->blocklisted_extensions().size() +
                                registry->blocked_extensions().size()));
    }
  }
  if (!g_last_operation.empty()) {
    dict.Set("last_operation", base::Value(g_last_operation.Clone()));
  }
  dict.Set("operation_in_progress", g_install_in_progress);
  dict.Set("unpacked_restores_in_progress", g_unpacked_restores_in_progress);
  dict.Set("storage_operation_in_progress", g_storage_in_progress);
}

std::string ErrorJson(std::string_view detail) {
  base::DictValue dict;
  dict.Set("ok", false);
  dict.Set("detail", detail);
  return ToJson(dict);
}

// Records the terminal state of one storage request in g_last_operation so
// the Java caller's status polling observes it. UI thread only: every
// StorageFrontend callback is posted back to the UI thread by upstream.
void FinishStorageOperation(const std::string& op,
                            const std::string& id,
                            bool ok,
                            std::optional<base::DictValue> data,
                            std::optional<base::ListValue> keys,
                            const std::optional<std::string>& error) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  base::DictValue dict;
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
  g_last_operation = std::move(dict);
  g_storage_in_progress = false;
}

void OnStorageGetFinished(const std::string& id,
                          extensions::StorageFrontend::GetResult result) {
  std::optional<base::DictValue> data;
  if (result.data) {
    data = std::move(*result.data);
  }
  FinishStorageOperation("get", id, result.status.success, std::move(data),
                         std::nullopt, result.status.error);
}

void OnStorageKeysFinished(const std::string& id,
                           extensions::StorageFrontend::GetKeysResult result) {
  std::optional<base::ListValue> keys;
  if (result.data) {
    keys = std::move(*result.data);
  }
  FinishStorageOperation("keys", id, result.status.success, std::nullopt,
                         std::move(keys), result.status.error);
}

void OnStorageWriteFinished(const std::string& op,
                            const std::string& id,
                            extensions::StorageFrontend::ResultStatus status) {
  FinishStorageOperation(op, id, status.success, std::nullopt, std::nullopt,
                         status.error);
}

extensions::ExtensionRegistry* GetRegistry() {
  Profile* profile = g_profile.get();
  if (!profile) {
    return nullptr;
  }
  return extensions::ExtensionRegistry::Get(profile);
}

// Reports the registry's current view of `id` after a management call. When
// `ok` is false the call itself failed and `detail` explains why; when it is
// true but the extension is absent (uninstall succeeded), only the id is
// echoed.
std::string ManagementResultJson(bool ok,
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
  extensions::ExtensionRegistry* registry = ok ? GetRegistry() : nullptr;
  if (registry) {
    extensions::ExtensionSet installed = registry->GenerateInstalledExtensionsSet();
    const extensions::Extension* extension = installed.GetByID(id);
    if (extension) {
      dict.Set("extension", ExtensionToDict(*registry, *extension));
    } else {
      dict.Set("extension", base::Value());
    }
  }
  extensions::ExtensionSystem* system = GetExtensionSystem();
  SetCommonRuntimeFields(dict, system);
  return ToJson(dict);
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
// service worker if needed); the caller sees whether a listener was known at
// dispatch time so a race with worker startup is observable rather than
// silent.
std::string DispatchExtensionEventJson(
    Profile* profile,
    const extensions::Extension& extension,
    const std::string& event_name,
    base::ListValue args,
    extensions::events::HistogramValue histogram) {
  auto* router = extensions::EventRouter::Get(profile);
  if (!router) {
    base::DictValue dict;
    dict.Set("ok", false);
    dict.Set("code", "UNAVAILABLE");
    dict.Set("detail", "no event router exists for the profile");
    return ToJson(dict);
  }
  const bool listener =
      router->ExtensionHasEventListener(extension.id(), event_name);
  auto event_args = base::MakeRefCounted<extensions::EventArgs>();
  event_args->data = std::move(args);
  auto event = std::make_unique<extensions::Event>(
      histogram, event_name, std::move(event_args), profile);
  router->DispatchEventToExtension(extension.id(), std::move(event));

  base::DictValue dict;
  dict.Set("ok", true);
  dict.Set("id", extension.id());
  dict.Set("event", event_name);
  dict.Set("dispatched", true);
  dict.Set("listener", listener);
  return ToJson(dict);
}

// One end of a real extension message channel hosted by the engine itself.
//
// <p>The engine has no content renderer to act as a message source, but
// `MessageService` accepts a native endpoint: announcing the engine as a
// native messaging application makes the channel external, so the extension's
// worker receives `runtime.onMessageExternal` (the real event and the real
// binding), and `sendResponse` returns through the same upstream channel. The
// opener port below is the native receiver of that response.
//
// The answer is recorded asynchronously. The Android UI message pump does not
// support a nested RunLoop (base::MessagePumpAndroid::Run hits NOTREACHED when
// called re-entrantly), so this side must never wait on a loop: the JNI call
// starts the channel and returns "pending", and the caller polls for the
// recorded answer on later transactions.
class EngineNativeMessagePort : public extensions::MessagePort {
 public:
  struct State {
    base::Lock lock;
    bool done = false;
    bool ok = false;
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
          "structured-clone responses are not supported by the host bridge";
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

// Pending native-channel requests, keyed by the id returned to the caller.
// The port records the answer on whichever task runner MessageService uses;
// a later JNI transaction reads it. A map lock protects the container and each
// State carries its own lock, so neither side blocks the browser UI thread.
base::Lock g_pending_messages_lock;
std::unordered_map<std::string, std::shared_ptr<EngineNativeMessagePort::State>>
    g_pending_messages;
constexpr size_t kMaxPendingMessages = 16;
constexpr base::TimeDelta kPendingMessageTtl = base::Seconds(60);

// Callers hold g_pending_messages_lock.
void PrunePendingMessagesLocked() {
  const base::TimeTicks now = base::TimeTicks::Now();
  for (auto it = g_pending_messages.begin();
       it != g_pending_messages.end();) {
    bool expired = false;
    {
      base::AutoLock guard(it->second->lock);
      expired = !it->second->done &&
                now - it->second->created > kPendingMessageTtl;
    }
    if (expired) {
      it = g_pending_messages.erase(it);
    } else {
      ++it;
    }
  }
}

}  // namespace

// static
std::string JNI_EngineHostBridge_Attach(JNIEnv* env, Profile* profile) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  base::DictValue dict;
  if (!profile) {
    dict.Set("ok", false);
    dict.Set("state", "FAILED");
    dict.Set("reason", "no regular profile was created by browser startup");
    return ToJson(dict);
  }
  g_profile = profile->GetWeakPtr();
  extensions::ExtensionSystem* system = GetExtensionSystem();
  dict.Set("ok", true);
  dict.Set("state", RuntimeStateName(system));
  SetCommonRuntimeFields(dict, system);
  return ToJson(dict);
}

// static
std::string JNI_EngineHostBridge_Status(JNIEnv* env) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  base::DictValue dict;
  extensions::ExtensionSystem* system = GetExtensionSystem();
  dict.Set("ok", true);
  dict.Set("state", RuntimeStateName(system));
  if (!g_profile) {
    dict.Set("reason", "profile is not attached");
  } else if (!system) {
    dict.Set("reason", "no extension system exists for the profile");
  } else if (!system->extension_service()) {
    dict.Set("reason", "extension service is not initialized");
  } else if (!system->is_ready()) {
    dict.Set("reason", "extension system is still loading");
  } else {
    dict.Set("reason", "");
  }
  SetCommonRuntimeFields(dict, system);
  return ToJson(dict);
}

// static
std::string JNI_EngineHostBridge_ListExtensions(JNIEnv* env) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  Profile* profile = g_profile.get();
  if (!profile) {
    return ErrorJson("no profile is attached");
  }
  auto* registry = extensions::ExtensionRegistry::Get(profile);
  if (!registry) {
    return ErrorJson("no extension registry exists for the profile");
  }
  base::ListValue list;
  // GenerateInstalledExtensionsSet is the union of every registry state, so
  // the answer includes disabled and blocked extensions rather than only the
  // ones currently running. The per-row "enabled" flag says which is which.
  for (const auto& extension : registry->GenerateInstalledExtensionsSet()) {
    list.Append(ExtensionToDict(*registry, *extension));
  }
  base::DictValue dict;
  dict.Set("ok", true);
  dict.Set("count", static_cast<int>(list.size()));
  dict.Set("extensions", std::move(list));
  return ToJson(dict);
}

// static
std::string JNI_EngineHostBridge_GetExtension(JNIEnv* env,
                                              const std::string& id) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  Profile* profile = g_profile.get();
  if (!profile) {
    return ErrorJson("no profile is attached");
  }
  auto* registry = extensions::ExtensionRegistry::Get(profile);
  if (!registry) {
    return ErrorJson("no extension registry exists for the profile");
  }
  extensions::ExtensionSet installed = registry->GenerateInstalledExtensionsSet();
  const extensions::Extension* extension = installed.GetByID(id);
  if (!extension) {
    base::DictValue dict;
    dict.Set("ok", false);
    dict.Set("code", "NOT_FOUND");
    dict.Set("detail", "no installed extension has id " + id);
    return ToJson(dict);
  }
  base::DictValue dict;
  dict.Set("ok", true);
  dict.Set("extension", ExtensionToDict(*registry, *extension));
  return ToJson(dict);
}

// static
std::string JNI_EngineHostBridge_InstallUnpacked(JNIEnv* env,
                                                 const std::string& path) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  Profile* profile = g_profile.get();
  if (!profile) {
    return ErrorJson("no profile is attached");
  }
  extensions::ExtensionSystem* system = GetExtensionSystem();
  if (!system || !system->is_ready()) {
    return ErrorJson("extension system is not ready");
  }
  if (g_install_in_progress) {
    return ErrorJson("another unpacked install is still in progress");
  }
  base::FilePath directory = base::FilePath::FromUTF8Unsafe(path);
  if (!base::DirectoryExists(directory)) {
    return ErrorJson("install path is not a directory: " + path);
  }
  if (!base::PathExists(directory.AppendASCII("manifest.json"))) {
    return ErrorJson("install path has no manifest.json: " + path);
  }

  // Upstream treats unpacked installs as a developer-mode operation: without
  // this pref the install completes *disabled* with
  // DISABLE_UNSUPPORTED_DEVELOPER_EXTENSION, which EnableExtension() cannot
  // clear. The engine profile has no UI toggle; this method is reachable only
  // through the authenticated management ACL, so the engine sets the same
  // pref the upstream developer-mode switch sets. It never touches official
  // Chrome's profile.
  if (!profile->GetPrefs()->GetBoolean(prefs::kExtensionsUIDeveloperMode)) {
    profile->GetPrefs()->SetBoolean(prefs::kExtensionsUIDeveloperMode, true);
  }
  // Persist it: a process killed before the scheduled prefs write would
  // otherwise restore the next install disabled.
  profile->GetPrefs()->CommitPendingWrite();

  g_install_in_progress = true;
  g_last_operation = base::DictValue();
  g_last_operation.Set("method", "engine.extension.install");
  g_last_operation.Set("state", "pending");
  g_last_operation.Set("path", path);

  // The real upstream unpacked installer: manifest parsing, permission and
  // preload checks, and ExtensionRegistrar::OnExtensionInstalled all run in
  // Chromium. The completion callback fires on the UI thread after the
  // registry has the extension (or explains why it does not).
  scoped_refptr<extensions::UnpackedInstaller> installer =
      extensions::UnpackedInstaller::Create(profile);
  installer->set_completion_callback(base::BindOnce(
      [](const extensions::Extension* extension, const base::FilePath& path,
         const std::u16string& error) {
        g_install_in_progress = false;
        base::DictValue result;
        result.Set("method", "engine.extension.install");
        result.Set("state", extension ? "done" : "failed");
        result.Set("ok", extension != nullptr);
        result.Set("path", path.AsUTF8Unsafe());
        if (extension) {
          result.Set("id", extension->id());
          result.Set("name", extension->name());
          result.Set("version", extension->VersionString());
          // Persist the source directory only for installs this engine
          // performed, and only after Chromium accepted them. The record is
          // what lets the next process start reload the extension.
          Profile* owner = g_profile.get();
          if (owner && IsStagingInstallPath(path)) {
            RecordUnpackedPath(owner, path);
          }
        } else {
          result.Set("detail", base::UTF16ToUTF8(error));
        }
        g_last_operation = std::move(result);
      }));
  installer->Load(directory);

  base::DictValue dict;
  dict.Set("ok", true);
  dict.Set("state", "pending");
  dict.Set("accepted", true);
  dict.Set("path", path);
  return ToJson(dict);
}

// static
std::string JNI_EngineHostBridge_Uninstall(JNIEnv* env,
                                           const std::string& id) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  Profile* profile = g_profile.get();
  if (!profile) {
    return ErrorJson("no profile is attached");
  }
  extensions::ExtensionRegistry* registry = GetRegistry();
  if (!registry) {
    return ErrorJson("no extension registry exists for the profile");
  }
  extensions::ExtensionSet installed = registry->GenerateInstalledExtensionsSet();
  const extensions::Extension* extension = installed.GetByID(id);
  if (!extension) {
    base::DictValue dict;
    dict.Set("ok", false);
    dict.Set("code", "NOT_FOUND");
    dict.Set("id", id);
    dict.Set("detail", "no installed extension has id " + id);
    return ToJson(dict);
  }
  base::FilePath install_path = extension->path();
  extensions::ExtensionRegistrar* registrar =
      extensions::ExtensionRegistrar::Get(profile);
  if (!registrar) {
    return ErrorJson("no extension registrar exists for the profile");
  }
  std::u16string error;
  bool ok = registrar->UninstallExtension(
      id, extensions::UNINSTALL_REASON_USER_INITIATED, &error,
      base::NullCallback());
  std::string detail = ok ? "" : base::UTF16ToUTF8(error);
  if (ok && IsStagingInstallPath(install_path)) {
    // Drop the persisted record first: a stale entry must never resurrect the
    // extension at the next start. The files themselves are this engine's own
    // staging copy, so removing them is part of the uninstall.
    ForgetUnpackedPath(profile, install_path);
    if (!base::DeletePathRecursively(install_path)) {
      LOG(WARNING) << "CEM cannot remove staging directory for " << id;
    }
  }
  g_last_operation = base::DictValue();
  g_last_operation.Set("method", "engine.extension.uninstall");
  g_last_operation.Set("state", ok ? "done" : "failed");
  g_last_operation.Set("ok", ok);
  g_last_operation.Set("id", id);
  if (!ok) {
    g_last_operation.Set("detail", detail);
  }
  return ManagementResultJson(ok, detail, id);
}

// static
std::string JNI_EngineHostBridge_SetEnabled(JNIEnv* env,
                                            const std::string& id,
                                            bool enabled) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  Profile* profile = g_profile.get();
  if (!profile) {
    return ErrorJson("no profile is attached");
  }
  extensions::ExtensionRegistry* registry = GetRegistry();
  if (!registry) {
    return ErrorJson("no extension registry exists for the profile");
  }
  if (!registry->GenerateInstalledExtensionsSet().GetByID(id)) {
    base::DictValue dict;
    dict.Set("ok", false);
    dict.Set("code", "NOT_FOUND");
    dict.Set("id", id);
    dict.Set("detail", "no installed extension has id " + id);
    return ToJson(dict);
  }
  extensions::ExtensionRegistrar* registrar =
      extensions::ExtensionRegistrar::Get(profile);
  if (!registrar) {
    return ErrorJson("no extension registrar exists for the profile");
  }
  if (enabled) {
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
  g_last_operation = base::DictValue();
  g_last_operation.Set("method", enabled ? "engine.extension.enable"
                                         : "engine.extension.disable");
  g_last_operation.Set("state", ok ? "done" : "failed");
  g_last_operation.Set("ok", ok);
  g_last_operation.Set("id", id);
  if (!ok) {
    g_last_operation.Set("detail", detail);
  }
  return ManagementResultJson(ok, detail, id);
}

// static
std::string JNI_EngineHostBridge_Reload(JNIEnv* env, const std::string& id) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  Profile* profile = g_profile.get();
  if (!profile) {
    return ErrorJson("no profile is attached");
  }
  extensions::ExtensionRegistry* registry = GetRegistry();
  if (!registry) {
    return ErrorJson("no extension registry exists for the profile");
  }
  if (!registry->GenerateInstalledExtensionsSet().GetByID(id)) {
    base::DictValue dict;
    dict.Set("ok", false);
    dict.Set("code", "NOT_FOUND");
    dict.Set("id", id);
    dict.Set("detail", "no installed extension has id " + id);
    return ToJson(dict);
  }
  extensions::ExtensionRegistrar* registrar =
      extensions::ExtensionRegistrar::Get(profile);
  if (!registrar) {
    return ErrorJson("no extension registrar exists for the profile");
  }
  // Reload is asynchronous: the registrar unloads and re-adds the extension
  // from its recorded path. Answer "accepted" and let the caller re-read the
  // registry; a follow-up get will show the reloaded instance.
  registrar->ReloadExtension(id);
  g_last_operation = base::DictValue();
  g_last_operation.Set("method", "engine.extension.reload");
  g_last_operation.Set("state", "accepted");
  g_last_operation.Set("ok", true);
  g_last_operation.Set("id", id);
  return ManagementResultJson(true, "", id);
}

// static
std::string JNI_EngineHostBridge_RestoreUnpacked(JNIEnv* env) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  Profile* profile = g_profile.get();
  if (!profile) {
    return ErrorJson("no profile is attached");
  }
  extensions::ExtensionSystem* system = GetExtensionSystem();
  if (!system || !system->is_ready()) {
    return ErrorJson("extension system is not ready");
  }
  extensions::ExtensionRegistry* registry =
      extensions::ExtensionRegistry::Get(profile);
  if (!registry) {
    return ErrorJson("no extension registry exists for the profile");
  }

  const std::vector<base::FilePath> recorded = ReadUnpackedRecord(profile);
  std::vector<base::FilePath> kept;
  const extensions::ExtensionSet installed =
      registry->GenerateInstalledExtensionsSet();
  int loaded = 0;
  int already_installed = 0;
  int dropped = 0;
  for (const base::FilePath& directory : recorded) {
    if (!base::PathExists(directory.AppendASCII("manifest.json"))) {
      LOG(WARNING) << "CEM drops unpacked record without a manifest: "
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
    ++g_unpacked_restores_in_progress;
    scoped_refptr<extensions::UnpackedInstaller> installer =
        extensions::UnpackedInstaller::Create(profile);
    installer->set_completion_callback(base::BindOnce(
        [](const extensions::Extension* extension, const base::FilePath& path,
           const std::u16string& error) {
          if (g_unpacked_restores_in_progress > 0) {
            --g_unpacked_restores_in_progress;
          }
          if (extension) {
            LOG(INFO) << "CEM restored unpacked extension "
                      << extension->id();
          } else {
            LOG(ERROR) << "CEM cannot restore unpacked extension at "
                       << path.AsUTF8Unsafe() << ": "
                       << base::UTF16ToUTF8(error);
          }
        }));
    installer->Load(directory);
    ++loaded;
  }
  if (kept.size() != recorded.size()) {
    WriteUnpackedRecord(profile, kept);
  }

  base::DictValue dict;
  dict.Set("ok", true);
  dict.Set("loaded", loaded);
  dict.Set("already_installed", already_installed);
  dict.Set("dropped", dropped);
  dict.Set("recorded", static_cast<int>(kept.size()));
  dict.Set("in_progress", g_unpacked_restores_in_progress);
  return ToJson(dict);
}

// static
std::string JNI_EngineHostBridge_Storage(JNIEnv* env,
                                         const std::string& request) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  Profile* profile = g_profile.get();
  if (!profile) {
    return ErrorJson("no profile is attached");
  }
  extensions::ExtensionSystem* system = GetExtensionSystem();
  if (!system || !system->is_ready()) {
    return ErrorJson("extension system is not ready");
  }
  extensions::ExtensionRegistry* registry =
      extensions::ExtensionRegistry::Get(profile);
  if (!registry) {
    return ErrorJson("no extension registry exists for the profile");
  }
  std::optional<base::Value> parsed =
      base::JSONReader::Read(request, base::JSON_PARSE_RFC);
  if (!parsed || !parsed->is_dict()) {
    return ErrorJson("storage request is not a JSON object");
  }
  const base::DictValue& req = parsed->GetDict();
  const std::string* op = req.FindString("op");
  const std::string* id = req.FindString("id");
  if (!op || !id) {
    return ErrorJson("storage request needs op and id");
  }
  if (g_storage_in_progress) {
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
    return ToJson(dict);
  }
  // The real upstream storage service: the same StorageFrontend and
  // per-profile ValueStore (<profile>/Local Extension Settings/<id>) that
  // chrome.storage.local uses inside the engine. No state is kept in this
  // bridge.
  auto* frontend = extensions::StorageFrontend::Get(profile);
  if (!frontend) {
    return ErrorJson("no storage frontend exists for the profile");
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
  g_storage_in_progress = true;
  g_last_operation = base::DictValue();
  g_last_operation.Set("method", "engine.extension.storage");
  g_last_operation.Set("op", operation);
  g_last_operation.Set("id", extension_id);
  g_last_operation.Set("state", "pending");

  if (operation == "get") {
    frontend->GetValues(extension_ref,
                        extensions::StorageAreaNamespace::kLocal,
                        std::move(keys),
                        base::BindOnce(&OnStorageGetFinished, extension_id));
  } else if (operation == "keys") {
    frontend->GetKeys(extension_ref,
                      extensions::StorageAreaNamespace::kLocal,
                      base::BindOnce(&OnStorageKeysFinished, extension_id));
  } else if (operation == "set") {
    frontend->Set(extension_ref, extensions::StorageAreaNamespace::kLocal,
                  values->Clone(),
                  base::BindOnce(&OnStorageWriteFinished, operation,
                                 extension_id));
  } else {
    frontend->Remove(extension_ref,
                     extensions::StorageAreaNamespace::kLocal,
                     std::move(*keys),
                     base::BindOnce(&OnStorageWriteFinished, operation,
                                    extension_id));
  }

  base::DictValue accepted;
  accepted.Set("ok", true);
  accepted.Set("state", "pending");
  accepted.Set("accepted", true);
  accepted.Set("op", operation);
  accepted.Set("id", extension_id);
  return ToJson(accepted);
}

// static
std::string JNI_EngineHostBridge_Action(JNIEnv* env,
                                        const std::string& request) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  Profile* profile = g_profile.get();
  if (!profile) {
    return ErrorJson("no profile is attached");
  }
  extensions::ExtensionRegistry* registry =
      extensions::ExtensionRegistry::Get(profile);
  if (!registry) {
    return ErrorJson("no extension registry exists for the profile");
  }
  std::optional<base::Value> parsed =
      base::JSONReader::Read(request, base::JSON_PARSE_RFC);
  if (!parsed || !parsed->is_dict()) {
    return ErrorJson("action request is not a JSON object");
  }
  const base::DictValue& req = parsed->GetDict();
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
    return ToJson(dict);
  }
  auto* manager = extensions::ExtensionActionManager::Get(profile);
  if (!manager) {
    return ErrorJson("no extension action manager exists for the profile");
  }
  // The real upstream ExtensionAction parsed from the manifest (action,
  // browser_action or page_action). Its default-tab state is exactly what the
  // toolbar code would read.
  extensions::ExtensionAction* action = manager->GetExtensionAction(*extension);
  if (!action) {
    base::DictValue dict;
    dict.Set("ok", false);
    dict.Set("code", "NOT_FOUND");
    dict.Set("id", *id);
    dict.Set("detail", "extension " + *id + " has no manifest action");
    return ToJson(dict);
  }
  if (*op == "get") {
    const int tab = extensions::ExtensionAction::kDefaultTabId;
    const bool has_popup = action->HasPopup(tab);
    base::DictValue state;
    state.Set("type", ActionTypeName(action->action_type()));
    state.Set("visible", action->GetIsVisible(tab));
    state.Set("title", action->GetTitle(tab));
    state.Set("has_popup", has_popup);
    if (has_popup) {
      state.Set("popup_url", action->GetPopupUrl(tab).spec());
    }
    state.Set("badge_text", action->GetExplicitlySetBadgeText(tab));
    base::DictValue dict;
    dict.Set("ok", true);
    dict.Set("id", *id);
    dict.Set("action", std::move(state));
    return ToJson(dict);
  }
  if (*op == "click") {
    // The engine profile has no browser window of its own, so this click has
    // no tab attached. Upstream always passes a tabs.Tab as the single
    // argument of action.onClicked; with no tab there is no honest object to
    // pass, so the event is dispatched with no arguments and listeners see
    // `undefined`. Everything else (event router, lazy worker start, action
    // API listener registry) is the real upstream path.
    return DispatchExtensionEventJson(profile, *extension, "action.onClicked",
                                      base::ListValue(),
                                      extensions::events::ACTION_ON_CLICKED);
  }
  return ErrorJson("unknown action op: " + *op);
}

// static
std::string JNI_EngineHostBridge_DispatchEvent(JNIEnv* env,
                                               const std::string& request) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  Profile* profile = g_profile.get();
  if (!profile) {
    return ErrorJson("no profile is attached");
  }
  extensions::ExtensionRegistry* registry =
      extensions::ExtensionRegistry::Get(profile);
  if (!registry) {
    return ErrorJson("no extension registry exists for the profile");
  }
  std::optional<base::Value> parsed =
      base::JSONReader::Read(request, base::JSON_PARSE_RFC);
  if (!parsed || !parsed->is_dict()) {
    return ErrorJson("event.dispatch request is not a JSON object");
  }
  const base::DictValue& req = parsed->GetDict();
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
    return ToJson(dict);
  }
  base::ListValue args;
  if (const base::ListValue* list = req.FindList("args")) {
    args = list->Clone();
  }
  return DispatchExtensionEventJson(profile, *extension, *event_name,
                                    std::move(args), extensions::events::UNKNOWN);
}

// static
std::string JNI_EngineHostBridge_BroadcastEvent(JNIEnv* env,
                                                const std::string& request) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  Profile* profile = g_profile.get();
  if (!profile) {
    return ErrorJson("no profile is attached");
  }
  extensions::ExtensionRegistry* registry =
      extensions::ExtensionRegistry::Get(profile);
  if (!registry) {
    return ErrorJson("no extension registry exists for the profile");
  }
  auto* router = extensions::EventRouter::Get(profile);
  if (!router) {
    return ErrorJson("no event router exists for the profile");
  }
  std::optional<base::Value> parsed =
      base::JSONReader::Read(request, base::JSON_PARSE_RFC);
  if (!parsed || !parsed->is_dict()) {
    return ErrorJson("event.broadcast request is not a JSON object");
  }
  const base::DictValue& req = parsed->GetDict();
  const std::string* event_name = req.FindString("event");
  if (!event_name || !IsValidExtensionEventName(*event_name)) {
    return ErrorJson("event.broadcast needs a valid event name");
  }
  base::ListValue args;
  if (const base::ListValue* list = req.FindList("args")) {
    args = list->Clone();
  }
  // The host observed a real Chrome event and hands it to the engine. Fan-out
  // is per listener, exactly like EventRouter's own dispatch: disabled
  // extensions are skipped, and only extensions whose rendered API surface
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
        profile);
    router->DispatchEventToExtension(extension->id(), std::move(event));
    delivered.Append(extension->id());
  }
  base::DictValue dict;
  dict.Set("ok", true);
  dict.Set("event", *event_name);
  dict.Set("delivered", std::move(delivered));
  dict.Set("skipped", std::move(skipped));
  return ToJson(dict);
}

// static
std::string JNI_EngineHostBridge_RuntimeMessage(JNIEnv* env,
                                                const std::string& request) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  Profile* profile = g_profile.get();
  if (!profile) {
    return ErrorJson("no profile is attached");
  }
  extensions::ExtensionRegistry* registry =
      extensions::ExtensionRegistry::Get(profile);
  if (!registry) {
    return ErrorJson("no extension registry exists for the profile");
  }
  std::optional<base::Value> parsed =
      base::JSONReader::Read(request, base::JSON_PARSE_RFC);
  if (!parsed || !parsed->is_dict()) {
    return ErrorJson("runtime.message request is not a JSON object");
  }
  const base::DictValue& req = parsed->GetDict();
  const std::string* id = req.FindString("id");
  if (!id) {
    return ErrorJson("runtime.message request needs id");
  }
  const std::string* action = req.FindString("action");
  const std::string op = action ? *action : "send";

  // Polling leg: the send transaction returned a request id and recorded the
  // port state; this reads it without ever running a nested message loop.
  if (op == "result" || op == "cancel") {
    const std::string* request_id = req.FindString("request_id");
    if (!request_id) {
      return ErrorJson("runtime.message result needs request_id");
    }
    base::AutoLock guard(g_pending_messages_lock);
    PrunePendingMessagesLocked();
    auto it = g_pending_messages.find(*request_id);
    if (it == g_pending_messages.end()) {
      base::DictValue dict;
      dict.Set("ok", false);
      dict.Set("code", "UNKNOWN_REQUEST");
      dict.Set("id", *id);
      dict.Set("request_id", *request_id);
      dict.Set("detail", "no pending message has this request id");
      return ToJson(dict);
    }
    std::shared_ptr<EngineNativeMessagePort::State> state = it->second;
    base::AutoLock state_guard(state->lock);
    if (!state->done && op == "cancel") {
      state->done = true;
      state->ok = false;
      state->error = "cancelled by the caller";
    }
    const bool done = state->done;
    const bool ok = state->ok;
    const std::string response = state->response;
    const std::string error = state->error;
    if (done) {
      g_pending_messages.erase(it);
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
      dict.Set("code", "DISCONNECTED");
      dict.Set("detail", error);
    }
    return ToJson(dict);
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
    return ToJson(dict);
  }
  extensions::MessageService* service = extensions::MessageService::Get(profile);
  if (!service) {
    return ErrorJson("no message service exists for the profile");
  }
  int timeout_ms = 8000;
  if (std::optional<int> value = req.FindInt("timeout_ms")) {
    timeout_ms = std::clamp(*value, 1000, 15000);
  }
  auto state = std::make_shared<EngineNativeMessagePort::State>();
  const std::string request_id = base::UnguessableToken::Create().ToString();
  {
    base::AutoLock guard(g_pending_messages_lock);
    PrunePendingMessagesLocked();
    if (g_pending_messages.size() >= kMaxPendingMessages) {
      auto oldest = g_pending_messages.begin();
      for (auto it = g_pending_messages.begin(); it != g_pending_messages.end();
           ++it) {
        if (it->second->created < oldest->second->created) {
          oldest = it;
        }
      }
      g_pending_messages.erase(oldest);
    }
    g_pending_messages[request_id] = state;
  }
  const extensions::PortId port_id(base::UnguessableToken::Create(),
                                   /*port_number=*/1, /*is_opener=*/true,
                                   extensions::mojom::SerializationFormat::kJson);
  auto port = std::make_unique<EngineNativeMessagePort>(
      service->GetChannelDelegate(), port_id, state);
  // A native-app endpoint is how MessageService expresses a channel whose
  // opener has no render process. The extension sees a real external message
  // channel and can answer; the response is recorded on `state` above.
  service->OpenChannelToExtension(
      extensions::ChannelEndpoint(profile), port_id,
      extensions::MessagingEndpoint::ForNativeApp("org.cem.enginehost"),
      std::move(port), *id, GURL(),
      extensions::mojom::ChannelType::kSendMessage, "cem-host");
  if (!state->IsDone()) {
    // The channel may still be waiting for a lazy worker; MessageService
    // queues the payload until the receiver port exists.
    service->PostMessage(port_id,
                         extensions::Message(std::string(*message), false));
  }
  base::DictValue dict;
  dict.Set("ok", true);
  dict.Set("state", "pending");
  dict.Set("accepted", true);
  dict.Set("id", *id);
  dict.Set("request_id", request_id);
  dict.Set("timeout_ms", timeout_ms);
  return ToJson(dict);
}

// static
std::string JNI_EngineHostBridge_DnrEvaluate(JNIEnv* env,
                                             const std::string& request) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  Profile* profile = g_profile.get();
  if (!profile) {
    return ErrorJson("no profile is attached");
  }
  extensions::ExtensionRegistry* registry =
      extensions::ExtensionRegistry::Get(profile);
  if (!registry) {
    return ErrorJson("no extension registry exists for the profile");
  }
  std::optional<base::Value> parsed =
      base::JSONReader::Read(request, base::JSON_PARSE_RFC);
  if (!parsed || !parsed->is_dict()) {
    return ErrorJson("dnr.evaluate request is not a JSON object");
  }
  const base::DictValue& req = parsed->GetDict();
  const std::string* id = req.FindString("id");
  const std::string* url_string = req.FindString("url");
  if (!id || !url_string) {
    return ErrorJson("dnr.evaluate request needs id and url");
  }
  const extensions::Extension* extension = registry->GetInstalledExtension(*id);
  if (!extension) {
    base::DictValue dict;
    dict.Set("ok", false);
    dict.Set("code", "NOT_FOUND");
    dict.Set("id", *id);
    dict.Set("detail", "no installed extension has id " + *id);
    return ToJson(dict);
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
  if (const std::string* value = req.FindString("initiator")) {
    GURL initiator_url(*value);
    if (!initiator_url.is_valid()) {
      return ErrorJson("dnr.evaluate initiator is not a valid URL: " + *value);
    }
    initiator = url::Origin::Create(initiator_url);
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
      extensions::declarative_net_request::RulesMonitorService::Get(profile);
  if (!service || !service->ruleset_manager()) {
    return ErrorJson("no DNR rules monitor service exists for the profile");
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
    return ToJson(dict);
  }
  extensions::declarative_net_request::RequestParams params(
      url, initiator, top_origin, resource_type, request_method,
      extension_misc::kUnknownTabId, nullptr);
  // The caller (an authenticated management client) evaluates the rule as if
  // the extension had access to the request; this is what the network stack
  // does for extension-initiated or host-permitted requests.
  params.has_host_access[*id] = true;
  extensions::declarative_net_request::CompositeMatcher::ActionInfo info =
      matcher->GetAction(
          params,
          extensions::declarative_net_request::RulesetMatchingStage::
              kOnBeforeRequest,
          extensions::PermissionsData::PageAccess::kAllowed);

  base::DictValue dict;
  dict.Set("ok", true);
  dict.Set("id", *id);
  dict.Set("url", url.spec());
  dict.Set("type", type_string);
  dict.Set("method", method_string);
  dict.Set("matched", info.action.has_value());
  dict.Set("notify_request_withheld", info.notify_request_withheld);
  if (info.action) {
    base::DictValue action;
    action.Set("type", RequestActionTypeName(info.action->type));
    action.Set("rule_id", static_cast<int>(info.action->rule_id));
    action.Set("ruleset_id", info.action->ruleset_id.value());
    action.Set("index_priority",
               static_cast<double>(info.action->index_priority));
    if (info.action->redirect_url) {
      action.Set("redirect_url", info.action->redirect_url->spec());
    }
    action.Set("extension_id", info.action->extension_id);
    dict.Set("action", std::move(action));
  }
  return ToJson(dict);
}

// static
void JNI_EngineHostBridge_Shutdown(JNIEnv* env) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  g_profile = nullptr;
  g_last_operation = base::DictValue();
  g_install_in_progress = false;
  g_unpacked_restores_in_progress = 0;
}

// Emits DEFINE_JNI_FOR_EngineHostBridge(), which defines the Muxed_* entry
// points jni_zero's generated registration switch links against. Without this
// call the registrations above are undefined symbols at link time (jni_zero
// multiplexing is on for this build).
DEFINE_JNI(EngineHostBridge)
