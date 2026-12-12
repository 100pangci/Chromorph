// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#ifndef ENGINE_EXTENSION_APK_CHROMORPH_DEVELOPER_PREFS_H_
#define ENGINE_EXTENSION_APK_CHROMORPH_DEVELOPER_PREFS_H_

namespace chromorph {

// Same persisted keys chrome/common/pref_names.h declares and
// chrome/browser/ui/webui/extensions/extensions_ui_prefs.cc registers. The
// standalone runtime registers them in its own profile PrefRegistry through
// extension_runtime_jni.cc, so a profile written here remains readable by
// Chrome and vice versa.
inline constexpr char kExtensionsUIDeveloperModePref[] =
    "extensions.ui.developer_mode";
inline constexpr char kExtensionsPinnedByDefaultPref[] =
    "extensions.pinned_by_default";

}  // namespace chromorph

#endif  // ENGINE_EXTENSION_APK_CHROMORPH_DEVELOPER_PREFS_H_
