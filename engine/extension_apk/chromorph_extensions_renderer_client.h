// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#ifndef ENGINE_EXTENSION_APK_CHROMORPH_EXTENSIONS_RENDERER_CLIENT_H_
#define ENGINE_EXTENSION_APK_CHROMORPH_EXTENSIONS_RENDERER_CLIENT_H_

#include "extensions/renderer/extensions_renderer_client.h"

namespace chromorph {

// Minimal ExtensionsRendererClient for the extension-only renderer. There is no
// incognito process and no Chrome-specific scripting world; extensions get the
// same isolated world range as the standalone extensions module expects.
class ChromorphExtensionsRendererClient
    : public extensions::ExtensionsRendererClient {
 public:
  ChromorphExtensionsRendererClient();
  ~ChromorphExtensionsRendererClient() override;

  ChromorphExtensionsRendererClient(
      const ChromorphExtensionsRendererClient&) = delete;
  ChromorphExtensionsRendererClient& operator=(
      const ChromorphExtensionsRendererClient&) = delete;

  // extensions::ExtensionsRendererClient:
  bool IsIncognitoProcess() const override;
  int GetLowestIsolatedWorldId() const override;
};

}  // namespace chromorph

#endif  // ENGINE_EXTENSION_APK_CHROMORPH_EXTENSIONS_RENDERER_CLIENT_H_
