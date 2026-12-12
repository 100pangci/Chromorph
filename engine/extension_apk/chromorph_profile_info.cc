// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#include "engine/extension_apk/chromorph_profile_info.h"

#include "components/prefs/pref_service.h"
#include "components/user_prefs/user_prefs.h"
#include "content/public/browser/browser_context.h"
#include "engine/extension_apk/chromorph_developer_prefs.h"

namespace chromorph {

namespace developer = extensions::api::developer_private;

developer::ProfileInfo CreateProfileInfo(
    content::BrowserContext* browser_context) {
  developer::ProfileInfo info;

  PrefService* prefs = user_prefs::UserPrefs::Get(browser_context);
  const PrefService::Preference* developer_mode_pref =
      prefs->FindPreference(kExtensionsUIDeveloperModePref);
  // The runtime has no incognito availability policy and no child accounts.
  info.is_incognito_available = true;
  info.is_developer_mode_controlled_by_policy =
      developer_mode_pref && developer_mode_pref->IsManaged();
  info.is_child_account = false;
  info.in_developer_mode =
      prefs->GetBoolean(kExtensionsUIDeveloperModePref);
  // Loading unpacked extensions needs a file picker, which this runtime does
  // not host. Report it unavailable so the page hides the entry point instead
  // of offering an action that cannot complete.
  info.can_load_unpacked = false;
  // The runtime does not run Chrome's MV2 deprecation programme.
  info.is_mv2_deprecation_notice_dismissed = true;
  info.extensions_pinned_by_default =
      prefs->GetBoolean(kExtensionsPinnedByDefaultPref);
  return info;
}

}  // namespace chromorph
