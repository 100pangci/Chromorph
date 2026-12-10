// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

#include "base/feature_list.h"
#include "base/json/json_writer.h"
#include "base/logging.h"
#include "base/memory/weak_ptr.h"
#include "base/values.h"
#include "build/build_config.h"
#include "chrome/browser/profiles/profile.h"
#include "content/public/browser/browser_context.h"
#include "content/public/browser/browser_thread.h"
#include "extensions/browser/extension_registry.h"
#include "extensions/browser/extension_system.h"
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
}

std::string ErrorJson(std::string_view detail) {
  base::DictValue dict;
  dict.Set("ok", false);
  dict.Set("detail", detail);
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
void JNI_EngineHostBridge_Shutdown(JNIEnv* env) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  g_profile = nullptr;
}

// Emits DEFINE_JNI_FOR_EngineHostBridge(), which defines the Muxed_* entry
// points jni_zero's generated registration switch links against. Without this
// call the registrations above are undefined symbols at link time (jni_zero
// multiplexing is on for this build).
DEFINE_JNI(EngineHostBridge)
