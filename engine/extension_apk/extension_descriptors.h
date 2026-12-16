// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#ifndef ENGINE_EXTENSION_APK_EXTENSION_DESCRIPTORS_H_
#define ENGINE_EXTENSION_APK_EXTENSION_DESCRIPTORS_H_

#include "content/public/common/content_descriptors.h"

namespace chromorph {

// Descriptor for the merged extension runtime resource pack. The browser opens
// it as an APK asset and the embedder must forward the same descriptor to every
// child process: sandboxed renderers cannot use the Java AssetManager.
enum {
  kExtensionRuntimePakDescriptor = kContentIPCDescriptorMax + 1,
  kExtensionLocalePakDescriptor,
};

}  // namespace chromorph

#endif  // ENGINE_EXTENSION_APK_EXTENSION_DESCRIPTORS_H_
