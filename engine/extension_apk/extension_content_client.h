// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#ifndef ENGINE_EXTENSION_APK_EXTENSION_CONTENT_CLIENT_H_
#define ENGINE_EXTENSION_APK_EXTENSION_CONTENT_CLIENT_H_

#include <string>
#include <string_view>

#include "base/memory/ref_counted_memory.h"
#include "content/public/common/content_client.h"
#include "ui/base/resource/resource_scale_factor.h"

namespace gfx {
class Image;
}

namespace chromorph {

// ContentClient for the standalone extension runtime. It registers the
// extension URL scheme the same way Chrome does, and serves strings/data from
// the merged extension runtime resource pack.
class ExtensionContentClient : public content::ContentClient {
 public:
  ExtensionContentClient();
  ~ExtensionContentClient() override;

  ExtensionContentClient(const ExtensionContentClient&) = delete;
  ExtensionContentClient& operator=(const ExtensionContentClient&) = delete;

  // content::ContentClient:
  void AddAdditionalSchemes(Schemes* schemes) override;
  std::u16string GetLocalizedString(int message_id) override;
  std::string_view GetDataResource(
      int resource_id,
      ui::ResourceScaleFactor scale_factor) override;
  scoped_refptr<base::RefCountedMemory> GetDataResourceBytes(
      int resource_id) override;
  gfx::Image& GetNativeImageNamed(int resource_id) override;
};

}  // namespace chromorph

#endif  // ENGINE_EXTENSION_APK_EXTENSION_CONTENT_CLIENT_H_
