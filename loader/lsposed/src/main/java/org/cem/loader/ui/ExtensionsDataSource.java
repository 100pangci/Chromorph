// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.ui;

import android.graphics.Bitmap;

import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;

import java.util.List;
import java.util.Map;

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
        /** The extension declares a real manifest action. */
        public final boolean hasAction;
        /** Executing that action opens its manifest popup. */
        public final boolean hasPopup;
        /**
         * The extension id is in ExtensionPrefs' pinned list
         * ({@code extensions.pinned_extensions}), the same pref upstream's
         * {@code ToolbarActionsModel} consumes. The toolbar paints only pinned
         * actions.
         */
        public final boolean pinned;
        /**
         * Position inside {@code extensions.pinned_extensions}, or -1 when the
         * extension is not pinned. Upstream's toolbar paints pinned actions in
         * this pref's order, so the toolbar sorts by this index instead of
         * registry enumeration order.
         */
        public final int pinnedIndex;
        /** Active API permissions as reported by PermissionsData. */
        public final List<String> apiPermissions;
        /** Active explicit host permissions as reported by PermissionsData. */
        public final List<String> hostPermissions;

        public Entry(String id, String name, String version, boolean enabled,
                     boolean hasAction, boolean hasPopup, boolean pinned,
                     int pinnedIndex, List<String> apiPermissions,
                     List<String> hostPermissions) {
            this.id = id;
            this.name = name;
            this.version = version;
            this.enabled = enabled;
            this.hasAction = hasAction;
            this.hasPopup = hasPopup;
            this.pinned = pinned;
            this.pinnedIndex = pinnedIndex;
            this.apiPermissions = apiPermissions;
            this.hostPermissions = hostPermissions;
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

    /**
     * One live popup hosted by the extension runtime.
     *
     * <p>{@code widthDip}/{@code heightDip} are the renderer's preferred
     * content size in device-independent pixels, exactly the auto-resize
     * value upstream {@code ExtensionActionPopup} converts with
     * {@code ViewUtils.dpToPx}.
     */
    final class Popup {
        public final String popupId;
        public final String extensionId;
        public final String url;
        public final int widthDip;
        public final int heightDip;

        public Popup(String popupId, String extensionId, String url,
                     int widthDip, int heightDip) {
            this.popupId = popupId;
            this.extensionId = extensionId;
            this.url = url;
            this.widthDip = widthDip;
            this.heightDip = heightDip;
        }
    }

    /** Result of opening a popup, delivered on the main thread. */
    interface PopupCallback {
        void onResult(Popup popup, String error);
    }

    /** One popup state poll, delivered on the main thread. */
    interface PopupStateCallback {
        void onResult(boolean loaded, boolean closed, int widthDip, int heightDip,
                      boolean rendererVerified, @NonNull String rendererOrigin,
                      @NonNull String rendererSiteUrl, String error);
    }

    /**
     * The live chrome://extensions management page hosted by the runtime.
     *
     * <p>{@code pageId} is the same popup id the surface/input transactions
     * use; the page is a real WebContents navigated to chrome://extensions and
     * served by the runtime's upstream Thorium page data source.
     */
    final class Page {
        public final String pageId;
        public final String url;

        public Page(String pageId, String url) {
            this.pageId = pageId;
            this.url = url;
        }
    }

    /** Result of opening the management page, delivered on the main thread. */
    interface PageCallback {
        void onResult(Page page, String error);
    }

    /**
     * Opens the upstream chrome://extensions page inside the runtime through
     * {@code engine.extensions.page op=open}. {@code pageUrl} is the full
     * chrome://extensions URL, including the page router's {@code ?id=} /
     * {@code ?activity=} / {@code ?options=} deep links; the router
     * (extensions.js GetCurrentPage) owns those views, so the loader never
     * draws a second management UI. Never blocks the calling thread.
     */
    void openExtensionsPage(@NonNull String pageUrl, @Nullable String ticket,
                            @NonNull PageCallback callback);

    /**
     * Navigates the live management page to another chrome://extensions URL
     * through {@code engine.extensions.page op=navigate}. Used when the page
     * is already showing and Chrome asks for a deep link (the extensions
     * menu's "Manage extension"), so the page's own router renders the new
     * view instead of tearing the WebContents down. Never blocks the calling
     * thread.
     */
    void navigatePage(@NonNull String pageId, @NonNull String pageUrl,
                      int runtimeEntryId, long navigationSeq,
                      @NonNull PageCallback callback);

    /** Closes and destroys the management page. Never blocks the calling thread. */
    void closePage(@NonNull String pageId);

    /**
     * Reloads the management page's current navigation through
     * {@code engine.extensions.page op=reload}. This is the host tab's refresh
     * button: with a NativePage installed, {@code TabImpl.reload()} never
     * touches the WebContents, so the loader must forward it here.
     */
    void reloadPage(@NonNull String pageId, @NonNull PageCallback callback);

    /** One management-page state poll, delivered on the main thread. */
    interface PageStateCallback {
        void onResult(boolean loaded, boolean closed, String title, String error);
    }

    /**
     * Reads the live management page's load/close state and real document
     * title. The title drives the host tab's navigation entry so the tab
     * overview shows the page's own title, not a loader constant.
     */
    void pageState(@NonNull String pageId, @NonNull PageStateCallback callback);

    /** Result callback for toolbar actions, always delivered on the main thread. */
    interface ActionCallback {
        void onResult(@NonNull List<Action> actions, String error);
    }

    /**
     * Uninstalls the extension through the runtime's real uninstall path
     * ({@code UNINSTALL_REASON_USER_INITIATED}, prefs commit, staging files
     * removed).
     */
    void uninstall(@NonNull String id, @NonNull ToggleCallback callback);

    /**
     * Reloads the extension through the runtime's real ExtensionRegistrar.
     * {@code expectEnabled} is the row's state before reload; upstream reload
     * is asynchronous, so the callback fires only after the registry has
     * settled back to that state (or the wait times out).
     */
    void reload(@NonNull String id, boolean expectEnabled,
                @NonNull ToggleCallback callback);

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

    /**
     * Opens the manifest action popup inside the runtime's real extension
     * renderer through {@code engine.extension.popup op=open}. The engine
     * resolves and validates the popup URL; the caller never supplies it.
     * Never blocks the calling thread.
     */
    void openPopup(@NonNull String id, @NonNull PopupCallback callback);

    /** Reads the popup's load/close state and preferred content size. */
    void popupState(@NonNull String popupId, @NonNull PopupStateCallback callback);

    /** Closes and destroys one runtime popup. Never blocks the calling thread. */
    void closePopup(@NonNull String popupId);

    // ------------------------------------------------------------------
    // Remote page interaction (IME, editing, accessibility)
    // ------------------------------------------------------------------

    /** Result of one remote-page interaction request, delivered on the main thread. */
    interface RemotePageCallback {
        /**
         * @param result the runtime's JSON object as a Map, or null on failure
         * @param error null on success, otherwise the fail-closed reason
         */
        void onResult(Map<String, Object> result, String error);
    }

    /**
     * Sends one interaction request to the runtime page identified by
     * {@code pageId} through the given engine capability. {@code op} is the
     * request body without the page identity; the data source adds
     * {@code popup_id}. These ops execute against the page's real
     * {@code ImeAdapterImpl}, {@code WebContentsImpl} editing commands and
     * {@code WebContentsAccessibilityImpl} tree — never a simulated editor.
     */
    void remotePageRequest(@NonNull String capability, @NonNull String pageId,
                           @NonNull Map<String, Object> op,
                           @NonNull RemotePageCallback callback);

    // ------------------------------------------------------------------
    // Extensions menu (upstream ExtensionsMenuViewModel::Delegate data)
    // ------------------------------------------------------------------

    /**
     * One menu row. {@link #state} is the upstream
     * {@code ExtensionsMenuViewModel::MenuEntryState}; the extra fields carry
     * the action/popup facts the loader needs to execute the primary action
     * because the runtime has no ToolbarActionsModel/ExtensionActionListCoordinator.
     */
    final class MenuEntry {
        public final String id;
        public final boolean hasAction;
        public final boolean hasPopup;
        public final ExtensionsMenuTypes.MenuEntryState state;
        /**
         * The upstream {@code ExtensionSitePermissionsState} for this entry, or
         * null when the user cannot customize this extension's site access.
         */
        public final ExtensionsMenuTypes.ExtensionSitePermissionsState sitePermissions;

        public MenuEntry(String id, boolean hasAction, boolean hasPopup,
                         ExtensionsMenuTypes.MenuEntryState state,
                         ExtensionsMenuTypes.ExtensionSitePermissionsState sitePermissions) {
            this.id = id;
            this.hasAction = hasAction;
            this.hasPopup = hasPopup;
            this.state = state;
            this.sitePermissions = sitePermissions;
        }
    }

    /**
     * One complete main-page snapshot: the menu rows plus the site settings
     * section, optional section and host access requests that upstream's
     * {@code ExtensionsMenuViewModel} exposes.
     */
    final class MenuState {
        public final String url;
        public final String origin;
        public final List<MenuEntry> entries;
        public final ExtensionsMenuTypes.SiteSettingsState siteSettings;
        public final int optionalSection;
        public final List<ExtensionsMenuTypes.HostAccessRequest> hostAccessRequests;

        public MenuState(String url, String origin, List<MenuEntry> entries,
                         ExtensionsMenuTypes.SiteSettingsState siteSettings,
                         int optionalSection,
                         List<ExtensionsMenuTypes.HostAccessRequest> hostAccessRequests) {
            this.url = url;
            this.origin = origin;
            this.entries = entries;
            this.siteSettings = siteSettings;
            this.optionalSection = optionalSection;
            this.hostAccessRequests = hostAccessRequests;
        }
    }

    /** Result callback for a menu snapshot, delivered on the main thread. */
    interface MenuCallback {
        void onResult(MenuState state, String error);
    }

    /**
     * Reads the upstream extensions menu state for {@code url} through
     * {@code engine.extensions.menu op=state}. The runtime computes it from the
     * real ExtensionRegistry, PermissionsManager, ManagementPolicy and
     * ExtensionActionManager. Never blocks the calling thread.
     */
    void menuState(@NonNull String url, @NonNull MenuCallback callback);

    /**
     * Applies {@code engine.extensions.menu op=site_access}: the same
     * {@code SitePermissionsHelper::UpdateSiteAccess} effects (withhold/grant
     * host permission) computed by the runtime's ScriptingPermissionsModifier.
     */
    void menuSiteAccess(@NonNull String id, @NonNull String url, @NonNull String origin,
                        int siteAccess, @NonNull ToggleCallback callback);

    /**
     * Applies {@code engine.extensions.menu op=toggle}: upstream
     * {@code GrantSiteAccess} when {@code isOn}, {@code RevokeSiteAccess}
     * otherwise (including the previous-broad-access restoration path). The
     * runtime uses {@code url} for the same page-access checks upstream runs
     * against WebContents.
     */
    void menuToggleSiteAccess(@NonNull String id, @NonNull String url, @NonNull String origin,
                              boolean isOn, @NonNull ToggleCallback callback);

    /**
     * Applies {@code engine.extensions.menu op=site_setting}: upstream
     * {@code PermissionsManager::UpdateUserSiteSetting(origin, setting)}.
     * {@code allow} true maps to kCustomizeByExtension, false to
     * kBlockAllExtensions, matching the upstream site settings toggle.
     */
    void menuSiteSetting(@NonNull String url, @NonNull String origin, boolean allow,
                         @NonNull ToggleCallback callback);

    /**
     * Applies {@code engine.extensions.menu op=show_requests}: upstream
     * {@code SitePermissionsHelper::SetShowAccessRequestsInToolbar}.
     */
    void menuShowRequests(@NonNull String id, boolean show,
                          @NonNull ToggleCallback callback);

    /**
     * Clears the runtime's reload-required marker for {@code origin} through
     * {@code engine.extensions.menu op=reload}. The loader also reloads the
     * host tab; the runtime has no TabHelper, so it records the requirement per
     * origin instead.
     */
    void menuClearReload(@NonNull String url, @NonNull String origin,
                         @NonNull ToggleCallback callback);

    /**
     * Applies {@code engine.extensions.menu op=pin}: the runtime's real
     * {@code ExtensionPrefs::GetPinnedExtensions/SetPinnedExtensions} list,
     * which is the same pref {@code ToolbarActionsModel} uses. This backs the
     * ported menu's per-extension context menu "Pin to toolbar / Unpin from
     * toolbar" items.
     */
    void menuPin(@NonNull String id, boolean pinned,
                 @NonNull ToggleCallback callback);
}
