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

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * Bound service that exposes the engine over the versioned IPC protocol.
 *
 * <p>The service is deliberately thin: each binding owns one
 * {@link EngineBinder} (transport + per-transaction authentication), one
 * {@link IpcPeer} in the SERVER role (handshake, capability negotiation,
 * requests, backpressure) and one {@link EngineRuntime}. All engine truth
 * comes from the runtime.
 *
 * <p>One protocol session per binding: a peer that reached {@code CLOSED} can
 * never re-enter {@code AWAITING_HELLO}, so {@link #onBind} creates a fresh
 * pair on every call. That is the actual Android contract — {@code onBind} is
 * invoked on each {@code bindService} — and it keeps two hosts (for example a
 * stable and a beta Chrome) on two independent sessions instead of letting the
 * second silently replace the first one's callback. {@link #onUnbind} is only
 * called when <em>every</em> client has disconnected; it closes the sessions
 * as a safety net, and the next binding starts over.
 *
 * <p>Session resume works across binder rebinding: every peer shares one
 * {@link IpcPeer.ResumeStore}, so a HELLO that presents a live resume token is
 * answered with the same session id at the next generation. The token is only
 * valid inside this process; a service restart deliberately starts every
 * session over rather than resurrecting state it no longer has.
 */
public final class EngineIpcService extends Service {

    private static final String TAG = "CEMEngine";

    /** Bound to this service instance; accessed under {@code this} only. */
    private final Set<EngineBinder> binders = new LinkedHashSet<>();
    private final IpcPeer.ResumeStore resumeStore = new IpcPeer.MemoryResumeStore();
    private EngineRuntime runtime;
    private AuthPolicy authPolicy;
    private ExecutorService dispatcher;
    private boolean closed;

    @Override
    public void onCreate() {
        super.onCreate();
        runtime = EngineRuntimeFactory.create(this);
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
        return startSession();
    }

    private EngineBinder startSession() {
        final AuthPolicy policy = authPolicy;
        EngineBinder binder = new EngineBinder(new EngineBinder.PeerVerifier() {
            @Override
            public IpcPeer.Authenticator.Decision verify(int uid) {
                return policy.verify(uid);
            }
        });
        IpcPeer peer = new IpcPeer(IpcPeer.Role.SERVER, binder,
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
                .setResumeStore(resumeStore)
                .setHandshakeTimeoutMs(10000);
        // Default deny for events until the runtime produces them.
        peer.setSubscriptionPolicy(new IpcPeer.SubscriptionPolicy() {
            @Override
            public boolean canSubscribe(String event) {
                return false;
            }
        });
        binder.bind(peer);
        binders.add(binder);
        try {
            peer.startServer();
            Log.i(TAG, "CEM engine IPC server awaiting HELLO; build="
                    + EngineHostInfo.ENGINE_BUILD_ID + "; sessions=" + binders.size());
        } catch (IpcException e) {
            Log.e(TAG, "CEM engine IPC server cannot start", e);
        }
        return binder;
    }

    @Override
    public synchronized boolean onUnbind(Intent intent) {
        // Only called after the last client unbound. Close every session so a
        // later binding cannot inherit a peer whose transport is gone; the
        // next onBind creates fresh ones. Returning true makes Android call
        // onRebind before the next onBind; onRebind itself has no work to do.
        closeSessions("all clients unbound");
        return true;
    }

    @Override
    public synchronized void onRebind(Intent intent) {
        // Android calls this before onBind when a client returns after a full
        // unbind. Sessions are created in onBind; nothing may be reused here.
        Log.i(TAG, "CEM engine IPC rebind");
    }

    @Override
    public synchronized void onDestroy() {
        closed = true;
        closeSessions("service destroyed");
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

    private void closeSessions(String reason) {
        for (EngineBinder binder : binders) {
            binder.close();
        }
        binders.clear();
    }
}
