// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#ifndef ENGINE_EXTENSION_APK_CHROMORPH_UNINSTALL_CONFIRMATION_H_
#define ENGINE_EXTENSION_APK_CHROMORPH_UNINSTALL_CONFIRMATION_H_

#include <string>
#include <vector>

#include "base/memory/scoped_refptr.h"
#include "extensions/common/extension.h"

#include "base/functional/callback.h"
#include "extensions/common/extension_id.h"

namespace content {
class BrowserContext;
}

namespace org::chromorph::extension_runtime {
void RequestExtensionConfirmation(
    content::BrowserContext* context,
    std::string session,
    std::string kind,
    std::vector<scoped_refptr<const extensions::Extension>> targets,
    base::OnceCallback<void(bool)> callback);
}

namespace chromorph {

// The upstream developerPrivate and management uninstall paths present a
// native confirmation dialog owned by chrome/browser
// (ExtensionUninstallDialog / ExtensionMultipleUninstallDialog). The standalone
// runtime must not link the chrome/browser UI stack, so confirmation is routed
// through this middle-layer seam instead.
//
// Keep the verified extension instances alive until the host answers. A
// replacement with the same ID must never inherit an earlier decision.
void ConfirmExtensionUninstall(
    content::BrowserContext* browser_context,
    std::vector<extensions::ExtensionId> extension_ids,
    base::OnceCallback<void(bool)> callback);

}  // namespace chromorph

#endif  // ENGINE_EXTENSION_APK_CHROMORPH_UNINSTALL_CONFIRMATION_H_
