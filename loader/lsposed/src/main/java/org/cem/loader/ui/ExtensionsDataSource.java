// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.ui;

import android.graphics.Bitmap;

import org.cem.loader.annotations.NonNull;

import java.util.List;

/**
 * Data source for the grafted extensions menu.
 *
 * <p>Upstream Chrome's menu reads a {@code PropertyModel} fed by
 * {@code ExtensionsMenuMediator} and its JNI bridges. The official host does
 * not ship those bridges, so the coordinator-level replacement is this
 * interface: the loader supplies the rows from the engine host over the
 * authenticated IPC session. Everything below the data boundary (layout,
 * labels, row structure) stays a port of the upstream UI.
 */
public interface ExtensionsDataSource {

    /** One row of {@code engine.extension.list}. Mirrors the runtime's fields. */
    final class Entry {
        public final String id;
        public final String name;
        public final String version;
        public final boolean enabled;

        public Entry(String id, String name, String version, boolean enabled) {
            this.id = id;
            this.name = name;
            this.version = version;
            this.enabled = enabled;
        }
    }

    /**
     * One manifest action as read through {@code engine.extension.action}.
     *
     * <p>{@code icon} is the bitmap produced by the runtime's upstream
     * {@code ExtensionActionIconFactory}; the loader never invents an icon.
     * It stays null while {@code IconImage} is still loading, and the toolbar
     * retries on its next refresh.
     */
    final class Action {
        public final String id;
        public final String title;
        public final String badgeText;
        public final boolean hasPopup;
        public final Bitmap icon;
        public final int badgeBackgroundColor;
        public final int badgeTextColor;
        public final boolean hasBadgeBackgroundColor;
        public final boolean hasBadgeTextColor;

        public Action(String id, String title, String badgeText, boolean hasPopup,
                      Bitmap icon, int badgeBackgroundColor, int badgeTextColor,
                      boolean hasBadgeBackgroundColor, boolean hasBadgeTextColor) {
            this.id = id;
            this.title = title;
            this.badgeText = badgeText;
            this.hasPopup = hasPopup;
            this.icon = icon;
            this.badgeBackgroundColor = badgeBackgroundColor;
            this.badgeTextColor = badgeTextColor;
            this.hasBadgeBackgroundColor = hasBadgeBackgroundColor;
            this.hasBadgeTextColor = hasBadgeTextColor;
        }
    }

    /** Result callback, always delivered on the main thread. */
    interface Callback {
        /**
         * @param entries the installed extensions, empty when the registry is empty
         * @param error   null on success; a short reason when the engine could not
         *                be reached or answered with an error
         */
        void onResult(@NonNull List<Entry> entries, String error);
    }

    /** Result of a management toggle or action click, delivered on the main thread. */
    interface ToggleCallback {
        void onResult(boolean ok, String error);
    }

    /** Result callback for toolbar actions, always delivered on the main thread. */
    interface ActionCallback {
        void onResult(@NonNull List<Action> actions, String error);
    }

    /** Requests the installed extension list. Never blocks the calling thread. */
    void list(@NonNull Callback callback);

    /**
     * Requests the enabled extensions that declare a manifest action, together
     * with the action's icon, badge and popup state. Never blocks the caller.
     */
    void actions(@NonNull ActionCallback callback);

    /**
     * Dispatches {@code action.onClicked} through the runtime's existing
     * {@code engine.extension.action op=click}. Never blocks the caller.
     */
    void clickAction(@NonNull String id, @NonNull ToggleCallback callback);

    /**
     * Enables or disables one extension through the engine's existing
     * {@code engine.extension.enable/disable}. Never blocks the calling thread.
     */
    void setEnabled(@NonNull String id, boolean enabled, @NonNull ToggleCallback callback);
}
