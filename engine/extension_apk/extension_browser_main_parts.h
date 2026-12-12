// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#ifndef ENGINE_EXTENSION_APK_EXTENSION_BROWSER_MAIN_PARTS_H_
#define ENGINE_EXTENSION_APK_EXTENSION_BROWSER_MAIN_PARTS_H_

#include "content/public/browser/browser_main_parts.h"

namespace chromorph {

// The runtime has no UI and no window; the browser main parts only install the
// Android network change notifier factory so that network state observers work
// inside the app process.
class ExtensionBrowserMainParts : public content::BrowserMainParts {
 public:
  ExtensionBrowserMainParts();
  ~ExtensionBrowserMainParts() override;

  ExtensionBrowserMainParts(const ExtensionBrowserMainParts&) = delete;
  ExtensionBrowserMainParts& operator=(const ExtensionBrowserMainParts&) =
      delete;

  // content::BrowserMainParts:
  int PreEarlyInitialization() override;
  void PostCreateMainMessageLoop() override;
};

}  // namespace chromorph

#endif  // ENGINE_EXTENSION_APK_EXTENSION_BROWSER_MAIN_PARTS_H_
