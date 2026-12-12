// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#ifndef ENGINE_EXTENSION_APK_EXTENSION_MAIN_DELEGATE_H_
#define ENGINE_EXTENSION_APK_EXTENSION_MAIN_DELEGATE_H_

#include <memory>
#include <optional>
#include <string>
#include <variant>

#include "content/public/app/content_main_delegate.h"

namespace extensions {
class ChromeExtensionsClient;
}

namespace chromorph {

class ChromorphContentRendererClient;
class ChromorphContentUtilityClient;
class ExtensionBrowserClient;
class ExtensionContentClient;
class ChromorphExtensionsBrowserClient;

// ContentMainDelegate for the standalone extension runtime. It spends its
// effort on the browser process: children get the default content behavior and
// are only spawned when a future phase needs a renderer.
class ExtensionMainDelegate : public content::ContentMainDelegate {
 public:
  ExtensionMainDelegate();
  ~ExtensionMainDelegate() override;

  ExtensionMainDelegate(const ExtensionMainDelegate&) = delete;
  ExtensionMainDelegate& operator=(const ExtensionMainDelegate&) = delete;

  // content::ContentMainDelegate:
  std::optional<int> BasicStartupComplete() override;
  void PreSandboxStartup() override;
  std::optional<int> PostEarlyInitialization(InvokedIn invoked_in) override;
  std::variant<int, content::MainFunctionParams> RunProcess(
      const std::string& process_type,
      content::MainFunctionParams main_function_params) override;
  content::ContentClient* CreateContentClient() override;
  content::ContentBrowserClient* CreateContentBrowserClient() override;
  content::ContentRendererClient* CreateContentRendererClient() override;
  content::ContentUtilityClient* CreateContentUtilityClient() override;

 private:
  void InitializeResourceBundle();

  std::unique_ptr<ExtensionContentClient> content_client_;
  std::unique_ptr<ExtensionBrowserClient> browser_client_;
  std::unique_ptr<ChromorphContentRendererClient> renderer_client_;
  std::unique_ptr<ChromorphContentUtilityClient> utility_client_;
  std::unique_ptr<ChromorphExtensionsBrowserClient> extensions_browser_client_;
  std::unique_ptr<extensions::ChromeExtensionsClient> extensions_client_;
};

}  // namespace chromorph

#endif  // ENGINE_EXTENSION_APK_EXTENSION_MAIN_DELEGATE_H_
