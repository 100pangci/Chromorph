// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#ifndef ENGINE_EXTENSION_APK_CHROMORPH_EXTENSION_INFO_GENERATOR_H_
#define ENGINE_EXTENSION_APK_CHROMORPH_EXTENSION_INFO_GENERATOR_H_

#include <vector>

#include "base/functional/callback.h"
#include "base/memory/raw_ptr.h"
#include "base/memory/weak_ptr.h"
#include "chrome/common/extensions/api/developer_private.h"
#include "extensions/common/extension_id.h"
#include "extensions/common/url_pattern.h"
#include "extensions/common/url_pattern_set.h"

namespace content {
class BrowserContext;
}

namespace extensions {
class Extension;
class ExtensionPrefs;
class ImageLoader;
}  // namespace extensions

namespace gfx {
class Image;
}

namespace chromorph {

// Middle-layer port of
// chrome/browser/extensions/api/developer_private/extension_info_generator.cc.
//
// The upstream generator is bound to chrome/browser services that the
// standalone extension runtime must not link (Profile, ErrorConsole,
// CommandService, ToolbarActionsModel, InspectableViewsFinder, ...). The
// upstream field mapping is preserved verbatim; the unavailable services are
// replaced by their exact empty-value equivalents:
//   - error console: disabled, no manifest/runtime errors
//   - commands: empty (no CommandService in the runtime)
//   - views: empty (no browser windows host extension views)
//   - safety check: kNone
//   - toolbar pinning: read from the same upstream pref
//     (extensions.pinned_extensions) that ToolbarActionsModel uses
class ChromorphExtensionInfoGenerator {
 public:
  using ExtensionInfoList =
      std::vector<extensions::api::developer_private::ExtensionInfo>;
  using ExtensionInfosCallback = base::OnceCallback<void(ExtensionInfoList)>;

  explicit ChromorphExtensionInfoGenerator(content::BrowserContext* context);
  ChromorphExtensionInfoGenerator(const ChromorphExtensionInfoGenerator&) =
      delete;
  ChromorphExtensionInfoGenerator& operator=(
      const ChromorphExtensionInfoGenerator&) = delete;
  ~ChromorphExtensionInfoGenerator();

  // Creates and asynchronously returns an ExtensionInfo for `id`, or an empty
  // vector when the extension cannot be found.
  void CreateExtensionInfo(const extensions::ExtensionId& id,
                           ExtensionInfosCallback callback);

  // Creates and asynchronously returns ExtensionInfo entries for the installed
  // extensions, optionally including disabled/terminated ones.
  void CreateExtensionsInfo(bool include_disabled,
                            bool include_terminated,
                            ExtensionInfosCallback callback);

  // Returns the list of URLPatterns where no pattern is completely contained by
  // another pattern in the list (ported from the upstream class).
  // URLPattern is a global-namespace class in extensions/common/url_pattern.h
  // in this Chromium revision.
  static std::vector<URLPattern> GetDistinctHosts(
      const extensions::URLPatternSet& patterns);

 private:
  void FillExtensionInfo(
      const extensions::Extension& extension,
      extensions::api::developer_private::ExtensionState state,
      extensions::api::developer_private::ExtensionInfo info);

  void OnImageLoaded(
      extensions::api::developer_private::ExtensionInfo info,
      const gfx::Image& image);

  void FinishIfDone();

  raw_ptr<content::BrowserContext> browser_context_;
  raw_ptr<extensions::ExtensionPrefs> extension_prefs_;
  raw_ptr<extensions::ImageLoader> image_loader_;

  size_t pending_image_loads_ = 0;
  ExtensionInfoList list_;
  ExtensionInfosCallback callback_;

  base::WeakPtrFactory<ChromorphExtensionInfoGenerator> weak_factory_{this};
};

}  // namespace chromorph

#endif  // ENGINE_EXTENSION_APK_CHROMORPH_EXTENSION_INFO_GENERATOR_H_
