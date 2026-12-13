// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later
//
// Loader-side counterpart of Chromium M159
// chrome/browser/ui/android/extensions/java/src/org/chromium/chrome/browser/ui/extensions/ExtensionsMenuBridge.java.
//
// The upstream bridge owns a native ExtensionsMenuDelegateAndroid and reads the
// ExtensionsMenuViewModel through JNI. The standalone extension runtime cannot
// link chrome/browser, so the same view-model structures are computed inside
// the runtime (engine.extensions.menu) from its real ExtensionRegistry,
// PermissionsManager and ExtensionActionManager, and this class keeps the
// upstream method surface: isReady, getMenuEntries, getMenuEntry,
// getActionIcon, getSiteSettingsState, getExtensionSitePermissionsState,
// getOptionalSection, getHostAccessRequests and every mutation entry point.
// The observer callbacks are delivered on the main thread, like JNI's.

package org.cem.loader.ui;

import android.graphics.Bitmap;
import android.util.Log;
import android.view.View;

import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;
import org.cem.loader.host.HostTabBridge;
import org.cem.loader.host.HostTabContext;

import org.cem.loader.ui.ExtensionsMenuTypes.ControlState;
import org.cem.loader.ui.ExtensionsMenuTypes.ExtensionSitePermissionsState;
import org.cem.loader.ui.ExtensionsMenuTypes.HostAccessRequest;
import org.cem.loader.ui.ExtensionsMenuTypes.MenuEntryState;
import org.cem.loader.ui.ExtensionsMenuTypes.OptionalSectionType;
import org.cem.loader.ui.ExtensionsMenuTypes.SiteSettingsState;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

final class ExtensionsMenuBridge {
    private static final String TAG = "CEM";

    /** Upstream ExtensionsMenuBridge.Observer, delivered on the main thread. */
    interface Observer {
        void onModelChanged();

        void onActionAdded(int actionIndex);

        void onActionIconUpdated(int actionIndex);

        void onActionRemoved(int actionIndex);

        void onActionUpdated(int newIndex);

        void onPinnedActionsChanged();

        void onHostAccessRequestAdded(String extensionId);

        void onHostAccessRequestUpdated(String extensionId);

        void onHostAccessRequestRemoved(String extensionId);

        void onHostAccessRequestsCleared();

        void onShowHostAccessRequestsInToolbarChanged(String extensionId);

        void onReady();
    }

    /**
     * Executes a menu row's primary action. Upstream delegates to
     * {@code ExtensionActionListCoordinator.executeUserAction(id,
     * InvocationSource.MENU_ENTRY)}; the loader routes to the runtime popup or
     * the action click with the row (or toolbar button) as anchor.
     */
    interface ActionInvoker {
        void executeUserAction(@NonNull String actionId, @Nullable View anchorView);
    }

    /** Supplies the active tab's URL at the time a snapshot or mutation begins. */
    interface UrlSupplier {
        @NonNull
        String currentUrl();
    }

    private final ExtensionsDataSource mDataSource;
    private final UrlSupplier mUrlSupplier;
    private final ActionInvoker mActionInvoker;
    private final Runnable mHostReload;
    private final Observer mObserver;

    private List<ExtensionsDataSource.MenuEntry> mEntries = Collections.emptyList();
    private SiteSettingsState mSiteSettings;
    private int mOptionalSection = OptionalSectionType.NONE;
    private List<HostAccessRequest> mHostAccessRequests = Collections.emptyList();
    private String mOrigin = "";
    private String mUrl = "";
    /**
     * The document the painted snapshot was computed for. Every
     * document-scoped mutation re-checks it against the live tab; a reload,
     * a session reconnect or an unknown generation refuses the mutation
     * instead of applying it to a page that no longer owns the snapshot.
     */
    @Nullable
    private HostTabContext mModelContext;
    private boolean mReady;
    private boolean mDestroyed;
    /** Incremented on destroy; stale asynchronous answers are dropped. */
    private int mGeneration;

