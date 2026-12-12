// Copyright 2026 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#ifndef ENGINE_EXTENSION_APK_CHROMORPH_DEVELOPER_PRIVATE_H_
#define ENGINE_EXTENSION_APK_CHROMORPH_DEVELOPER_PRIVATE_H_

// ExtensionFunctionRegistry is a global-namespace class in
// extensions/browser/extension_function_registry.h.
class ExtensionFunctionRegistry;

namespace chromorph {

// Registers the chrome.developerPrivate functions that the upstream
// chrome://extensions page calls. The runtime provides the upstream page with
// the same API surface it expects; every function runs against the runtime's
// real ExtensionRegistry, ExtensionPrefs, PermissionsManager and ImageLoader.
// Functions that would require browser-product UI (file pickers, pack dialog,
// devtools, CWS navigation, account upload) are deliberately absent: the page
// offers those actions only in states that cannot occur here, and a missing
// function surfaces as an honest API error instead of a fake result.
void RegisterDeveloperPrivateFunctions(ExtensionFunctionRegistry* registry);

}  // namespace chromorph

#endif  // ENGINE_EXTENSION_APK_CHROMORPH_DEVELOPER_PRIVATE_H_
