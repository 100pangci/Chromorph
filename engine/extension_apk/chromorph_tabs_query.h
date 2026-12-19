// Copyright 2026 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#ifndef ENGINE_EXTENSION_APK_CHROMORPH_TABS_QUERY_H_
#define ENGINE_EXTENSION_APK_CHROMORPH_TABS_QUERY_H_

#include <cstdint>
#include <memory>
#include <string>

#include "base/functional/callback_forward.h"
#include "base/memory/scoped_refptr.h"
#include "url/gurl.h"

class ExtensionFunctionRegistry;
namespace content {
class BrowserContext;
class NavigationThrottleRegistry;
class WebContents;
}
namespace extensions {
class Extension;
}

namespace chromorph {
struct ExtensionDocument {
  scoped_refptr<const extensions::Extension> owner;
  GURL url;
  int tab_id;
};
std::unique_ptr<ExtensionDocument> TakeDocument(content::BrowserContext* context,
                                                const std::string& ticket);
void BindDocument(content::WebContents* contents, const ExtensionDocument& document);
void RestrictDocumentNavigation(content::NavigationThrottleRegistry& registry);
// Only the manifest options URL can be requested. The callback reports
// authenticated host tab creation, not page load or dashboard readiness.
void OpenExtensionOptions(content::BrowserContext* context,
                          const extensions::Extension* extension,
                          base::OnceCallback<void(bool)> callback);
void RegisterTabsQuery(ExtensionFunctionRegistry* registry);
void CompleteTabsQuery(int64_t request_id, const std::string& result);
void CancelTabsQueries();
}  // namespace chromorph

#endif  // ENGINE_EXTENSION_APK_CHROMORPH_TABS_QUERY_H_
