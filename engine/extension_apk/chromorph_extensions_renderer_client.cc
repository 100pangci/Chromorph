// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#include "engine/extension_apk/chromorph_extensions_renderer_client.h"

#include "content/public/common/isolated_world_ids.h"

namespace chromorph {

ChromorphExtensionsRendererClient::ChromorphExtensionsRendererClient() {
  extensions::ExtensionsRendererClient::Set(this);
}

ChromorphExtensionsRendererClient::~ChromorphExtensionsRendererClient() {
  extensions::ExtensionsRendererClient::Set(nullptr);
}

bool ChromorphExtensionsRendererClient::IsIncognitoProcess() const {
  return false;
}

int ChromorphExtensionsRendererClient::GetLowestIsolatedWorldId() const {
  // Chrome uses its own ISOLATED_WORLD_ID_EXTENSIONS here. The exact number is
  // embedder-defined: extensions only require a value above content's range
  // and below ISOLATED_WORLD_ID_MAX, and this client is the only one assigning
  // isolated worlds in the extension-only renderer. Using content's end
  // directly avoids depending on //chrome/common:common (and its browser
  // resource closure) just for a header-only enum.
  return content::ISOLATED_WORLD_ID_CONTENT_END + 1;
}

}  // namespace chromorph
