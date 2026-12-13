// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later
//
// Loader replacement for the upstream
// chrome/browser/ui/android/extensions/.../ExtensionActionContextMenuBridge +
// ExtensionContextMenuModel, which depend on //chrome/browser and cannot be
// linked by the standalone runtime.
//
// This menu intentionally implements the two items the graft can back with
// real state and real actions:
//   * Pin to toolbar / Unpin from toolbar — the same
//     extensions.pinned_extensions pref ToolbarActionsModel reads
//     (engine.extensions.menu op=pin);
//   * Manage extension — the upstream chrome://extensions/?id=<id> deep link
//     served by the real host tab.
// The remaining native items (home page, page-access submenu, options page,
// uninstall, developer items) are not fabricated here; docs/COMPATIBILITY.md
// records that difference. The menu is anchored to the row's more-options
// button like ExtensionActionContextMenuUtils.showContextMenu in upstream.

package org.cem.loader.ui;

import android.app.Activity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.widget.PopupMenu;

import org.cem.loader.R;
import org.cem.loader.annotations.NonNull;
import org.cem.loader.host.HostTabBridge;

final class ExtensionsMenuContextMenu {
    private static final String CHROME_EXTENSIONS_ID_URL = "chrome://extensions/?id=";
    private static final int MENU_PIN = 1;
    private static final int MENU_MANAGE = 2;

    private ExtensionsMenuContextMenu() {}

    static void show(@NonNull Activity activity, @NonNull View anchorView,
                     @NonNull String extensionId, boolean pinned,
                     @NonNull ExtensionsMenuBridge bridge,
                     @NonNull Runnable dismissMenu) {
        // Strings must come from the module resource table; the activity's
        // table does not contain the module's resource ids.
        android.content.Context ui = anchorView.getContext();
        PopupMenu menu = new PopupMenu(activity, anchorView);
        menu.getMenu().add(Menu.NONE, MENU_PIN, 0,
                ui.getString(pinned
                        ? R.string.extensions_context_menu_unpin_from_toolbar
                        : R.string.extensions_context_menu_pin_to_toolbar));
        menu.getMenu().add(Menu.NONE, MENU_MANAGE, 1,
                ui.getString(R.string.manage_extension));
        menu.setOnMenuItemClickListener(new PopupMenu.OnMenuItemClickListener() {
            @Override
            public boolean onMenuItemClick(MenuItem item) {
                if (item.getItemId() == MENU_PIN) {
                    // Upstream TOGGLE_VISIBILITY:
                    // ToolbarActionsModel::SetActionVisibility(id, !is_pinned).
                    bridge.setExtensionPinned(extensionId, !pinned);
                    return true;
                }
                if (item.getItemId() == MENU_MANAGE) {
                    // Upstream MANAGE_EXTENSIONS: chrome::ShowExtensions with
                    // the id query, opened through the host's TabCreator.
                    dismissMenu.run();
                    if (!HostTabBridge.openNewTab(
                            activity, CHROME_EXTENSIONS_ID_URL + extensionId,
                            /* useCurrentTabAsParent= */ false)) {
                        android.util.Log.w("CEM",
                                "CEM extensions menu: host tab creator unavailable for "
                                        + CHROME_EXTENSIONS_ID_URL + extensionId);
                    }
                    return true;
                }
                return false;
            }
        });
        menu.show();
    }
}
