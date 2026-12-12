// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#include "base/android/jni_android.h"
#include "base/android/library_loader/library_loader_hooks.h"
#include "content/public/app/content_jni_onload.h"
#include "content/public/app/content_main.h"
#include "engine/extension_apk/extension_main_delegate.h"

// Defines the global hook declared by library_loader_hooks.h, matching
// //content/shell/android/shell_library_loader.cc. It must stay in the global
// namespace: the header declares a function type with the same name, so an
// anonymous-namespace overload would make the function pointer ambiguous.
bool NativeInitializationHook(
    base::android::LibraryProcessType library_process_type) {
  if (!content::android::OnJNIOnLoadInit()) {
    return false;
  }

  // Installs the delegate that owns the extension runtime's ContentClient.
  // This must happen before content's library-loaded hook registers URL
  // schemes, so that chrome-extension:// is registered as a standard scheme.
  content::SetContentMainDelegate(new chromorph::ExtensionMainDelegate());
  return true;
}

// Called by the VM when the shared library is first loaded.
JNI_EXPORT jint JNI_OnLoad(JavaVM* vm, void* reserved) {
  base::android::InitVM(vm);
  base::android::SetNativeInitializationHook(NativeInitializationHook);
  return JNI_VERSION_1_4;
}
