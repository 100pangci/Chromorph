// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

#include <algorithm>
#include <vector>

#include "base/feature_list.h"
#include "base/files/file_path.h"
#include "base/files/file_util.h"
#include "base/json/json_writer.h"
#include "base/logging.h"
#include "base/memory/weak_ptr.h"
#include "base/strings/string_split.h"
#include "base/strings/utf_string_conversions.h"
#include "base/values.h"
#include "build/build_config.h"
#include "chrome/browser/profiles/profile.h"
#include "content/public/browser/browser_context.h"
#include "content/public/browser/browser_thread.h"
#include "extensions/browser/disable_reason.h"
#include "extensions/browser/extension_registrar.h"
#include "extensions/browser/extension_registry.h"
#include "extensions/browser/extension_system.h"
#include "extensions/browser/uninstall_reason.h"
#include "extensions/browser/unpacked_installer.h"
#include "extensions/common/extension.h"
#include "extensions/common/extension_features.h"
#include "extensions/common/mojom/manifest.mojom-shared.h"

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
}

std::string ErrorJson(std::string_view detail) {
  base::DictValue dict;
  dict.Set("ok", false);
  dict.Set("detail", detail);
  return ToJson(dict);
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
