// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.ui;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;

import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;

import org.cem.loader.capability.CapabilityIds;
import org.cem.loader.engine.HostAttachment;
import org.cem.loader.host.ExtensionsUrl;
import org.cem.loader.ipc.IpcException;
import org.cem.loader.ipc.IpcPeer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@link ExtensionsDataSource} backed by the engine-host IPC session.
 *
 * <p>Requests run on a dedicated daemon thread: {@code IpcPeer.requestBlocking}
 * must never run on the UI thread, and the menu opens on the UI thread. The
 * engine call is the existing {@code engine.extension.list}; this class adds no
 * new engine surface. A missing peer or a failed request yields an empty list
 * plus an error string, never an invented row.
 */
public final class IpcExtensionsDataSource implements ExtensionsDataSource {

    private static final String TAG = "CEM";
    private static final long REQUEST_TIMEOUT_MS = 5_000;
    /**
     * IME/editing/accessibility requests are interactive: they answer a UI
     * gesture or an InputConnection callback, so a slow runtime must fail the
     * one request instead of freezing input. A queued interaction is bounded by
     * {@link RemotePageChannel}, not by this timeout.
     */
    private static final long INTERACTION_TIMEOUT_MS = 1_500;
    /** Upstream reload re-adds the extension asynchronously; the menu waits this long. */
    private static final long RELOAD_SETTLE_TIMEOUT_MS = 5_000;
    private static final long RELOAD_POLL_INTERVAL_MS = 100;

