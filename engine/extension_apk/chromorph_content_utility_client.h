// Copyright 2026 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#ifndef ENGINE_EXTENSION_APK_CHROMORPH_CONTENT_UTILITY_CLIENT_H_
#define ENGINE_EXTENSION_APK_CHROMORPH_CONTENT_UTILITY_CLIENT_H_

#include "content/public/utility/content_utility_client.h"

namespace chromorph {

// Utility-process embedder for the extension runtime. The only out-of-process
// service the runtime launches is the sandboxed unzip service used by
// extensions::SandboxedUnpacker for CRX installation. Upstream Chrome exposes
// it from chrome/utility/services.cc; a standalone embedder must register the
// same upstream unzip::UnzipperImpl here, otherwise the browser-side
// unzip::LaunchUnzipper() remote disconnects and CrxInstaller reports
// "Could not unzip extension".
class ChromorphContentUtilityClient : public content::ContentUtilityClient {
 public:
  ChromorphContentUtilityClient();
  ~ChromorphContentUtilityClient() override;

  ChromorphContentUtilityClient(const ChromorphContentUtilityClient&) = delete;
  ChromorphContentUtilityClient& operator=(
      const ChromorphContentUtilityClient&) = delete;

  // content::ContentUtilityClient:
  void RegisterMainThreadServices(mojo::ServiceFactory& services) override;
};

}  // namespace chromorph

#endif  // ENGINE_EXTENSION_APK_CHROMORPH_CONTENT_UTILITY_CLIENT_H_
