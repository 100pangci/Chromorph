// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.enginehost;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import android.util.Log;

import org.cem.loader.ipc.IpcException;
import org.cem.loader.ipc.IpcPeer;
import org.cem.loader.ipc.binder.EngineBinder;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * Bound service that exposes the engine over the versioned IPC protocol.
 *
 * <p>The service is deliberately thin: it owns one {@link EngineBinder}
 * (transport + per-transaction authentication), one {@link IpcPeer} in the
 * SERVER role (handshake, capability negotiation, requests, backpressure) and
 * one {@link EngineRuntime}. All engine truth comes from the runtime.
 *
 * <p>Every binding gets a fresh protocol session: once a peer is closed it
 * cannot leave {@code CLOSED}, so {@link #onBind} creates a new pair when the
 * previous client unbound. The binder object identity may change across those
 * cycles; that is fine because the client binds again for each attachment.
 */
public final class EngineIpcService extends Service {

    private static final String TAG = "CEMEngine";

    private EngineBinder binder;
    private IpcPeer peer;
    private EngineRuntime runtime;
    private AuthPolicy authPolicy;
    private ExecutorService dispatcher;
    private boolean closed;

    @Override
    public void onCreate() {
        super.onCreate();
        runtime = AbsentEngineRuntime.detect(this);
        authPolicy = new AuthPolicy(this);
        dispatcher = Executors.newFixedThreadPool(2, new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "cem-engine-ipc");
                t.setDaemon(true);
                return t;
            }
        });
        Log.i(TAG, "CEM engine host started; build=" + EngineHostInfo.ENGINE_BUILD_ID);
    }

    @Override
    public synchronized IBinder onBind(Intent intent) {
        if (intent == null) {
            return null;
        }
        if (closed) {
            return null;
        }
        if (binder == null || peer == null) {
            startSession();
        }
        return binder;
    }

    private void startSession() {
        final AuthPolicy policy = authPolicy;
        binder = new EngineBinder(new EngineBinder.PeerVerifier() {
            @Override
            public IpcPeer.Authenticator.Decision verify(int uid) {
                return policy.verify(uid);
            }
        });
        peer = new IpcPeer(IpcPeer.Role.SERVER, binder,
                EngineHostInfo.ENGINE_BUILD_ID, EngineHostInfo.PROTOCOL_VERSION, null)
                .setHandler(new EngineRequestHandler(runtime))
                .setCapabilitiesSupplier(new IpcPeer.CapabilitiesSupplier() {
                    @Override
                    public java.util.List<java.util.Map<String, Object>> capabilities() {
                        return runtime.capabilities();
                    }
                })
                .setDispatchExecutor(dispatcher)
                .setMaxConcurrentInbound(4)
                .setMaxOutstandingRequests(32)
                .setMaxRequestsPerSecond(100)
                .setHandshakeTimeoutMs(10000);
        // Default deny for events: the runtime does not produce any yet.
        peer.setSubscriptionPolicy(new IpcPeer.SubscriptionPolicy() {
            @Override
            public boolean canSubscribe(String event) {
                return false;
            }
        });
        binder.bind(peer);
        try {
            peer.startServer();
            Log.i(TAG, "CEM engine IPC server awaiting HELLO; build="
                    + EngineHostInfo.ENGINE_BUILD_ID);
        } catch (IpcException e) {
            Log.e(TAG, "CEM engine IPC server cannot start", e);
        }
    }

    @Override
    public synchronized boolean onUnbind(Intent intent) {
        // A new client must handshake against a fresh peer; a closed peer
        // cannot re-enter AWAITING_HELLO.
        closeSession("client unbound");
        return true;
    }

    @Override
    public synchronized void onDestroy() {
        closed = true;
        closeSession("service destroyed");
        EngineRuntime local = runtime;
        if (local != null) {
            local.shutdown();
        }
        ExecutorService executor = dispatcher;
        if (executor != null) {
            executor.shutdown();
        }
        Log.i(TAG, "CEM engine host destroyed");
        super.onDestroy();
    }

    private void closeSession(String reason) {
        IpcPeer local = peer;
        peer = null;
        binder = null;
        if (local != null) {
            local.close(reason);
        }
    }
}