    ExtensionsMenuBridge(
            @NonNull ExtensionsDataSource dataSource,
            @NonNull UrlSupplier urlSupplier,
            @NonNull ActionInvoker actionInvoker,
            @NonNull Runnable hostReload,
            @NonNull Observer observer) {
        mDataSource = dataSource;
        mUrlSupplier = urlSupplier;
        mActionInvoker = actionInvoker;
        mHostReload = hostReload;
        mObserver = observer;
    }

    /** Loads the first snapshot; the observer's onReady fires once it arrives. */
    void start() {
        refresh(RefreshKind.MODEL, null);
    }

    /** Upstream's ExtensionsMenuBridge.isReady(). */
    boolean isReady() {
        return mReady;
    }

    @NonNull
    List<MenuEntryState> getMenuEntries() {
        List<MenuEntryState> states = new ArrayList<>(mEntries.size());
        for (ExtensionsDataSource.MenuEntry entry : mEntries) {
            states.add(entry.state);
        }
        return states;
    }

    @Nullable
    MenuEntryState getMenuEntry(int index) {
        if (index < 0 || index >= mEntries.size()) {
            return null;
        }
        return mEntries.get(index).state;
    }

    @Nullable
    Bitmap getActionIcon(int index) {
        MenuEntryState state = getMenuEntry(index);
        return state == null ? null : state.actionButton.icon;
    }

    @NonNull
    SiteSettingsState getSiteSettingsState() {
        if (mSiteSettings != null) {
            return mSiteSettings;
        }
        ControlState hidden = new ControlState(
                ControlState.Status.HIDDEN, "", "", "", false, null);
        return new SiteSettingsState("", false, hidden);
    }

    @Nullable
    ExtensionSitePermissionsState getExtensionSitePermissionsState(
            @NonNull String extensionId) {
        for (ExtensionsDataSource.MenuEntry entry : mEntries) {
            if (entry.id.equals(extensionId)) {
                return entry.sitePermissions;
            }
        }
        return null;
    }

    int getOptionalSection() {
        return mOptionalSection;
    }

    @NonNull
    List<HostAccessRequest> getHostAccessRequests() {
        return mHostAccessRequests;
    }

    String getOrigin() {
        return mOrigin;
    }

    /** Whether the row's primary action opens the manifest popup. */
    boolean hasPopup(@NonNull String extensionId) {
        for (ExtensionsDataSource.MenuEntry entry : mEntries) {
            if (entry.id.equals(extensionId)) {
                return entry.hasPopup;
            }
        }
        return false;
    }

    /** The row's contextMenuButton.isOn, i.e. whether the action is pinned. */
    boolean isPinned(@NonNull String extensionId) {
        for (ExtensionsDataSource.MenuEntry entry : mEntries) {
            if (entry.id.equals(extensionId)) {
                return entry.state.contextMenuButton.isOn;
            }
        }
        return false;
    }

    /**
     * True only while the painted snapshot's document still authorizes a
     * document-scoped mutation. UNKNOWN and a changed session/document deny.
     */
    private boolean modelAuthorizedFor(@NonNull String operation) {
        HostTabContext current = HostTabBridge.activeTabContext();
        if (mModelContext != null && mModelContext.authorizesDocument(current)) {
            return true;
        }
        Log.w(TAG, "CEM extensions menu " + operation
                + " refused: the model's document is no longer authorized");
        return false;
    }

    /** Upstream executeAction(): runs the action's primary execution path. */
    void executeAction(@NonNull String extensionId) {
        mActionInvoker.executeUserAction(extensionId, null);
    }

    /** Upstream onExtensionToggleSelected(). */
    void onExtensionToggleSelected(@NonNull String extensionId, @NonNull String origin,
                                   boolean isOn) {
        if (!modelAuthorizedFor("toggle " + extensionId)) {
            return;
        }
        mDataSource.menuToggleSiteAccess(extensionId, mUrl, origin, isOn,
                actionMutationCallback(extensionId, "toggle " + extensionId));
    }

    /** Upstream onExtensionSiteAccessSelected(). */
    void onExtensionSiteAccessSelected(@NonNull String extensionId, @NonNull String origin,
                                       int siteAccess) {
        if (!modelAuthorizedFor("site access " + extensionId)) {
            return;
        }
        mDataSource.menuSiteAccess(extensionId, mUrl, origin, siteAccess,
                actionMutationCallback(extensionId, "site access " + extensionId));
    }

