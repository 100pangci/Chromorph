// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#include "engine/extension_apk/extension_content_client.h"

#include "build/build_config.h"
#include "content/public/common/url_constants.h"
#include "extensions/common/constants.h"
#include "ui/base/l10n/l10n_util.h"
#include "ui/base/resource/resource_bundle.h"
#include "ui/gfx/image/image.h"
#include "url/url_constants.h"

namespace chromorph {
namespace {

// These schemes are part of Chrome's Android embedder contract but are not
// exposed as standalone constants outside //chrome/common. Keeping the values
// local avoids pulling the entire //chrome/common library into the extension
// runtime's dependency closure.
constexpr char kChromeNativeScheme[] = "chrome-native";
constexpr char kChromeSearchScheme[] = "chrome-search";
constexpr char kWebDistillerScheme[] = "chrome-distiller";

}  // namespace

ExtensionContentClient::ExtensionContentClient() = default;

ExtensionContentClient::~ExtensionContentClient() = default;

void ExtensionContentClient::AddAdditionalSchemes(Schemes* schemes) {
  // Mirrors the ENABLE_EXTENSIONS_CORE and Android parts of
  // ChromeContentClient::AddAdditionalSchemes.
  schemes->standard_schemes.push_back(extensions::kExtensionScheme);
  schemes->standard_schemes.push_back(kChromeNativeScheme);
  schemes->standard_schemes.push_back(kChromeSearchScheme);
  schemes->standard_schemes.push_back(kWebDistillerScheme);
#if BUILDFLAG(IS_ANDROID)
  schemes->standard_schemes.push_back(content::kAndroidAppScheme);
  schemes->referrer_schemes.push_back(content::kAndroidAppScheme);
  schemes->referrer_schemes.push_back(kWebDistillerScheme);
  schemes->local_schemes.push_back(url::kContentScheme);
#endif

  schemes->extension_schemes.push_back(extensions::kExtensionScheme);
  schemes->code_cache_schemes.push_back(extensions::kExtensionScheme);
  schemes->savable_schemes.push_back(extensions::kExtensionScheme);
  schemes->savable_schemes.push_back(kChromeSearchScheme);
  schemes->savable_schemes.push_back(kWebDistillerScheme);
  schemes->secure_schemes.push_back(extensions::kExtensionScheme);
  schemes->secure_schemes.push_back(kChromeSearchScheme);
  schemes->secure_schemes.push_back(kChromeNativeScheme);
  schemes->empty_document_schemes.push_back(kChromeNativeScheme);
  schemes->no_access_schemes.push_back(kChromeNativeScheme);
  schemes->service_worker_schemes.push_back(extensions::kExtensionScheme);
  schemes->service_worker_schemes.push_back(url::kFileScheme);
  schemes->cors_enabled_schemes.push_back(extensions::kExtensionScheme);
  schemes->csp_bypassing_schemes.push_back(extensions::kExtensionScheme);
}

std::u16string ExtensionContentClient::GetLocalizedString(int message_id) {
  return l10n_util::GetStringUTF16(message_id);
}

std::string_view ExtensionContentClient::GetDataResource(
    int resource_id,
    ui::ResourceScaleFactor scale_factor) {
  return ui::ResourceBundle::GetSharedInstance().GetRawDataResourceForScale(
      resource_id, scale_factor);
}

scoped_refptr<base::RefCountedMemory>
ExtensionContentClient::GetDataResourceBytes(int resource_id) {
  return ui::ResourceBundle::GetSharedInstance().LoadDataResourceBytes(
      resource_id);
}

gfx::Image& ExtensionContentClient::GetNativeImageNamed(int resource_id) {
  return ui::ResourceBundle::GetSharedInstance().GetNativeImageNamed(
      resource_id);
}

}  // namespace chromorph
