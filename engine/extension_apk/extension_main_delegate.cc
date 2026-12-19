// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#include "engine/extension_apk/extension_main_delegate.h"

#include <tuple>
#include <utility>

#include "base/android/apk_assets.h"
#include "base/command_line.h"
#include "base/files/file.h"
#include "base/files/memory_mapped_file.h"
#include "base/logging.h"
#include "base/posix/global_descriptors.h"
#include "base/process/current_process.h"
#include "build/build_config.h"
#include "chrome/common/extensions/chrome_extensions_client.h"
#include "components/crash/core/common/crash_key.h"
#include "content/public/browser/browser_main_runner.h"
#include "content/public/common/content_descriptors.h"
#include "content/public/common/content_switches.h"
#if BUILDFLAG(IS_ANDROID)
#include "content/public/browser/android/compositor.h"
#endif
#include "engine/extension_apk/chromorph_content_renderer_client.h"
#include "engine/extension_apk/chromorph_content_utility_client.h"
#include "engine/extension_apk/chromorph_extensions_browser_client.h"
#include "engine/extension_apk/extension_browser_client.h"
#include "engine/extension_apk/extension_content_client.h"
#include "engine/extension_apk/extension_descriptors.h"
#include "extensions/browser/extensions_browser_client.h"
#include "extensions/common/extensions_client.h"
#include "extensions/common/user_scripts_availability.h"
#include "ui/base/resource/resource_bundle.h"
#include "ui/base/ui_base_switches.h"

namespace chromorph {

ExtensionMainDelegate::ExtensionMainDelegate() = default;

ExtensionMainDelegate::~ExtensionMainDelegate() = default;

std::optional<int> ExtensionMainDelegate::BasicStartupComplete() {
#if BUILDFLAG(IS_ANDROID)
  // Mirrors ShellMainDelegate. The browser process has no Activity, but
  // content still consults the Android compositor state during startup.
  if (base::CommandLine::ForCurrentProcess()
          ->GetSwitchValueASCII(switches::kProcessType)
          .empty()) {
    content::Compositor::Initialize();
  }
#endif
  return std::nullopt;
}

void ExtensionMainDelegate::PreSandboxStartup() {
  crash_reporter::InitializeCrashKeys();
  InitializeResourceBundle();
}

std::optional<int> ExtensionMainDelegate::PostEarlyInitialization(
    InvokedIn invoked_in) {
  if (!std::holds_alternative<InvokedInBrowserProcess>(invoked_in)) {
    return std::nullopt;
  }

  // The extensions client must exist before any manifest or permission is
  // parsed; ExtensionsClient::Set() performs one-time global registration.
  extensions_client_ = std::make_unique<extensions::ChromeExtensionsClient>();
  // Mirror ScopedChromeExtensionsClient before providers cache the feature.
  // The native check is scoped to the context and extension, defaulting to
  // denied until UserScriptManager has supplied the user's decision.
  extensions_client_->SetFeatureDelegatedAvailabilityCheckMap(
      extensions::user_scripts_availability::CreateAvailabilityCheckMap());
  extensions::ExtensionsClient::Set(extensions_client_.get());

  extensions_browser_client_ =
      std::make_unique<ChromorphExtensionsBrowserClient>();
  extensions::ExtensionsBrowserClient::Set(extensions_browser_client_.get());
  extensions_browser_client_->Init();

  return std::nullopt;
}

std::variant<int, content::MainFunctionParams>
ExtensionMainDelegate::RunProcess(
    const std::string& process_type,
    content::MainFunctionParams main_function_params) {
  // For non-browser processes, let the caller run the default main loop.
  if (!process_type.empty()) {
    return std::move(main_function_params);
  }

  base::CurrentProcess::GetInstance().SetProcessType(
      base::CurrentProcessType::PROCESS_BROWSER);

  // Android browser startup is driven by the Java Looper. Create and leak the
  // BrowserMainRunner; its message loop keeps being pumped by the platform.
  std::unique_ptr<content::BrowserMainRunner> main_runner =
      content::BrowserMainRunner::Create();
  int initialize_exit_code =
      main_runner->Initialize(std::move(main_function_params));
  DCHECK_LT(initialize_exit_code, 0)
      << "BrowserMainRunner::Initialize failed in ExtensionMainDelegate";
  std::ignore = main_runner.release();
  return 0;
}

content::ContentClient* ExtensionMainDelegate::CreateContentClient() {
  content_client_ = std::make_unique<ExtensionContentClient>();
  return content_client_.get();
}

content::ContentBrowserClient*
ExtensionMainDelegate::CreateContentBrowserClient() {
  browser_client_ = std::make_unique<ExtensionBrowserClient>();
  return browser_client_.get();
}

content::ContentRendererClient*
ExtensionMainDelegate::CreateContentRendererClient() {
  renderer_client_ = std::make_unique<ChromorphContentRendererClient>();
  return renderer_client_.get();
}

content::ContentUtilityClient*
ExtensionMainDelegate::CreateContentUtilityClient() {
  utility_client_ = std::make_unique<ChromorphContentUtilityClient>();
  return utility_client_.get();
}

void ExtensionMainDelegate::InitializeResourceBundle() {
  base::GlobalDescriptors* global_descriptors =
      base::GlobalDescriptors::GetInstance();
  int pak_fd = global_descriptors->MaybeGet(kExtensionRuntimePakDescriptor);
  base::MemoryMappedFile::Region pak_region;
  if (pak_fd >= 0) {
    pak_region = global_descriptors->GetRegion(kExtensionRuntimePakDescriptor);
  } else {
    pak_fd = base::android::OpenApkAsset(
        "assets/chromorph_extension_runtime.pak", &pak_region);
    CHECK_GE(pak_fd, 0) << "Missing assets/chromorph_extension_runtime.pak";
    global_descriptors->Set(kExtensionRuntimePakDescriptor, pak_fd,
                            pak_region);
  }

  base::File android_pak_file(pak_fd);
  int locale_fd = global_descriptors->MaybeGet(kExtensionLocalePakDescriptor);
  const auto* command = base::CommandLine::ForCurrentProcess();
  if (locale_fd < 0 && !command->HasSwitch(switches::kProcessType)) {
    const auto locale = command->GetSwitchValueASCII(switches::kLang);
    if (locale == "zh-CN" || locale == "zh-TW") {
      base::MemoryMappedFile::Region region;
      locale_fd = base::android::OpenApkAsset(
          "assets/chromorph_strings_" + locale + ".pak", &region);
      CHECK_GE(locale_fd, 0) << "Missing runtime language pack " << locale;
      global_descriptors->Set(kExtensionLocalePakDescriptor, locale_fd, region);
    }
  }
  if (locale_fd >= 0) {
    ui::ResourceBundle::InitSharedInstanceWithPakFileRegion(
        base::File(locale_fd),
        global_descriptors->GetRegion(kExtensionLocalePakDescriptor));
    ui::ResourceBundle::GetSharedInstance()
        .LoadAdditionalLocaleDataWithPakFileRegion(android_pak_file.Duplicate(),
                                                   pak_region);
  } else {
    ui::ResourceBundle::InitSharedInstanceWithPakFileRegion(
        android_pak_file.Duplicate(), pak_region);
  }
  ui::ResourceBundle::GetSharedInstance().AddDataPackFromFileRegion(
      std::move(android_pak_file), pak_region, ui::k100Percent);
}

}  // namespace chromorph
