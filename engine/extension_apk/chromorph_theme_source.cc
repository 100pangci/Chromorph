// Copyright 2026 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#include "engine/extension_apk/chromorph_theme_source.h"

#include <utility>

#include "base/functional/bind.h"
#include "base/memory/ref_counted_memory.h"
#include "base/strings/strcat.h"
#include "base/strings/string_util.h"
#include "build/build_config.h"
#include "chrome/common/url_constants.h"
#include "content/public/browser/browser_context.h"
#include "content/public/browser/web_contents.h"
#include "content/public/common/url_constants.h"
#include "engine/extension_apk/grit/extensions_ui_resources.h"
#include "net/base/url_util.h"
#include "ui/base/resource/resource_bundle.h"
#include "ui/base/webui/web_ui_util.h"
#include "ui/native_theme/native_theme.h"

namespace chromorph {

namespace {

GURL GetThemeUrl(const std::string& path) {
  return GURL(base::StrCat({content::kChromeUIScheme, "://",
                            chrome::kChromeUIThemeHost, "/", path}));
}

constexpr char kColorsCssPath[] = "colors.css";
constexpr char kCurrentChannelLogoPath[] = "current-channel-logo";

}  // namespace

ChromorphThemeSource::ChromorphThemeSource() = default;

ChromorphThemeSource::~ChromorphThemeSource() = default;

std::string ChromorphThemeSource::GetSource() {
  // URLDataSource sources are registered under the chrome:// scheme by host.
  return chrome::kChromeUIThemeHost;
}

void ChromorphThemeSource::StartDataRequest(
    const GURL& url,
    const content::WebContents::Getter& wc_getter,
    GotDataCallback callback) {
  const std::string path = content::URLDataSource::URLToRequestPath(url);
  // Strip image scale/frame specifiers exactly like upstream ThemeSource.
  std::string parsed_path;
  float scale = 1.0f;
  int frame = -1;
  webui::ParsePathAndImageSpec(GetThemeUrl(path), &parsed_path, &scale, &frame);

  const ui::ResourceBundle& bundle = ui::ResourceBundle::GetSharedInstance();
  if (parsed_path == kColorsCssPath) {
    // Upstream GenerateColorsCss resolves the colors from the WebUI
    // ColorProvider, which is derived from the preferred color scheme. Serve
    // the captured output for the matching scheme; the two files are the real
    // chrome://theme/colors.css?sets=ui,chrome responses from the reference
    // build.
    const bool dark =
        ui::NativeTheme::GetInstanceForWeb()->preferred_color_scheme() ==
        ui::NativeTheme::PreferredColorScheme::kDark;
    std::string css = bundle.LoadDataResourceString(
        dark ? IDR_CHROMORPH_EXTENSIONS_COLORS_DARK_CSS
             : IDR_CHROMORPH_EXTENSIONS_COLORS_LIGHT_CSS);
    std::move(callback).Run(
        base::MakeRefCounted<base::RefCountedString>(std::move(css)));
    return;
  }

  if (parsed_path == kCurrentChannelLogoPath) {
    // The reference response is a 32x32 PNG, served at scale 1. Only frame 0
    // exists; a request for another frame or a larger scale has no data, which
    // matches upstream's "resource_id == -1" failure path.
    if (!(scale == 1.0f) || frame > 0) {
      std::move(callback).Run(nullptr);
      return;
    }
    std::move(callback).Run(
        bundle.LoadDataResourceBytes(IDR_CHROMORPH_EXTENSIONS_CHANNEL_LOGO));
    return;
  }

  std::move(callback).Run(nullptr);
}

std::string ChromorphThemeSource::GetMimeType(const GURL& url) {
  const std::string_view file_path = url.path();
  if (base::EndsWith(file_path, ".css",
                     base::CompareCase::INSENSITIVE_ASCII)) {
    return "text/css";
  }
  return "image/png";
}

bool ChromorphThemeSource::AllowCaching() {
  // Colors follow the preferred color scheme and must never be cached across
  // a scheme change, matching upstream.
  return false;
}

bool ChromorphThemeSource::ShouldServiceRequest(
    const GURL& url,
    content::BrowserContext* browser_context,
    int render_process_id) {
  if (url.SchemeIs(content::kChromeDevToolsScheme)) {
    // Specifically allow colors.css to be accessible via devtools, but other
    // theme resources shouldn't be (upstream ThemeSource).
    return url.path() == "/colors.css";
  }
  return content::URLDataSource::ShouldServiceRequest(url, browser_context,
                                                     render_process_id);
}

std::string ChromorphThemeSource::GetAccessControlAllowOriginForOrigin(
    const std::string& origin) {
  std::string allowed_origin_prefix = content::kChromeUIScheme;
  allowed_origin_prefix += "://";
  if (base::StartsWith(origin, allowed_origin_prefix,
                       base::CompareCase::SENSITIVE)) {
    return origin;
  }
  return content::URLDataSource::GetAccessControlAllowOriginForOrigin(origin);
}

}  // namespace chromorph