    /** Upstream onSiteSettingsToggleChanged(). */
    void onSiteSettingsToggleChanged(boolean isChecked) {
        if (!modelAuthorizedFor("site setting")) {
            return;
        }
        final int generation = mGeneration;
        final String origin = mOrigin;
        final String url = mUrl;
        mDataSource.menuSiteSetting(url, origin, isChecked,
                new ExtensionsDataSource.ToggleCallback() {
                    @Override
                    public void onResult(boolean ok, String error) {
                        if (!ok) {
                            Log.w(TAG, "CEM extensions menu site setting " + origin
                                    + " failed: " + error);
                        }
                        // A site-wide setting changes every row's site access
                        // control, so upstream's native model sends the
                        // coarse notification.
                        refresh(generation, RefreshKind.MODEL, null);
                    }
                });
    }

    /**
     * Loader-side equivalent of ToolbarActionsModel::SetActionVisibility, used
     * by the ported context menu's pin/unpin item. The runtime persists the
     * real extensions.pinned_extensions pref.
     */
    void setExtensionPinned(@NonNull String extensionId, boolean pinned) {
        final int generation = mGeneration;
        mDataSource.menuPin(extensionId, pinned,
                new ExtensionsDataSource.ToggleCallback() {
                    @Override
                    public void onResult(boolean ok, String error) {
                        if (!ok) {
                            Log.w(TAG, "CEM extensions menu pin " + extensionId
                                    + " failed: " + error);
                        }
                        // Upstream's pin toggle is observed as
                        // onPinnedActionsChanged(); the toolbar is the other
                        // consumer of the same pinned list and refreshes
                        // immediately instead of waiting for its fallback poll.
                        refresh(generation, RefreshKind.PINNED, null);
                        ExtensionActionButtons.notifyStateChanged();
                    }
                });
    }

    /** Upstream onShowRequestsTogglePressed(). */
    void onShowRequestsTogglePressed(@NonNull String extensionId, boolean isOn) {
        final int generation = mGeneration;
        mDataSource.menuShowRequests(extensionId, isOn,
                new ExtensionsDataSource.ToggleCallback() {
                    @Override
                    public void onResult(boolean ok, String error) {
                        if (!ok) {
                            Log.w(TAG, "CEM extensions menu show-requests failed: "
                                    + error);
                            return;
                        }
                        // Upstream only refreshes the open site permissions
                        // page for this notification; it does not navigate
                        // back to the main page.
                        refresh(generation, RefreshKind.SHOW_REQUESTS, extensionId);
                    }
                });
    }

    /** Upstream onReloadPageButtonClicked(). */
    void onReloadPageButtonClicked() {
        final int generation = mGeneration;
        String url = mUrl;
        String origin = mOrigin;
        mHostReload.run();
        if (!origin.isEmpty() && modelAuthorizedFor("reload marker")) {
            mDataSource.menuClearReload(url, origin,
                    new ExtensionsDataSource.ToggleCallback() {
                        @Override
                        public void onResult(boolean ok, String error) {
                            if (!ok) {
                                Log.w(TAG, "CEM extensions menu reload clear failed: "
                                        + error);
                            }
                            // The reload-required section disappears from
                            // every row once the marker is cleared, and a
                            // reloaded extension rebuilds its toolbar action.
                            refresh(generation, RefreshKind.MODEL, null);
                            ExtensionActionButtons.notifyStateChanged();
                        }
                    });
        }
    }

    /**
     * Upstream onAllowExtensionClicked()/onDismissExtensionClicked() act on a
     * native host access request. The runtime has no host tab, so its
     * PermissionsManager never produces requests and the request list is
     * always empty; these are unreachable and must not fabricate a grant.
     */
    void onAllowExtensionClicked(@NonNull String extensionId) {
        Log.w(TAG, "CEM extensions menu allow-request is unavailable: the runtime"
                + " has no host tab access request for " + extensionId);
    }

    void onDismissExtensionClicked(@NonNull String extensionId) {
        Log.w(TAG, "CEM extensions menu dismiss-request is unavailable: the runtime"
                + " has no host tab access request for " + extensionId);
    }

