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

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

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
                            for (Entry entry : parse(response)) {
                                if (!entry.enabled || !entry.hasAction) {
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
        POPUP_EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                Popup popup = null;
                String error = null;
                try {
                    IpcPeer peer = HostAttachment.peer();
                    if (peer == null) {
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
                            callback.onResult(result, failure);
                        }
                    }
                });
            }
        });
    }

    @Override
    public void popupState(@NonNull final String popupId,
                           @NonNull final PopupStateCallback callback) {
        final AtomicBoolean delivered = new AtomicBoolean(false);
        POPUP_EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                boolean loaded = false;
                boolean closed = false;
                int width = 25;
                int height = 25;
                String error = null;
                try {
                    IpcPeer peer = HostAttachment.peer();
                    if (peer == null) {
                        error = "engine not attached";
                    } else {
                        Map<String, Object> params = new LinkedHashMap<>();
                        params.put("op", "state");
                        params.put("popup_id", popupId);
                        Map<String, Object> response = peer.requestBlocking(
                                CapabilityIds.ENGINE_EXTENSION_POPUP,
                                params, REQUEST_TIMEOUT_MS);
                        if (Boolean.FALSE.equals(response.get("ok"))) {
                            Object value = response.get("detail");
                            error = value instanceof String ? (String) value
                                    : "engine.extension.popup state failed";
                        } else {
                            loaded = Boolean.TRUE.equals(response.get("loaded"));
                            closed = Boolean.TRUE.equals(response.get("closed"));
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
                final int widthResult = width;
                final int heightResult = height;
                final String failure = error;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (delivered.compareAndSet(false, true)) {
                            callback.onResult(loadedResult, closedResult,
                                    widthResult, heightResult, failure);
                        }
                    }
                });
            }
        });
    }

    @Override
    public void closePopup(@NonNull final String popupId) {
        POPUP_EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    IpcPeer peer = HostAttachment.peer();
                    if (peer == null) {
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
                    stringList(map.get("api_permissions")),
                    stringList(map.get("host_permissions"))));
        }
        return entries;
    }

    @Override
    public void openExtensionsPage(@NonNull final String pageUrl,
                                   @NonNull final PageCallback callback) {
        final String requestedUrl = pageUrl.startsWith("chrome://extensions")
                ? pageUrl : "chrome://extensions/";
        final AtomicBoolean delivered = new AtomicBoolean(false);
        POPUP_EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                Page page = null;
                String error = null;
                try {
                    IpcPeer peer = HostAttachment.peer();
                    if (peer == null) {
                        error = "engine not attached";
                    } else {
                        Map<String, Object> params = new LinkedHashMap<>();
                        params.put("op", "open");
                        params.put("url", requestedUrl);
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
                             @NonNull final PageCallback callback) {
        final String requestedUrl = pageUrl.startsWith("chrome://extensions")
                ? pageUrl : "chrome://extensions/";
        final AtomicBoolean delivered = new AtomicBoolean(false);
        POPUP_EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                Page page = null;
                String error = null;
                try {
                    IpcPeer peer = HostAttachment.peer();
                    if (peer == null) {
                        error = "engine not attached";
                    } else {
                        Map<String, Object> params = new LinkedHashMap<>();
                        params.put("op", "navigate");
                        params.put("popup_id", pageId);
                        params.put("url", requestedUrl);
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
                            callback.onResult(result, failure);
                        }
                    }
                });
            }
        });
    }

    @Override
    public void closePage(@NonNull final String pageId) {
        POPUP_EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    IpcPeer peer = HostAttachment.peer();
                    if (peer == null) {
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
