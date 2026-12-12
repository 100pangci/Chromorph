// Copyright 2026 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#ifndef ENGINE_EXTENSION_APK_CHROMORPH_THEME_SOURCE_H_
#define ENGINE_EXTENSION_APK_CHROMORPH_THEME_SOURCE_H_

#include <string>

#include "content/public/browser/url_data_source.h"

namespace chromorph {

// chrome://theme for the extension runtime.
//
// The upstream ThemeSource generates colors.css from the Chrome ColorProvider,
// which lives in //chrome/browser and therefore cannot be linked into the
// extension runtime's production closure. Instead this source serves the exact
// real response captured from the reference Thorium M159 build
// (resources/extensions_ui/colors_{light,dark}.css, see PROVENANCE.md) and
// picks the variant matching the WebUI color scheme. Every other theme resource
// the management page requests (current-channel-logo) is served from the same
// captured upstream resources. Unknown paths fail closed with no data, like
// upstream's null callback.
class ChromorphThemeSource : public content::URLDataSource {
 public:
  ChromorphThemeSource();
  ChromorphThemeSource(const ChromorphThemeSource&) = delete;
  ChromorphThemeSource& operator=(const ChromorphThemeSource&) = delete;
  ~ChromorphThemeSource() override;

  // content::URLDataSource:
  std::string GetSource() override;
  void StartDataRequest(const GURL& url,
                        const content::WebContents::Getter& wc_getter,
                        GotDataCallback callback) override;
  std::string GetMimeType(const GURL& url) override;
  bool AllowCaching() override;
  bool ShouldServiceRequest(const GURL& url,
                            content::BrowserContext* browser_context,
                            int render_process_id) override;
  std::string GetAccessControlAllowOriginForOrigin(
      const std::string& origin) override;
};

}  // namespace chromorph

#endif  // ENGINE_EXTENSION_APK_CHROMORPH_THEME_SOURCE_H_