    void destroy() {
        mDestroyed = true;
        mGeneration++;
    }

    private ExtensionsDataSource.ToggleCallback actionMutationCallback(
            @NonNull String extensionId, @NonNull String what) {
        final int generation = mGeneration;
        return new ExtensionsDataSource.ToggleCallback() {
            @Override
            public void onResult(boolean ok, String error) {
                if (!ok) {
                    Log.w(TAG, "CEM extensions menu " + what + " failed: " + error);
                }
                // Site access mutations are per action upstream, so the
                // observer gets onActionUpdated(index) instead of the coarse
                // onModelChanged(); this keeps an open site permissions page
                // open and refreshed. The toolbar button state (visible /
                // enabled) follows the same mutation.
                refresh(generation, RefreshKind.ACTION, extensionId);
                ExtensionActionButtons.notifyStateChanged();
            }
        };
    }

    /**
     * The native observer's notification kinds. Upstream's JNI callbacks are
     * fine-grained; the IPC bridge re-reads one snapshot and then reports the
     * equivalent kind.
     */
    private enum RefreshKind { MODEL, ACTION, PINNED, SHOW_REQUESTS }

    private void refresh(RefreshKind kind, @Nullable String extensionId) {
        refresh(mGeneration, kind, extensionId);
    }

    private void refresh(final int generation, final RefreshKind kind,
                         @Nullable final String extensionId) {
        if (mDestroyed) {
            return;
        }
        final String url = mUrlSupplier.currentUrl();
        // The snapshot is computed for one tab document. Capture which document
        // that was, so an answer delivered after Chrome committed a new one is
        // not painted over the current tab.
        final HostTabContext requestedContext = HostTabBridge.activeTabContext();
        mDataSource.menuState(url, new ExtensionsDataSource.MenuCallback() {
            @Override
            public void onResult(@Nullable ExtensionsDataSource.MenuState state,
                                 String error) {
                if (mDestroyed || generation != mGeneration) {
                    return;
                }
                HostTabContext current = HostTabBridge.activeTabContext();
                if (requestedContext == null || current == null) {
                    // The request or the answer has no live tab identity. The
                    // snapshot cannot be proven to belong to the open menu, so
                    // it is not painted; a later refresh will try again.
                    Log.w(TAG, "CEM extensions menu state dropped: no tab identity");
                    return;
                }
                HostTabContext.Identity identity =
                        requestedContext.documentIdentity(current);
                if (identity == HostTabContext.Identity.DIFFERENT) {
                    refresh(mGeneration, kind, extensionId);
                    return;
                }
                if (state == null) {
                    Log.w(TAG, "CEM extensions menu state unavailable: " + error);
                    return;
                }
                // UNKNOWN is not document-level authority: the snapshot may be
                // painted (it is display only), but every document-scoped
                // mutation re-checks and refuses it.
                mModelContext = identity == HostTabContext.Identity.SAME
                        ? requestedContext : null;
                mUrl = state.url;
                mOrigin = state.origin;
                mEntries = state.entries;
                mSiteSettings = state.siteSettings;
                mOptionalSection = state.optionalSection;
                mHostAccessRequests = state.hostAccessRequests;

                if (!mReady) {
                    mReady = true;
                    mObserver.onReady();
                    return;
                }
                switch (kind) {
                    case ACTION: {
                        int index = indexOf(extensionId);
                        if (index >= 0) {
                            mObserver.onActionUpdated(index);
                        } else {
                            mObserver.onModelChanged();
                        }
                        break;
                    }
                    case PINNED:
                        mObserver.onPinnedActionsChanged();
                        break;
                    case SHOW_REQUESTS:
                        mObserver.onShowHostAccessRequestsInToolbarChanged(extensionId);
                        break;
                    case MODEL:
                    default:
                        mObserver.onModelChanged();
                        break;
                }
            }
        });
    }

    private int indexOf(@Nullable String extensionId) {
        if (extensionId == null) {
            return -1;
        }
        for (int i = 0; i < mEntries.size(); i++) {
            if (mEntries.get(i).id.equals(extensionId)) {
                return i;
            }
        }
        return -1;
    }
}
