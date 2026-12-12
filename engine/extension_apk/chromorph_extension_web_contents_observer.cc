// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#include "engine/extension_apk/chromorph_extension_web_contents_observer.h"

#include "content/public/browser/web_contents.h"

namespace chromorph {

ChromorphExtensionWebContentsObserver::ChromorphExtensionWebContentsObserver(
    content::WebContents* web_contents)
    : extensions::ExtensionWebContentsObserver(web_contents),
      content::WebContentsUserData<ChromorphExtensionWebContentsObserver>(
          *web_contents) {}

ChromorphExtensionWebContentsObserver::~ChromorphExtensionWebContentsObserver() =
    default;

// static
void ChromorphExtensionWebContentsObserver::CreateForWebContents(
    content::WebContents* web_contents) {
  if (FromWebContents(web_contents)) {
    return;
  }
  content::WebContentsUserData<
      ChromorphExtensionWebContentsObserver>::CreateForWebContents(web_contents);
  FromWebContents(web_contents)->Initialize();
}

// static
ChromorphExtensionWebContentsObserver*
ChromorphExtensionWebContentsObserver::FromWebContents(
    content::WebContents* web_contents) {
  return content::WebContentsUserData<
      ChromorphExtensionWebContentsObserver>::FromWebContents(web_contents);
}

WEB_CONTENTS_USER_DATA_KEY_IMPL(ChromorphExtensionWebContentsObserver);

}  // namespace chromorph
