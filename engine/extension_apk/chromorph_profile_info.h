// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#ifndef ENGINE_EXTENSION_APK_CHROMORPH_PROFILE_INFO_H_
#define ENGINE_EXTENSION_APK_CHROMORPH_PROFILE_INFO_H_

#include "chrome/common/extensions/api/developer_private.h"

namespace content {
class BrowserContext;
}

namespace chromorph {

// Middle-layer port of
// chrome/browser/extensions/api/developer_private/profile_info_generator.cc.
//
// Fields backed by chrome/browser services are mapped to their exact runtime
// equivalents:
//   - in_developer_mode / is_developer_mode_controlled_by_policy: the upstream
//     pref (extensions.ui.developer_mode) in the runtime's real PrefService
//   - extensions_pinned_by_default: extensions.pinned_by_default
//   - can_load_unpacked: false, because the runtime hosts no file picker
//   - is_child_account / is_mv2_deprecation_notice_dismissed /
//     is_incognito_available: the runtime has no supervised users, no MV2
//     deprecation programme and no incognito availability policy
extensions::api::developer_private::ProfileInfo CreateProfileInfo(
    content::BrowserContext* browser_context);

}  // namespace chromorph

#endif  // ENGINE_EXTENSION_APK_CHROMORPH_PROFILE_INFO_H_
