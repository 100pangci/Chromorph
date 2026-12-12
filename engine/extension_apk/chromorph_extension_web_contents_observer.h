// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#ifndef ENGINE_EXTENSION_APK_CHROMORPH_EXTENSION_WEB_CONTENTS_OBSERVER_H_
#define ENGINE_EXTENSION_APK_CHROMORPH_EXTENSION_WEB_CONTENTS_OBSERVER_H_

#include "content/public/browser/web_contents_user_data.h"
#include "extensions/browser/extension_web_contents_observer.h"

namespace chromorph {

// WebContentsUserData wrapper around ExtensionWebContentsObserver. The
// extensions module requires a concrete subclass so that its per-tab state can
// be looked up from an arbitrary WebContents. This implementation deliberately
// adds no Chrome UI behavior.
class ChromorphExtensionWebContentsObserver
    : public extensions::ExtensionWebContentsObserver,
      public content::WebContentsUserData<ChromorphExtensionWebContentsObserver> {
 public:
  ChromorphExtensionWebContentsObserver(
      const ChromorphExtensionWebContentsObserver&) = delete;
  ChromorphExtensionWebContentsObserver& operator=(
      const ChromorphExtensionWebContentsObserver&) = delete;

  ~ChromorphExtensionWebContentsObserver() override;

  static void CreateForWebContents(content::WebContents* web_contents);
  static ChromorphExtensionWebContentsObserver* FromWebContents(
      content::WebContents* web_contents);

 private:
  friend class content::WebContentsUserData<
      ChromorphExtensionWebContentsObserver>;

  explicit ChromorphExtensionWebContentsObserver(
      content::WebContents* web_contents);

  WEB_CONTENTS_USER_DATA_KEY_DECL();
};

}  // namespace chromorph

#endif  // ENGINE_EXTENSION_APK_CHROMORPH_EXTENSION_WEB_CONTENTS_OBSERVER_H_
