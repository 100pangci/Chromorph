// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#include "engine/extension_apk/extension_browser_main_parts.h"

#include "content/public/common/result_codes.h"
#include "net/android/network_change_notifier_factory_android.h"
#include "net/base/network_change_notifier.h"

namespace chromorph {

ExtensionBrowserMainParts::ExtensionBrowserMainParts() = default;

ExtensionBrowserMainParts::~ExtensionBrowserMainParts() = default;

int ExtensionBrowserMainParts::PreEarlyInitialization() {
  net::NetworkChangeNotifier::SetFactory(
      new net::NetworkChangeNotifierFactoryAndroid());
  return content::RESULT_CODE_NORMAL_EXIT;
}

}  // namespace chromorph
