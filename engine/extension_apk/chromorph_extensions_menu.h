// Copyright 2026 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.
//
// The upstream extensions menu view model
// (chrome/browser/ui/extensions/extensions_menu_view_model.cc) depends on the
// browser product layer (Profile, WebContents, ToolbarActionsModel). The
// standalone extension runtime links the real extensions/browser objects but
// has no host tab, so this middle-layer component recomputes the same
// ExtensionsMenuViewModel state from the runtime's ExtensionRegistry,
// PermissionsManager, ManagementPolicy and ExtensionActionManager.
//
// Everything here is the upstream formula with an explicit adaptation for the
// missing WebContents: the "site interaction" is derived from the persisted
// host-permission state instead of a tab id, the reload-required marker lives
// per origin instead of on TabHelper, and host access requests stay empty
// because PermissionsManager only produces them for a live tab.

#ifndef ENGINE_EXTENSION_APK_CHROMORPH_EXTENSIONS_MENU_H_
#define ENGINE_EXTENSION_APK_CHROMORPH_EXTENSIONS_MENU_H_

#include <set>
#include <string>

#include "url/origin.h"

namespace content {
class BrowserContext;
}

namespace chromorph {

// Per-profile UI-thread bookkeeping for the reload-required section. Upstream
// TabHelper stores this flag on the WebContents; the runtime has no host tab,
// so the same requirement is recorded for the origin the menu acted on and
// cleared when the loader reloads the host page through engine.extensions.menu
// op=reload.
class ExtensionsMenuState {
 public:
  ExtensionsMenuState();
  ~ExtensionsMenuState();

  ExtensionsMenuState(const ExtensionsMenuState&) = delete;
  ExtensionsMenuState& operator=(const ExtensionsMenuState&) = delete;

  // Mirrors TabHelper::SetReloadRequired(site_setting): the new value replaces
  // the old one rather than being OR-ed in.
  void SetReloadRequired(const url::Origin& origin, bool reload_required);
  // Mirrors the SitePermissionsHelper update path, which only ever marks the
  // requirement (an "on click" update) without clearing it.
  void MarkReloadRequired(const url::Origin& origin);
  bool IsReloadRequired(const url::Origin& origin) const;
  void ClearReloadRequired(const url::Origin& origin);
  void Clear();

 private:
  std::set<std::string> reload_required_origins_;
};

// Handles one engine.extensions.menu request and returns a JSON reply. Must run
// on the browser UI thread. `menu_state` may be null only when the runtime is
// not started; the JNI entry point rejects that case before calling in.
std::string HandleExtensionsMenuRequest(content::BrowserContext* context,
                                        ExtensionsMenuState* menu_state,
                                        const std::string& request);

}  // namespace chromorph

#endif  // ENGINE_EXTENSION_APK_CHROMORPH_EXTENSIONS_MENU_H_
