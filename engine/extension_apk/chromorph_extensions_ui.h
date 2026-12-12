// Copyright 2026 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#ifndef ENGINE_EXTENSION_APK_CHROMORPH_EXTENSIONS_UI_H_
#define ENGINE_EXTENSION_APK_CHROMORPH_EXTENSIONS_UI_H_

#include "content/public/browser/web_ui.h"
#include "ui/webui/mojo_web_ui_controller.h"

class PrefService;

namespace content {
class BrowserContext;
}

namespace chromorph {

// The upstream chrome://extensions management page, hosted inside the
// extension runtime at the same URL Chrome and Thorium use.
//
// The HTML/JS/CSS are byte-for-byte the reference Thorium M159 build products
// (resources/extensions_ui, see PROVENANCE.md); this controller only recreates
// the upstream ExtensionsUI data source around them. The page is navigated to
// by a real WebContents in this runtime, so it runs its real extension API
// bindings (chrome.developerPrivate / chrome.management) against the runtime's
// real ExtensionRegistry, never a reimplementation of the page.
class ChromorphExtensionsUI : public ui::MojoWebUIController {
 public:
  explicit ChromorphExtensionsUI(content::WebUI* web_ui);
  ChromorphExtensionsUI(const ChromorphExtensionsUI&) = delete;
  ChromorphExtensionsUI& operator=(const ChromorphExtensionsUI&) = delete;
  ~ChromorphExtensionsUI() override;
};

// Registers the chrome://extensions WebUIConfig. Called once from
// ExtensionBrowserMainParts::PostCreateMainMessageLoop, after content has
// registered its own configs and before any navigation can request the URL.
void RegisterExtensionsUIConfig();

// Installs the runtime's profile PrefService so the page can read and update
// the developer-mode preference that upstream stores in
// prefs::kExtensionsUIDeveloperMode. Called by the JNI start path.
void SetExtensionsUIPrefs(PrefService* prefs);

// Current developer-mode state; false when the profile is not started.
bool GetExtensionsUIDeveloperMode();

// Persists the developer-mode preference and pushes the same incremental
// loadTimeData update upstream's ExtensionsUI::OnDevModeChanged sends.
void SetExtensionsUIDeveloperMode(content::BrowserContext* browser_context,
                                   bool enabled);

}  // namespace chromorph

#endif  // ENGINE_EXTENSION_APK_CHROMORPH_EXTENSIONS_UI_H_
