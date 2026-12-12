// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.ui;

import android.os.Handler;
import android.os.Looper;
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

    private static final ExecutorService EXECUTOR =
            Executors.newSingleThreadExecutor(new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "cem-extensions-menu");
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
    public void setEnabled(@NonNull String id, boolean enabled,
                           @NonNull ToggleCallback callback) {
        final AtomicBoolean delivered = new AtomicBoolean(false);
        final String method = enabled
                ? CapabilityIds.ENGINE_EXTENSION_ENABLE
                : CapabilityIds.ENGINE_EXTENSION_DISABLE;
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
                            Object value = response.get("error");
                            error = value instanceof String ? (String) value
                                    : method + " failed";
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
                    Boolean.TRUE.equals(map.get("enabled"))));
        }
        return entries;
    }
}
