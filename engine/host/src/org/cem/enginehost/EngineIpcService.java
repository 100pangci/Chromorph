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
 * never re-enter {@code AWAITING_HELLO}. Android may cache a Binder after
 * {@code onUnbind} and call {@code onRebind} instead of {@code onBind} on the
 * next bind, so this service returns {@code false} from {@code onUnbind}: the
 * cached endpoint is never reused and the next bind creates a fresh pair. This
 * keeps two hosts (for example a stable and a beta Chrome) on independent
 * sessions instead of letting the second silently replace the first one's
 * callback. {@link #onUnbind} is only called when <em>every</em> client has
 * disconnected; it closes the sessions and the next binding starts over.
 *
 * <p>Session resume works across binder rebinding: every peer shares one
 * {@link IpcPeer.ResumeStore}, so a HELLO that presents a live resume token is
 * answered with the same session id at the next generation. The token is only
 * valid inside this process; a service restart deliberately starts every
 * session over rather than resurrecting state it no longer has.
 */
public class EngineIpcService extends Service {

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
        runtime = createRuntime();
        authPolicy = new AuthPolicy(this);
        dispatcher = Executors.newFixedThreadPool(2, new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "cem-engine-ipc");
                t.setDaemon(true);
                return t;
            }
        });
        Log.i(TAG, "CEM engine host started; build=" + engineBuildId());
    }

    /**
     * Creates the runtime this service answers from.
     *
     * <p>The default preserves the Phase 7 engine-host APK behaviour: the
     * build's own {@link EngineRuntimeFactory} selects the embedded native
     * runtime. A derived service that owns a different runtime (the
     * Chromorph extension-runtime APK) overrides this instead of copying the
     * transport, authentication or request routing.
     */
    protected EngineRuntime createRuntime() {
        return EngineRuntimeFactory.create(this);
    }

    /**
     * Build identity presented in HELLO_ACK and used for the protocol peer.
     * The loader pin must name exactly this value.
     */
    protected String engineBuildId() {
        return EngineHostInfo.ENGINE_BUILD_ID;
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
        final String buildId = engineBuildId();
        EngineBinder binder = new EngineBinder(new EngineBinder.PeerVerifier() {
            @Override
            public IpcPeer.Authenticator.Decision verify(int uid) {
                return policy.verify(uid);
            }
        });
        IpcPeer peer = new IpcPeer(IpcPeer.Role.SERVER, binder,
                buildId, EngineHostInfo.PROTOCOL_VERSION, null)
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
                    + buildId + "; sessions=" + binders.size());
        } catch (IpcException e) {
            Log.e(TAG, "CEM engine IPC server cannot start", e);
        }
        return binder;
    }

    @Override
    public synchronized boolean onUnbind(Intent intent) {
        // Only called after the last client unbound. The protocol peer cannot
        // be reset to AWAITING_HELLO, and Android would return this same
        // binder (calling onRebind, not onBind) if we returned true, so a
        // closed endpoint must never be offered again: refuse the cached
        // binder and let the next bind create a fresh session in onBind.
        // A service that was also started (startService) stays alive across
        // the unbind; a bound-only service is destroyed, which is the
        // documented Android lifetime.
        closeSessions("all clients unbound");
        return false;
    }

    @Override
    public synchronized void onRebind(Intent intent) {
        // onUnbind returns false, so Android does not call this. Keep the
        // override as an audit point: a rebind here would mean the cached
        // binder contract changed underneath us.
        Log.w(TAG, "CEM engine IPC unexpected rebind on a closed session");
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
