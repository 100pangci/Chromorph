// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#ifndef ENGINE_EXTENSION_APK_CHROMORPH_UNINSTALL_CONFIRMATION_H_
#define ENGINE_EXTENSION_APK_CHROMORPH_UNINSTALL_CONFIRMATION_H_

#include <vector>

#include "base/functional/callback.h"
#include "extensions/common/extension_id.h"

namespace content {
class BrowserContext;
}

namespace chromorph {

// The upstream developerPrivate and management uninstall paths present a
// native confirmation dialog owned by chrome/browser
// (ExtensionUninstallDialog / ExtensionMultipleUninstallDialog). The standalone
// runtime must not link the chrome/browser UI stack, so confirmation is routed
// through this middle-layer seam instead.
//
// The confirmation must be rendered inside official Chrome by the host
// (loader) over the authenticated Binder/Mojo channel. That host dialog is not
// wired yet; until it is, this fails closed: the callback receives false and
// nothing is uninstalled. Failing closed (rather than treating the page click
// as consent) keeps the native "user confirmed uninstall" guarantee intact.
void ConfirmExtensionUninstall(
    content::BrowserContext* browser_context,
    std::vector<extensions::ExtensionId> extension_ids,
    base::OnceCallback<void(bool)> callback);

}  // namespace chromorph

#endif  // ENGINE_EXTENSION_APK_CHROMORPH_UNINSTALL_CONFIRMATION_H_