    private static final ExecutorService EXECUTOR =
            Executors.newSingleThreadExecutor(new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "cem-extensions-menu");
                    t.setDaemon(true);
                    return t;
                }
            });

    /**
     * The toolbar polls every few seconds; a slow action-state read must not
     * queue behind (or ahead of) an explicit menu open or click. Both
     * executors still serialise their own requests, so the shared
     * {@link IpcPeer} sees no new concurrency pattern.
     */
    private static final ExecutorService ACTION_EXECUTOR =
            Executors.newSingleThreadExecutor(new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "cem-toolbar-actions");
                    t.setDaemon(true);
                    return t;
                }
            });

    /**
     * Popup open/state/close. Separate from the menu and action executors so a
     * 100 ms state poll cannot delay an explicit menu open or toolbar refresh;
     * the popup controller keeps at most one poll in flight.
     */
    private static final ExecutorService POPUP_EXECUTOR =
            Executors.newSingleThreadExecutor(new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "cem-extension-popup");
                    t.setDaemon(true);
                    return t;
                }
            });

    /**
     * Extensions menu snapshots and mutations. A separate serial executor keeps
     * the menu's state reads from queueing behind toolbar action polls; the
     * shared {@link IpcPeer} still sees only one request at a time per executor.
     */
    private static final ExecutorService MENU_EXECUTOR =
            Executors.newSingleThreadExecutor(new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "cem-extensions-menu-state");
                    t.setDaemon(true);
                    return t;
                }
            });

    /**
     * Remote-page IME, editing and accessibility requests. Kept off the
     * popup-state poll and the URL-navigation path: an IME commit must not
     * queue behind a 120 ms state poll, and a page navigation must not wait
     * for text input.
     */
    private static final ExecutorService INTERACTION_EXECUTOR =
            Executors.newSingleThreadExecutor(new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "cem-page-interaction");
                    t.setDaemon(true);
                    return t;
                }
            });

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    /** The engine session whose page-navigation event is subscribed. */
    private static volatile IpcPeer sPageEventPeer;

    public static synchronized void onEngineDetached(IpcPeer peer) {
        if (sPageEventPeer == peer) sPageEventPeer = null;
        ExtensionsTabPage.onPeerRetired(peer);
    }

    private static boolean currentEvent(IpcPeer peer) {
        return peer == sPageEventPeer && peer == HostAttachment.peer();
    }

    /**
     * Subscribes the attached host session to the management page's committed
     * route events.
     *
     * <p>The page is a runtime WebContents whose router moves with
     * {@code history.pushState}; those same-document entries never reach the
     * official Chrome tab on their own. The runtime publishes each committed
     * main-frame URL under the live page id, and {@link ExtensionsTabGraft}
     * mirrors it into the tab's own navigation history. Subscription is
     * per-session; a reconnect installs it again on the new peer.
     */
    public static void onEngineAttached(@NonNull final IpcPeer peer) {
        synchronized (IpcExtensionsDataSource.class) {
            if (sPageEventPeer == peer) {
                return;
            }
            sPageEventPeer = peer;
        }
        try {
            peer.subscribe(CapabilityIds.EVENT_EXTENSION_PROMPT,
                    (event, data) -> {
                        if (currentEvent(peer)) ExtensionPackageInstaller.prompt(peer, data);
                    });
            peer.subscribe(CapabilityIds.EVENT_EXTENSIONS_PAGE_NAVIGATION,
                    new IpcPeer.EventListener() {
                        @Override
                        public void onEvent(String event, Map<String, Object> data) {
                            if (!currentEvent(peer)) return;
                            Object pageId = data.get("popup_id");
                            Object url = data.get("url");
                            if (pageId instanceof String && url instanceof String) {
                                // Entry identity is the runtime's stable
                                // NavigationEntry unique id; index/count are
                                // only a positional cross-check, never the
                                // identity. An old runtime that reports no id
                                // degrades to -1 and is handled as unmapped.
                                boolean sameDocument =
                                        Boolean.TRUE.equals(data.get("same_document"));
                                ExtensionsTabGraft.onRuntimePageNavigation(peer,
                                        (String) pageId, (String) url,
                                        intValue(data.get("entry_id"), -1),
                                        intValue(data.get("entry_index"), -1),
                                        intValue(data.get("entry_count"), 0),
                                        sameDocument,
                                        Boolean.TRUE.equals(data.get("replaced")),
                                        Boolean.TRUE.equals(data.get("reload")));
                                // A new document invalidates the host IME
                                // mirror, selection ActionMode and AX cache;
                                // the runtime's own generation number is
                                // carried so the host aligns by value and
                                // never double-counts a commit it already
                                // learned from an interaction response.
                                Object generation = data.get("document_generation");
                                RemotePageBridge.onRuntimeNavigation(peer,
                                        (String) pageId, sameDocument,
                                        generation instanceof Number
                                                ? ((Number) generation).longValue()
                                                : -1L);
                            }
                        }
                    });
            Log.i(TAG, "CEM extensions page navigation subscribed: session="
                    + peer.sessionId());
        } catch (Throwable t) {
            synchronized (IpcExtensionsDataSource.class) {
                if (sPageEventPeer == peer) {
                    sPageEventPeer = null;
                }
            }
            Log.w(TAG, "CEM extensions page navigation subscription failed: " + t);
        }
        try {
            long generation = peer.generation();
            peer.subscribe(CapabilityIds.EVENT_TOOLBAR_CHANGED, (event, data) -> {
                if (data.isEmpty() && peer == sPageEventPeer && peer == HostAttachment.peer()
                        && peer.isActive() && generation == peer.generation()) {
                    ExtensionActionButtons.notifyStateChanged();
                }
            });
            ExtensionActionButtons.notifyStateChanged();
        } catch (Throwable unavailable) {
            Log.w(TAG, "CEM toolbar change subscription unavailable");
        }
        // IME show/hide and text/selection/composition changes come from the
        // page's real ImeAdapter wrapper. The subscription is independent of
        // the navigation one: losing one event stream must not disable the
        // other capability.
        try {
            peer.subscribe(CapabilityIds.EVENT_EXTENSIONS_PAGE_INTERACTION,
                    new IpcPeer.EventListener() {
                        @Override
                        public void onEvent(String event, Map<String, Object> data) {
                            if (currentEvent(peer)) RemotePageBridge.onRuntimeInteraction(peer, data);
                        }
                    });
            Log.i(TAG, "CEM page interaction subscribed: session="
                    + peer.sessionId());
        } catch (Throwable t) {
            Log.w(TAG, "CEM page interaction subscription failed: " + t);
        }
    }

    @Override
    public void menuState(@NonNull final String url, @NonNull final MenuCallback callback) {
        final AtomicBoolean delivered = new AtomicBoolean(false);
        MENU_EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                MenuState state = null;
                String error = null;
                try {
                    IpcPeer peer = HostAttachment.peer();
                    if (peer == null) {
                        error = "engine not attached";
                    } else {
                        Map<String, Object> params = new LinkedHashMap<>();
                        params.put("op", "state");
                        params.put("url", url);
                        Map<String, Object> response = peer.requestBlocking(
                                CapabilityIds.ENGINE_EXTENSIONS_MENU,
                                params, REQUEST_TIMEOUT_MS);
                        if (Boolean.FALSE.equals(response.get("ok"))) {
                            error = errorString(response, "engine.extensions.menu state failed");
                        } else {
                            state = parseMenuState(response);
                        }
                    }
                } catch (Throwable t) {
                    error = t.getClass().getSimpleName() + ": " + t.getMessage();
                    Log.w(TAG, "CEM extensions menu state failed: " + t);
                }
                final MenuState result = state;
                final String failure = error;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (delivered.compareAndSet(false, true)) {
                            callback.onResult(result, failure);
                        }
                    }
                });
            }
        });
    }

    @Override
    public void menuSiteAccess(@NonNull final String id, @NonNull final String url,
                               @NonNull final String origin, final int siteAccess,
                               @NonNull ToggleCallback callback) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("op", "site_access");
        params.put("id", id);
        params.put("url", url);
        params.put("origin", origin);
        params.put("site_access", Integer.valueOf(siteAccess));
        menuCommand(params, callback);
    }

    @Override
    public void menuToggleSiteAccess(@NonNull final String id, @NonNull final String url,
                                     @NonNull final String origin, final boolean isOn,
                                     @NonNull ToggleCallback callback) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("op", "toggle");
        params.put("id", id);
        params.put("url", url);
        params.put("origin", origin);
        params.put("is_on", Boolean.valueOf(isOn));
        menuCommand(params, callback);
    }

    @Override
    public void menuSiteSetting(@NonNull final String url, @NonNull final String origin,
                                final boolean allow, @NonNull ToggleCallback callback) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("op", "site_setting");
        params.put("url", url);
        params.put("origin", origin);
        params.put("allow", Boolean.valueOf(allow));
        menuCommand(params, callback);
    }

    @Override
    public void menuShowRequests(@NonNull final String id, final boolean show,
                                 @NonNull ToggleCallback callback) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("op", "show_requests");
        params.put("id", id);
        params.put("show", Boolean.valueOf(show));
        menuCommand(params, callback);
    }

    @Override
    public void menuClearReload(@NonNull final String url, @NonNull final String origin,
                                @NonNull ToggleCallback callback) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("op", "reload");
        params.put("url", url);
        params.put("origin", origin);
        menuCommand(params, callback);
    }

    @Override
    public void menuPin(@NonNull final String id, final boolean pinned,
                        @NonNull ToggleCallback callback) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("op", "pin");
        params.put("id", id);
        params.put("pinned", Boolean.valueOf(pinned));
        menuCommand(params, callback);
    }

    /** Dispatches one menu mutation on the menu executor. */
    private void menuCommand(@NonNull final Map<String, Object> params,
                             @NonNull final ToggleCallback callback) {
        final AtomicBoolean delivered = new AtomicBoolean(false);
        MENU_EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                String error = null;
                try {
                    IpcPeer peer = HostAttachment.peer();
                    if (peer == null) {
                        error = "engine not attached";
                    } else {
                        Map<String, Object> response = peer.requestBlocking(
                                CapabilityIds.ENGINE_EXTENSIONS_MENU,
                                params, REQUEST_TIMEOUT_MS);
                        ok = !Boolean.FALSE.equals(response.get("ok"));
                        if (!ok) {
                            error = errorString(response, "engine.extensions.menu failed");
                        }
                    }
                } catch (Throwable t) {
                    error = t.getClass().getSimpleName() + ": " + t.getMessage();
                    Log.w(TAG, "CEM extensions menu command failed: " + t);
                }
                final boolean result = ok;
                final String failure = error;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (delivered.compareAndSet(false, true)) {
                            callback.onResult(result, failure);
                        }
                    }
                });
            }
        });
    }

    @NonNull
    private static String errorString(@NonNull Map<String, Object> response,
                                      @NonNull String fallback) {
        Object detail = response.get("detail");
        if (detail instanceof String && !((String) detail).isEmpty()) {
            return (String) detail;
        }
        Object error = response.get("error");
        return error instanceof String && !((String) error).isEmpty()
                ? (String) error : fallback;
    }

    @NonNull
    private static MenuState parseMenuState(@NonNull Map<String, Object> response) {
        List<MenuEntry> entries = new ArrayList<>();
        Object rawEntries = response.get("entries");
        if (rawEntries instanceof List) {
            for (Object row : (List<?>) rawEntries) {
                if (!(row instanceof Map)) {
                    continue;
                }
                MenuEntry entry = parseMenuEntry((Map<?, ?>) row);
                if (entry != null) {
                    entries.add(entry);
                }
            }
        }

        ExtensionsMenuTypes.SiteSettingsState siteSettings = null;
        Object rawSiteSettings = response.get("site_settings");
        if (rawSiteSettings instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) rawSiteSettings;
            Object rawToggle = map.get("toggle");
            ExtensionsMenuTypes.ControlState toggle = rawToggle instanceof Map
                    ? parseControlState((Map<?, ?>) rawToggle)
                    : new ExtensionsMenuTypes.ControlState(
                            ExtensionsMenuTypes.ControlState.Status.HIDDEN,
                            "", "", "", false, null);
            siteSettings = new ExtensionsMenuTypes.SiteSettingsState(
                    stringValue(map.get("label"), ""),
                    Boolean.TRUE.equals(map.get("has_tooltip")),
                    toggle);
        }

        List<ExtensionsMenuTypes.HostAccessRequest> requests = new ArrayList<>();
        Object rawRequests = response.get("host_access_requests");
        if (rawRequests instanceof List) {
            for (Object row : (List<?>) rawRequests) {
                if (!(row instanceof Map)) {
                    continue;
                }
                Map<?, ?> map = (Map<?, ?>) row;
                Object id = map.get("extension_id");
                if (!(id instanceof String)) {
                    continue;
                }
                requests.add(new ExtensionsMenuTypes.HostAccessRequest(
                        (String) id,
                        stringValue(map.get("extension_name"), (String) id),
                        decodeBitmap(map.get("icon_png_base64"))));
            }
        }

        return new MenuState(
                stringValue(response.get("url"), ""),
                stringValue(response.get("origin"), ""),
                entries,
                siteSettings,
                intValue(response.get("optional_section"),
                        ExtensionsMenuTypes.OptionalSectionType.NONE),
                requests);
    }

    @Nullable
    private static MenuEntry parseMenuEntry(@NonNull Map<?, ?> map) {
        Object rawId = map.get("id");
        if (!(rawId instanceof String) || ((String) rawId).isEmpty()) {
            return null;
        }
        String id = (String) rawId;
        String origin = stringValue(map.get("origin"), "");
        ExtensionsMenuTypes.ControlState actionButton =
                parseControlStateFor(map.get("action_button"));
        ExtensionsMenuTypes.ControlState contextMenuButton =
                parseControlStateFor(map.get("context_menu_button"));
        ExtensionsMenuTypes.ControlState siteAccessToggle =
                parseControlStateFor(map.get("site_access_toggle"));
        ExtensionsMenuTypes.ControlState sitePermissionsButton =
                parseControlStateFor(map.get("site_permissions_button"));
        ExtensionsMenuTypes.MenuEntryState state =
                new ExtensionsMenuTypes.MenuEntryState(
                        id, actionButton, contextMenuButton, siteAccessToggle,
                        sitePermissionsButton,
                        Boolean.TRUE.equals(map.get("is_enterprise")), origin);

        ExtensionsMenuTypes.ExtensionSitePermissionsState sitePermissions = null;
        Object rawSitePermissions = map.get("site_permissions");
        if (rawSitePermissions instanceof Map) {
            Map<?, ?> permissions = (Map<?, ?>) rawSitePermissions;
            sitePermissions = new ExtensionsMenuTypes.ExtensionSitePermissionsState(
                    stringValue(permissions.get("extension_name"), ""),
                    decodeBitmap(permissions.get("icon_png_base64")),
                    parseControlStateFor(permissions.get("on_click")),
                    parseControlStateFor(permissions.get("on_site")),
                    parseControlStateFor(permissions.get("on_all_sites")),
                    parseControlStateFor(permissions.get("show_requests_toggle")),
                    stringValue(permissions.get("origin"), origin));
        }

        return new MenuEntry(
                id,
                Boolean.TRUE.equals(map.get("has_action")),
                Boolean.TRUE.equals(map.get("has_popup")),
                state,
                sitePermissions);
    }

    @NonNull
    private static ExtensionsMenuTypes.ControlState parseControlStateFor(Object value) {
        if (value instanceof Map) {
            return parseControlState((Map<?, ?>) value);
        }
        return new ExtensionsMenuTypes.ControlState(
                ExtensionsMenuTypes.ControlState.Status.HIDDEN, "", "", "", false, null);
    }

    @NonNull
    private static ExtensionsMenuTypes.ControlState parseControlState(@NonNull Map<?, ?> map) {
        return new ExtensionsMenuTypes.ControlState(
                intValue(map.get("status"), ExtensionsMenuTypes.ControlState.Status.HIDDEN),
                stringValue(map.get("text"), ""),
                stringValue(map.get("accessible_name"), ""),
                stringValue(map.get("tooltip_text"), ""),
                Boolean.TRUE.equals(map.get("is_on")),
                decodeBitmap(map.get("icon_png_base64")));
    }

    @Nullable
    private static Bitmap decodeBitmap(Object encoded) {
        if (!(encoded instanceof String) || ((String) encoded).isEmpty()) {
            return null;
        }
        try {
            byte[] png = Base64.decode((String) encoded, Base64.DEFAULT);
            return BitmapFactory.decodeByteArray(png, 0, png.length);
        } catch (Throwable t) {
            Log.w(TAG, "CEM extensions menu icon decode failed: " + t);
            return null;
        }
    }

    @Override
    public void list(@NonNull Callback callback) {
        final AtomicBoolean delivered = new AtomicBoolean(false);
        EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                List<Entry> entries = Collections.emptyList();
                String error = null;
                try {
                    IpcPeer peer = HostAttachment.peer();
                    if (peer == null) {
                        error = "engine not attached";
                    } else {
                        Map<String, Object> response = peer.requestBlocking(
                                CapabilityIds.ENGINE_EXTENSION_LIST,
                                new LinkedHashMap<String, Object>(), REQUEST_TIMEOUT_MS);
                        if (Boolean.FALSE.equals(response.get("ok"))) {
                            Object value = response.get("error");
                            error = value instanceof String ? (String) value
                                    : "engine.extension.list failed";
                        } else {
                            entries = parse(response);
                        }
                    }
                } catch (Throwable t) {
                    error = t.getClass().getSimpleName() + ": " + t.getMessage();
                    Log.w(TAG, "CEM extensions menu list failed: " + t);
                }
                final List<Entry> result = entries;
                final String failure = error;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (delivered.compareAndSet(false, true)) {
                            callback.onResult(result, failure);
                        }
                    }
                });
            }
        });
    }

    @Override
    public void actions(@NonNull ActionCallback callback) {
        final AtomicBoolean delivered = new AtomicBoolean(false);
        ACTION_EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                List<Action> actions = Collections.emptyList();
                String error = null;
                try {
                    IpcPeer peer = HostAttachment.peer();
                    if (peer == null) {
                        error = "engine not attached";
                    } else {
                        Map<String, Object> response = peer.requestBlocking(
                                CapabilityIds.ENGINE_EXTENSION_LIST,
                                new LinkedHashMap<String, Object>(), REQUEST_TIMEOUT_MS);
                        if (Boolean.FALSE.equals(response.get("ok"))) {
                            Object value = response.get("error");
                            error = value instanceof String ? (String) value
                                    : "engine.extension.list failed";
                        } else {
                            List<Action> found = new ArrayList<>();
                            List<Entry> candidates = parse(response);
                            // Upstream's toolbar order is the pinned pref's
                            // order (extensions.pinned_extensions), not the
                            // registry's enumeration order.
                            Collections.sort(candidates, (a, b) ->
                                    Integer.compare(a.pinnedIndex, b.pinnedIndex));
                            for (Entry entry : candidates) {
                                // Upstream's toolbar paints exactly the pinned
                                // actions ExtensionPrefs lists; unpinned ones
                                // stay reachable through the extensions menu.
                                if (!entry.enabled || !entry.hasAction
                                        || !entry.pinned) {
                                    continue;
                                }
                                // Only extensions whose real
                                // ExtensionActionManager entry exists need the
                                // per-action state read; the list already
                                // carries has_action from the runtime.
                                try {
                                    Map<String, Object> params = new LinkedHashMap<>();
                                    params.put("op", "get");
                                    params.put("id", entry.id);
                                    Map<String, Object> answer = peer.requestBlocking(
                                            CapabilityIds.ENGINE_EXTENSION_ACTION,
                                            params, REQUEST_TIMEOUT_MS);
                                    if (Boolean.FALSE.equals(answer.get("ok"))) {
                                        continue;
                                    }
                                    Object raw = answer.get("action");
                                    if (raw instanceof Map) {
                                        found.add(parseAction(entry.id,
                                                (Map<?, ?>) raw));
                                    }
                                } catch (Throwable t) {
                                    Log.w(TAG, "CEM toolbar action state failed for "
                                            + entry.id + ": " + t);
                                }
                            }
                            actions = found;
                        }
                    }
                } catch (Throwable t) {
                    error = t.getClass().getSimpleName() + ": " + t.getMessage();
                    Log.w(TAG, "CEM toolbar actions failed: " + t);
                }
                final List<Action> result = actions;
                final String failure = error;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (delivered.compareAndSet(false, true)) {
                            callback.onResult(result, failure);
                        }
                    }
                });
            }
        });
    }

    @Override
    public void clickAction(@NonNull String id, @NonNull ToggleCallback callback) {
        final AtomicBoolean delivered = new AtomicBoolean(false);
        EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                String error = null;
                try {
                    IpcPeer peer = HostAttachment.peer();
                    if (peer == null) {
                        error = "engine not attached";
                    } else {
                        Map<String, Object> params = new LinkedHashMap<>();
                        params.put("op", "click");
                        params.put("id", id);
                        Map<String, Object> response = peer.requestBlocking(
                                CapabilityIds.ENGINE_EXTENSION_ACTION,
                                params, REQUEST_TIMEOUT_MS);
                        ok = !Boolean.FALSE.equals(response.get("ok"));
                        if (!ok) {
                            Object value = response.get("error");
                            error = value instanceof String ? (String) value
                                    : "engine.extension.action click failed";
                        }
                    }
                } catch (Throwable t) {
                    error = t.getClass().getSimpleName() + ": " + t.getMessage();
                    Log.w(TAG, "CEM toolbar action click failed: " + t);
                }
                final boolean result = ok;
                final String failure = error;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (delivered.compareAndSet(false, true)) {
                            callback.onResult(result, failure);
                        }
                    }
                });
            }
        });
    }

    @Override
    public void setEnabled(@NonNull String id, boolean enabled,
                           @NonNull ToggleCallback callback) {
        management(enabled ? CapabilityIds.ENGINE_EXTENSION_ENABLE
                : CapabilityIds.ENGINE_EXTENSION_DISABLE, id, callback);
    }

    @Override
    public void uninstall(@NonNull String id, @NonNull ToggleCallback callback) {
        management(CapabilityIds.ENGINE_EXTENSION_UNINSTALL, id, callback);
    }

    @Override
    public void reload(@NonNull final String id, final boolean expectEnabled,
                       @NonNull final ToggleCallback callback) {
        final AtomicBoolean delivered = new AtomicBoolean(false);
        EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                String error = null;
                try {
                    IpcPeer peer = HostAttachment.peer();
                    if (peer == null) {
                        error = "engine not attached";
                    } else {
                        Map<String, Object> params = new LinkedHashMap<>();
                        params.put("id", id);
                        Map<String, Object> response = peer.requestBlocking(
                                CapabilityIds.ENGINE_EXTENSION_RELOAD,
                                params, REQUEST_TIMEOUT_MS);
                        ok = !Boolean.FALSE.equals(response.get("ok"));
                        if (!ok) {
                            error = stringValue(response.get("error"),
                                    stringValue(response.get("detail"),
                                            "engine.extension.reload failed"));
                        } else if (!awaitSettled(peer, id, expectEnabled)) {
                            // Reload is asynchronous in the runtime: the
                            // registrar unloads and re-adds from disk. Report
                            // failure if the row did not come back.
                            ok = false;
                            error = "extension did not settle after reload";
                        }
                    }
                } catch (Throwable t) {
                    error = t.getClass().getSimpleName() + ": " + t.getMessage();
                    Log.w(TAG, "CEM extensions menu reload failed: " + t);
                }
                final boolean result = ok;
                final String failure = error;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (delivered.compareAndSet(false, true)) {
                            callback.onResult(result, failure);
                        }
                    }
                });
            }
        });
    }

    /** Polls {@code engine.extension.get} until the row is back in its pre-reload state. */
    private static boolean awaitSettled(@NonNull IpcPeer peer, @NonNull String id,
                                        boolean expectEnabled) throws Exception {
        final long deadline = SystemClock.uptimeMillis() + RELOAD_SETTLE_TIMEOUT_MS;
        while (SystemClock.uptimeMillis() < deadline) {
            Thread.sleep(RELOAD_POLL_INTERVAL_MS);
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("id", id);
            Map<String, Object> got = peer.requestBlocking(
                    CapabilityIds.ENGINE_EXTENSION_GET, params, REQUEST_TIMEOUT_MS);
            Object raw = got.get("extension");
            if (raw instanceof Map) {
                Object enabled = ((Map<?, ?>) raw).get("enabled");
                if (enabled instanceof Boolean && ((Boolean) enabled) == expectEnabled) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Shared management request. The runtime answers `ok=false` plus either a
     * typed `error` or a human-readable `detail`, so both are surfaced.
     */
    private void management(@NonNull final String method, @NonNull final String id,
                            @NonNull final ToggleCallback callback) {
        final AtomicBoolean delivered = new AtomicBoolean(false);
        EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                String error = null;
                try {
                    IpcPeer peer = HostAttachment.peer();
                    if (peer == null) {
                        error = "engine not attached";
                    } else {
                        Map<String, Object> params = new LinkedHashMap<>();
                        params.put("id", id);
                        Map<String, Object> response = peer.requestBlocking(
                                method, params, REQUEST_TIMEOUT_MS);
                        ok = !Boolean.FALSE.equals(response.get("ok"));
                        if (!ok) {
                            error = stringValue(response.get("error"),
                                    stringValue(response.get("detail"),
                                            method + " failed"));
                        }
                    }
                } catch (Throwable t) {
                    error = t.getClass().getSimpleName() + ": " + t.getMessage();
                    Log.w(TAG, "CEM extensions menu " + method + " failed: " + t);
                }
                final boolean result = ok;
                final String failure = error;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (delivered.compareAndSet(false, true)) {
                            callback.onResult(result, failure);
                        }
                    }
                });
            }
        });
    }

    @Override
    public void openPopup(@NonNull final String id,
                          @NonNull final PopupCallback callback) {
        final AtomicBoolean delivered = new AtomicBoolean(false);
        final IpcPeer peer = HostAttachment.peer();
        POPUP_EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                Popup popup = null;
                String error = null;
                try {
                    if (peer == null || peer != HostAttachment.peer()) {
                        error = "engine not attached";
                    } else {
                        Map<String, Object> params = new LinkedHashMap<>();
                        params.put("op", "open");
                        params.put("id", id);
                        Map<String, Object> response = peer.requestBlocking(
                                CapabilityIds.ENGINE_EXTENSION_POPUP,
                                params, REQUEST_TIMEOUT_MS);
                        if (Boolean.FALSE.equals(response.get("ok"))) {
                            Object value = response.get("detail");
                            error = value instanceof String ? (String) value
                                    : "engine.extension.popup open failed";
                        } else {
                            Object popupId = response.get("popup_id");
                            if (!(popupId instanceof String)
                                    || ((String) popupId).isEmpty()) {
                                error = "engine returned no popup id";
                            } else {
                                popup = new Popup((String) popupId, id,
                                        stringValue(response.get("url"), ""),
                                        intValue(response.get("width"), 25),
                                        intValue(response.get("height"), 25));
                            }
                        }
                    }
                } catch (Throwable t) {
                    error = t.getClass().getSimpleName() + ": " + t.getMessage();
                    Log.w(TAG, "CEM extension popup open failed: " + t);
                }
                final Popup result = popup;
                final String failure = error;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (delivered.compareAndSet(false, true)) {
                            if (peer != HostAttachment.peer()) {
                                callback.onResult(null, "engine session retired");
                                return;
                            }
                            callback.onResult(result, failure);
                        }
                    }
                });
            }
        });
    }

    // A burst of content-script traffic can exhaust the receiver's request
    // slots before dispatch. Retry only this read on the original connection.
    private static Map<String, Object> readPopupState(
            IpcPeer peer, Map<String, Object> params) throws IpcException {
        final long generation = peer.generation();
        for (int attempt = 0; ; attempt++) {
            try {
                return peer.requestBlocking(CapabilityIds.ENGINE_EXTENSION_POPUP,
                        params, REQUEST_TIMEOUT_MS);
            } catch (IpcException failure) {
                if (failure.code != IpcException.Code.BACKPRESSURE || attempt >= 2) {
                    throw failure;
                }
                try {
                    Thread.sleep(40L << attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IpcException(IpcException.Code.CANCELLED, "interrupted");
                }
                if (peer != HostAttachment.peer() || peer.isClosed()
                        || generation != peer.generation()) {
                    throw failure;
                }
            }
        }
    }

    @Override
    public void popupState(@NonNull final String popupId,
                           @NonNull final PopupStateCallback callback) {
        final AtomicBoolean delivered = new AtomicBoolean(false);
        final IpcPeer peer = HostAttachment.peer();
        POPUP_EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                boolean loaded = false;
                boolean closed = false;
                boolean rendererVerified = false;
                String rendererOrigin = "";
                String rendererSiteUrl = "";
                int width = 25;
                int height = 25;
                String error = null;
                try {
                    if (peer == null || peer != HostAttachment.peer()) {
                        error = "engine not attached";
                    } else {
                        Map<String, Object> params = new LinkedHashMap<>();
                        params.put("op", "state");
                        params.put("popup_id", popupId);
                        Map<String, Object> response = readPopupState(peer, params);
                        if (Boolean.FALSE.equals(response.get("ok"))) {
                            Object value = response.get("detail");
                            error = value instanceof String ? (String) value
                                    : "engine.extension.popup state failed";
                        } else {
                            loaded = Boolean.TRUE.equals(response.get("loaded"));
                            closed = Boolean.TRUE.equals(response.get("closed"));
                            rendererVerified = Boolean.TRUE.equals(
                                    response.get("renderer_verified"));
                            Object rawOrigin = response.get("renderer_origin");
                            if (rawOrigin instanceof String) {
                                rendererOrigin = (String) rawOrigin;
                            }
                            Object rawSiteUrl = response.get("renderer_site_url");
                            if (rawSiteUrl instanceof String) {
                                rendererSiteUrl = (String) rawSiteUrl;
                            }
                            width = intValue(response.get("width"), width);
                            height = intValue(response.get("height"), height);
                        }
                    }
                } catch (Throwable t) {
                    error = t.getClass().getSimpleName() + ": " + t.getMessage();
                    Log.w(TAG, "CEM extension popup state failed: " + t);
                }
                final boolean loadedResult = loaded;
                final boolean closedResult = closed;
                final boolean rendererVerifiedResult = rendererVerified;
                final String rendererOriginResult = rendererOrigin;
                final String rendererSiteUrlResult = rendererSiteUrl;
                final int widthResult = width;
                final int heightResult = height;
                final String failure = error;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (delivered.compareAndSet(false, true)) {
                            if (peer != HostAttachment.peer()) {
                                callback.onResult(false, true, 0, 0, false, "", "",
                                        "engine session retired");
                                return;
                            }
                            callback.onResult(loadedResult, closedResult,
                                    widthResult, heightResult, rendererVerifiedResult,
                                    rendererOriginResult, rendererSiteUrlResult,
                                    failure);
                        }
                    }
                });
            }
        });
    }

    @Override
    public void remotePageRequest(@NonNull final String capability,
                                  @NonNull final String pageId,
                                  @NonNull final Map<String, Object> op,
                                  @NonNull final RemotePageCallback callback) {
        final AtomicBoolean delivered = new AtomicBoolean(false);
        final Map<String, Object> request = new LinkedHashMap<>(op);
        request.put("popup_id", pageId);
        final IpcPeer owner = HostAttachment.peer();
        INTERACTION_EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                Map<String, Object> result = null;
                String error = null;
                try {
                    if (owner == null || owner != HostAttachment.peer()) {
                        error = "engine not attached";
                    } else {
                        Map<String, Object> response = owner.requestBlocking(
                                capability, request, INTERACTION_TIMEOUT_MS);
                        if (Boolean.FALSE.equals(response.get("ok"))) {
                            Object value = response.get("detail");
                            error = value instanceof String ? (String) value
                                    : "page interaction failed";
                        } else {
                            result = response;
                        }
                    }
                } catch (Throwable t) {
                    error = t.getClass().getSimpleName() + ": " + t.getMessage();
                    Log.w(TAG, "CEM page interaction failed: " + t);
                }
                final Map<String, Object> success = result;
                final String failure = error;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (delivered.compareAndSet(false, true)) {
                            if (owner != HostAttachment.peer()) {
                                callback.onResult(null, "engine session retired");
                                return;
                            }
                            callback.onResult(success, failure);
                        }
                    }
                });
            }
        });
    }

    @Override
    public void closePopup(@NonNull final String popupId) {
        final IpcPeer peer = HostAttachment.peer();
        POPUP_EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    if (peer == null || peer != HostAttachment.peer()) {
                        return;
                    }
                    Map<String, Object> params = new LinkedHashMap<>();
                    params.put("op", "close");
                    params.put("popup_id", popupId);
                    peer.requestBlocking(CapabilityIds.ENGINE_EXTENSION_POPUP,
                            params, REQUEST_TIMEOUT_MS);
                } catch (Throwable t) {
                    Log.w(TAG, "CEM extension popup close failed: " + t);
                }
            }
        });
    }

    @NonNull
    private static Action parseAction(@NonNull String id, @NonNull Map<?, ?> map) {
        String title = stringValue(map.get("title"), id);
        String badge = stringValue(map.get("badge_text"), "");
        Bitmap icon = null;
        Object encoded = map.get("icon_png_base64");
        if (encoded instanceof String && !((String) encoded).isEmpty()) {
            try {
                byte[] png = Base64.decode((String) encoded, Base64.DEFAULT);
                icon = BitmapFactory.decodeByteArray(png, 0, png.length);
            } catch (Throwable t) {
                Log.w(TAG, "CEM toolbar icon decode failed for " + id + ": " + t);
            }
        }
        return new Action(
                id,
                title,
                badge,
                Boolean.TRUE.equals(map.get("has_popup")),
                icon,
                intValue(map.get("badge_background_color"), 0),
                intValue(map.get("badge_text_color"), 0),
                Boolean.TRUE.equals(map.get("has_badge_background_color")),
                Boolean.TRUE.equals(map.get("has_badge_text_color")));
    }

    @NonNull
    private static String stringValue(Object value, @NonNull String fallback) {
        return value instanceof String ? (String) value : fallback;
    }

    private static int intValue(Object value, int fallback) {
        return value instanceof Number ? ((Number) value).intValue() : fallback;
    }

    @NonNull
    private static List<Entry> parse(@NonNull Map<String, Object> response) {
        List<Entry> entries = new ArrayList<>();
        Object raw = response.get("extensions");
        if (!(raw instanceof List)) {
            return entries;
        }
        for (Object row : (List<?>) raw) {
            if (!(row instanceof Map)) {
                continue;
            }
            Map<?, ?> map = (Map<?, ?>) row;
            Object id = map.get("id");
            if (!(id instanceof String) || ((String) id).isEmpty()) {
                continue;
            }
            Object name = map.get("name");
            Object version = map.get("version");
            entries.add(new Entry(
                    (String) id,
                    name instanceof String && !((String) name).isEmpty()
                            ? (String) name : (String) id,
                    version instanceof String ? (String) version : "",
                    Boolean.TRUE.equals(map.get("enabled")),
                    Boolean.TRUE.equals(map.get("has_action")),
                    Boolean.TRUE.equals(map.get("has_popup")),
                    Boolean.TRUE.equals(map.get("pinned")),
                    intValue(map.get("pinned_index"), -1),
                    stringList(map.get("api_permissions")),
                    stringList(map.get("host_permissions"))));
        }
        return entries;
    }

    @Override
    public void openExtensionsPage(@NonNull final String pageUrl,
                                   @Nullable final String ticket,
                                   @NonNull final PageCallback callback) {
        // Runtime boundary: the host tab navigates the registered
        // chrome-native://extensions URL, while the upstream ExtensionsUI
        // inside the engine only understands chrome://extensions.
        final String requestedUrl = ExtensionsUrl.toRuntimeUrl(pageUrl);
        final AtomicBoolean delivered = new AtomicBoolean(false);
        final IpcPeer peer = HostAttachment.peer();
        POPUP_EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                Page page = null;
                String error = null;
                try {
                    if (peer == null || peer != HostAttachment.peer()) {
                        error = "engine not attached";
                    } else {
                        Map<String, Object> params = new LinkedHashMap<>();
                        params.put("op", "open");
                        params.put("url", requestedUrl);
                        if (ticket != null) params.put("document_ticket", ticket);
                        Map<String, Object> response = peer.requestBlocking(
                                CapabilityIds.ENGINE_EXTENSIONS_PAGE,
                                params, REQUEST_TIMEOUT_MS);
                        if (Boolean.FALSE.equals(response.get("ok"))) {
                            Object value = response.get("detail");
                            error = value instanceof String ? (String) value
                                    : "engine.extensions.page open failed";
                        } else {
                            Object pageId = response.get("popup_id");
                            if (!(pageId instanceof String)
                                    || ((String) pageId).isEmpty()) {
                                error = "engine returned no page id";
                            } else {
                                page = new Page((String) pageId,
                                        stringValue(response.get("url"),
                                                "chrome://extensions/"));
                            }
                        }
                    }
                } catch (Throwable t) {
                    error = t.getClass().getSimpleName() + ": " + t.getMessage();
                    Log.w(TAG, "CEM extensions page open failed: " + t);
                }
                final Page result = page;
                final String failure = error;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (delivered.compareAndSet(false, true)) {
                            if (peer != HostAttachment.peer()) {
                                callback.onResult(null, "engine session retired");
                                return;
                            }
                            callback.onResult(result, failure);
                        }
                    }
                });
            }
        });
    }

    @Override
    public void navigatePage(@NonNull final String pageId,
                             @NonNull final String pageUrl,
                             final int runtimeEntryId,
                             final long navigationSeq,
                             @NonNull final PageCallback callback) {
        final String requestedUrl = ExtensionsUrl.toRuntimeUrl(pageUrl);
        final AtomicBoolean delivered = new AtomicBoolean(false);
        final IpcPeer peer = HostAttachment.peer();
        POPUP_EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                Page page = null;
                String error = null;
                try {
                    if (peer == null || peer != HostAttachment.peer()) {
                        error = "engine not attached";
                    } else {
                        Map<String, Object> params = new LinkedHashMap<>();
                        params.put("op", "navigate");
                        params.put("popup_id", pageId);
                        params.put("url", requestedUrl);
                        // The runtime reaches this exact NavigationEntry id via
                        // GoToIndex; -1 means the host entry has no runtime
                        // counterpart and the URL is loaded as a new document.
                        params.put("entry_id", runtimeEntryId);
                        params.put("seq", navigationSeq);
                        Map<String, Object> response = peer.requestBlocking(
                                CapabilityIds.ENGINE_EXTENSIONS_PAGE,
                                params, REQUEST_TIMEOUT_MS);
                        if (Boolean.FALSE.equals(response.get("ok"))) {
                            Object value = response.get("detail");
                            error = value instanceof String ? (String) value
                                    : "engine.extensions.page navigate failed";
                        } else {
                            page = new Page(pageId,
                                    stringValue(response.get("url"),
                                            requestedUrl));
                        }
                    }
                } catch (Throwable t) {
                    error = t.getClass().getSimpleName() + ": " + t.getMessage();
                    Log.w(TAG, "CEM extensions page navigate failed: " + t);
                }
                final Page result = page;
                final String failure = error;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (delivered.compareAndSet(false, true)) {
                            if (peer != HostAttachment.peer()) {
                                callback.onResult(null, "engine session retired");
                                return;
                            }
                            callback.onResult(result, failure);
                        }
                    }
                });
            }
        });
    }

    @Override
    public void closePage(@NonNull final String pageId) {
        final IpcPeer peer = HostAttachment.peer();
        POPUP_EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    if (peer == null || peer != HostAttachment.peer()) {
                        return;
                    }
                    Map<String, Object> params = new LinkedHashMap<>();
                    params.put("op", "close");
                    params.put("popup_id", pageId);
                    peer.requestBlocking(CapabilityIds.ENGINE_EXTENSIONS_PAGE,
                            params, REQUEST_TIMEOUT_MS);
                } catch (Throwable t) {
                    Log.w(TAG, "CEM extensions page close failed: " + t);
                }
            }
        });
    }

    @Override
    public void reloadPage(@NonNull final String pageId,
                           @NonNull final PageCallback callback) {
        final AtomicBoolean delivered = new AtomicBoolean(false);
        final IpcPeer peer = HostAttachment.peer();
        POPUP_EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                Page page = null;
                String error = null;
                try {
                    if (peer == null || peer != HostAttachment.peer()) {
                        error = "engine not attached";
                    } else {
                        Map<String, Object> params = new LinkedHashMap<>();
                        params.put("op", "reload");
                        params.put("popup_id", pageId);
                        Map<String, Object> response = peer.requestBlocking(
                                CapabilityIds.ENGINE_EXTENSIONS_PAGE,
                                params, REQUEST_TIMEOUT_MS);
                        if (Boolean.FALSE.equals(response.get("ok"))) {
                            Object value = response.get("detail");
                            error = value instanceof String ? (String) value
                                    : "engine.extensions.page reload failed";
                        } else {
                            page = new Page(pageId, "");
                        }
                    }
                } catch (Throwable t) {
                    error = t.getClass().getSimpleName() + ": " + t.getMessage();
                    Log.w(TAG, "CEM extensions page reload failed: " + t);
                }
                final Page result = page;
                final String failure = error;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (delivered.compareAndSet(false, true)) {
                            if (peer != HostAttachment.peer()) {
                                callback.onResult(null, "engine session retired");
                                return;
                            }
                            callback.onResult(result, failure);
                        }
                    }
                });
            }
        });
    }

    @Override
    public void pageState(@NonNull final String pageId,
                          @NonNull final PageStateCallback callback) {
        final AtomicBoolean delivered = new AtomicBoolean(false);
        final IpcPeer peer = HostAttachment.peer();
        POPUP_EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                boolean loaded = false;
                boolean closed = false;
                String title = "";
                String error = null;
                try {
                    if (peer == null || peer != HostAttachment.peer()) {
                        error = "engine not attached";
                    } else {
                        Map<String, Object> params = new LinkedHashMap<>();
                        params.put("op", "state");
                        params.put("popup_id", pageId);
                        Map<String, Object> response = peer.requestBlocking(
                                CapabilityIds.ENGINE_EXTENSIONS_PAGE,
                                params, REQUEST_TIMEOUT_MS);
                        if (Boolean.FALSE.equals(response.get("ok"))) {
                            Object value = response.get("detail");
                            error = value instanceof String ? (String) value
                                    : "engine.extensions.page state failed";
                        } else {
                            loaded = Boolean.TRUE.equals(response.get("loaded"));
                            closed = Boolean.TRUE.equals(response.get("closed"));
                            title = stringValue(response.get("title"), "");
                        }
                    }
                } catch (Throwable t) {
                    error = t.getClass().getSimpleName() + ": " + t.getMessage();
                    Log.w(TAG, "CEM extensions page state failed: " + t);
                }
                final boolean loadedResult = loaded;
                final boolean closedResult = closed;
                final String titleResult = title;
                final String failure = error;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (delivered.compareAndSet(false, true)) {
                            if (peer != HostAttachment.peer()) {
                                callback.onResult(false, true, "", "engine session retired");
                                return;
                            }
                            callback.onResult(loadedResult, closedResult,
                                    titleResult, failure);
                        }
                    }
                });
            }
        });
    }

    @NonNull
    private static List<String> stringList(Object value) {
        List<String> strings = new ArrayList<>();
        if (value instanceof List) {
            for (Object item : (List<?>) value) {
                if (item instanceof String) {
                    strings.add((String) item);
                }
            }
        }
        return strings;
    }
}
