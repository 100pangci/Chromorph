// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.enginehost;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Parcelable;
import android.os.RemoteException;
import android.util.Log;
import android.view.Surface;

import org.cem.loader.capability.CapabilityIds;
import org.cem.loader.ipc.IpcException;
import org.cem.loader.ipc.IpcPeer;
import org.cem.loader.ipc.binder.BinderIpcTransport;
import org.cem.loader.ipc.binder.EngineBinder;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * Bound service that exposes the engine over the versioned IPC protocol.
 *
 * <p>The service is deliberately thin: each client UID owns one
 * {@link EngineBinder} (transport + per-transaction authentication), one
 * {@link IpcPeer} in the SERVER role (handshake, capability negotiation,
 * requests, backpressure) and one {@link EngineRuntime}. All engine truth
 * comes from the runtime.
 *
 * <p>Sessions are keyed by caller UID, because Android calls
 * {@link #onBind} once per service instance even when several processes bind
 * concurrently: every client then transacts on the same returned {@link Binder}.
 * The router handed to clients dispatches each transaction to the session
 * registered for its caller's UID, so two clients (for example the official
 * Chrome's in-process loader and a device-acceptance driver) each get their own
 * handshake and callback instead of one silently replacing the other's.
 *
 * <p>One protocol session per client registration: a peer that reached
 * {@code CLOSED} can never re-enter {@code AWAITING_HELLO}. A new registration
 * from a UID closes that UID's previous session and starts over, which also
 * covers a host that reconnects after a process restart. This keeps two hosts
 * (for example a stable and a beta Chrome) on independent sessions.
 * {@link #onUnbind} is only called when <em>every</em> client has
 * disconnected; it closes all sessions, and the next registration starts
 * over.
 *
 * <p>Session resume works across binder rebinding: every peer shares one
 * {@link IpcPeer.ResumeStore}, so a HELLO that presents a live resume token is
 * answered with the same session id at the next generation. The token is only
 * valid inside this process; a service restart deliberately starts every
 * session over rather than resurrecting state it no longer has.
 */
public class EngineIpcService extends Service {

    private static final String TAG = "CEMEngine";

    /**
     * Client sessions by caller UID; accessed under {@code this} only. The map
     * is bounded by the ACL-approved packages, and a re-registration replaces
     * its UID's entry.
     */
    private final Map<Integer, EngineBinder> sessions = new LinkedHashMap<>();
    private final IpcPeer.ResumeStore resumeStore = new IpcPeer.MemoryResumeStore();
    private final RouterBinder router = new RouterBinder();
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
        return router;
    }

    /**
     * Routes every client transaction to the session for its calling UID.
     *
     * <p>Android delivers concurrent clients the same binder returned by
     * {@link #onBind}, so authentication and session selection must happen
     * here, per transaction. Registration is the only transaction that may
     * create a session, and only after {@link AuthPolicy} allows the caller;
     * other transactions are refused until the caller registered. Each
     * {@link EngineBinder} still authenticates every transaction it handles,
     * so the per-UID dispatch never widens the trust boundary.
     */
    private final class RouterBinder extends Binder {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            int uid = Binder.getCallingUid();
            if (code == BinderIpcTransport.CODE_REGISTER) {
                IpcPeer.Authenticator.Decision decision = authPolicy.verify(uid);
                if (decision == null || !decision.allowed) {
                    return refuse(code, reply, EngineBinder.STATUS_DENIED);
                }
                EngineBinder created;
                EngineBinder previous;
                synchronized (EngineIpcService.this) {
                    if (closed) {
                        return refuse(code, reply, EngineBinder.STATUS_DENIED);
                    }
                    created = startSession(uid);
                    previous = sessions.put(uid, created);
                }
                if (previous != null) {
                    // A re-registration from the same UID starts a new protocol
                    // session; the old callback must not keep a stale peer.
                    previous.close();
                }
                return created.dispatch(code, data, reply, flags);
            }
            EngineBinder session;
            synchronized (EngineIpcService.this) {
                if (closed) {
                    return refuse(code, reply, EngineBinder.STATUS_DENIED);
                }
                session = sessions.get(uid);
            }
            if (session == null) {
                return refuse(code, reply, EngineBinder.STATUS_NOT_REGISTERED);
            }
            return session.dispatch(code, data, reply, flags);
        }

        /**
         * Answers without touching protocol state. The status is encoded for
         * the transactions whose success value is {@code STATUS_OK} (frames,
         * popup surface, popup input); {@code CODE_REGISTER} and
         * {@code CODE_UNREGISTER} answer 0 on refusal, the same encoding
         * {@link EngineBinder} uses.
         */
        private boolean refuse(int code, Parcel reply, int status) {
            if (reply != null) {
                reply.writeNoException();
                boolean statusReply = code == BinderIpcTransport.CODE_SEND
                        || code == BinderIpcTransport.CODE_ATTACH_SURFACE
                        || code == BinderIpcTransport.CODE_POPUP_INPUT;
                reply.writeInt(statusReply ? status : 0);
            }
            return true;
        }
    }

    /** Select by Binder UID and the signer's ACL decision, never HELLO fields. */
    protected synchronized IpcPeer authenticatedPeer(String packageName) {
        if (closed) return null;
        IpcPeer match = null;
        for (Map.Entry<Integer, EngineBinder> entry : sessions.entrySet()) {
            int uid = entry.getKey();
            IpcPeer.Authenticator.Decision decision = authPolicy.verify(uid);
            IpcPeer peer = entry.getValue().peer();
            if (decision != null && decision.allowed && peer != null && peer.isActive()
                    && (packageName + "/uid" + uid).equals(decision.peerLabel)) {
                if (match != null) return null;
                match = peer;
            }
        }
        return match;
    }

    /** Each authenticated registration owns its own request-handler state. */
    protected IpcPeer.Handler createSessionHandler(IpcPeer peer) {
        return new EngineRequestHandler(runtime);
    }

    private EngineBinder startSession(int uid) {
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
        peer.setHandler(createSessionHandler(peer));
        // Default deny for events. Host-facing events are the package
        // confirmation request (the runtime cannot draw a dialog itself, so
        // the decision is made by official Chrome and returned through
        // ENGINE_EXTENSIONS_CONFIRM on the authenticated session), the
        // management page's committed navigation URLs (the host tab mirrors
        // them into its own navigation history), and the page interaction
        // state produced by the real ImeAdapter/accessibility tree that the
        // host mirrors into its InputConnection and AX provider.
        peer.setSubscriptionPolicy(new IpcPeer.SubscriptionPolicy() {
            @Override
            public boolean canSubscribe(String event) {
                return (CapabilityIds.EVENT_TOOLBAR_CHANGED.equals(event)
                        && peer == authenticatedPeer("com.android.chrome"))
                        || CapabilityIds.EVENT_EXTENSION_PROMPT.equals(event)
                        || CapabilityIds.EVENT_EXTENSION_UNINSTALL_CONFIRM.equals(event)
                        || CapabilityIds.EVENT_EXTENSIONS_PAGE_NAVIGATION.equals(event)
                        || CapabilityIds.EVENT_EXTENSIONS_PAGE_INTERACTION.equals(event);
            }
        });
        binder.bind(peer);
        // Non-JSON host objects (popup Surface/input) are authenticated by the
        // same EngineBinder transaction path before they reach this sink.
        final EngineRuntime sessionRuntime = runtime;
        binder.setPopupSink(new EngineBinder.PopupSink() {
            @Override
            public boolean attachPopupSurface(String popupId, Surface surface,
                                              int width, int height) {
                return sessionRuntime.attachPopupSurface(popupId, surface, width, height);
            }

            @Override
            public boolean popupInput(String popupId, int kind, Parcelable event) {
                return sessionRuntime.popupInput(popupId, kind, event);
            }
        });
        try {
            peer.startServer();
            Log.i(TAG, "CEM engine IPC server awaiting HELLO; build="
                    + buildId + "; uid=" + uid);
        } catch (IpcException e) {
            Log.e(TAG, "CEM engine IPC server cannot start", e);
        }
        return binder;
    }

    /**
     * Publishes one engine-to-host event to every active session that
     * subscribed to it. Returns whether at least one host received it; a
     * runtime that requires a host decision fails closed when this is false.
     *
     * <p>Safe to call from any thread: {@link IpcPeer#publishEvent} is
     * internally synchronized and only records an outbound frame.
     */
    public boolean publishEvent(String event, Map<String, Object> data) {
        if (event == null || event.isEmpty()) {
            return false;
        }
        boolean delivered = false;
        EngineBinder[] current;
        synchronized (this) {
            if (closed || sessions.isEmpty()) {
                return false;
            }
            current = sessions.values().toArray(new EngineBinder[0]);
        }
        for (EngineBinder binder : current) {
            IpcPeer peer = binder.peer();
            if (peer != null) {
                delivered |= peer.publishEvent(event, data);
            }
        }
        return delivered;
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
        for (EngineBinder binder : sessions.values()) {
            binder.close();
        }
        sessions.clear();
    }
}
