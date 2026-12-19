// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.engine;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import org.cem.loader.capability.HostIdentity;
import org.cem.loader.capability.CapabilityIds;
import org.cem.loader.host.HostTabBridge;
import org.cem.loader.compatibility.HostFingerprint;
import org.cem.loader.host.HostIdentityFactory;
import org.cem.loader.host.HostInterfaceManifest;
import org.cem.loader.ipc.IpcPeer;
import org.cem.loader.ipc.binder.BinderIpcTransport;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Client side of the official-Chrome -> engine-host attachment.
 *
 * <p>This replaces the old "load the engine .so into Chrome" path. The engine
 * lives in its own app process with its own Profile, threads, V8 and storage;
 * the only thing that crosses is the framed IPC protocol. The bridge:
 *
 * <ol>
 *   <li>checks the pinned engine package is installed and its signer matches
 *       the module's pin;
 *   <li>binds the explicit service action with the package constrained;
 *   <li>builds the Binder transport and starts the HELLO handshake with the
 *       complete host identity and the required capability list;
 *   <li>reports the negotiated session to the caller.
 * </ol>
 *
 * <p>Default is refusal: no pin, wrong signer, bind failure, handshake failure
 * or timeout all end without a usable peer. Nothing is cached across a process
 * death; the engine's session store decides whether a resume token is valid.
 */
public final class EngineBridge {

    private static final String TAG = "CEM";
    private static final ExecutorService HOST_READS = Executors.newSingleThreadExecutor();

    public interface Listener {
        void onConnected(IpcPeer peer, HostIdentity identity, HostFingerprint fingerprint);

        void onFailure(IpcPeer failedPeer, String reason);
    }

    private final Context context;
    private final HostIdentity identity;
    private final HostFingerprint fingerprint;
    private final EngineHostConfig config;
    private final List<String> requiredCapabilities;
    private final Listener listener;
    private final long timeoutMs;

    private final DelegatingTransport transportRef = new DelegatingTransport();
    /** The raw Binder transport; needed for popup Surface/input transfers. */
    private volatile BinderIpcTransport binderTransport;
    private final IpcPeer peer;
    private boolean bound;
    /** The handshake completed and onConnected was delivered. */
    private boolean connected;
    /** A failure was already delivered; no second one may follow. */
    private boolean failureDelivered;
    /** close() was called by the owner; peer closure is not a failure. */
    private boolean closingByOwner;
    private Handler handler;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            synchronized (EngineBridge.this) {
                if (failureDelivered || closingByOwner || connected) {
                    return;
                }
            }
            try {
                // The inverse direction (engine -> this peer) is authenticated
                // too: the callback binder accepts only this UID. A negative
                // value would refuse every delivery, so an unresolvable UID is
                // a connection failure rather than an unverified callback.
                int engineUid = context.getPackageManager()
                        .getApplicationInfo(config.packageName, 0).uid;
                BinderIpcTransport transport =
                        new BinderIpcTransport(service, peer, engineUid);
                boolean rejected;
                synchronized (EngineBridge.this) {
                    rejected = failureDelivered || closingByOwner || binderTransport != null;
                    if (!rejected) {
                        binderTransport = transport;
                        transportRef.setDelegate(transport);
                    }
                }
                if (rejected) {
                    transport.close();
                    return;
                }
                peer.setHandshakeListener(new IpcPeer.HandshakeListener() {
                    @Override
                    public void onHandshakeComplete(String sessionId, long generation,
                                                    java.util.Map<String, String> caps) {
                        synchronized (EngineBridge.this) {
                            if (failureDelivered || closingByOwner || connected) {
                                return;
                            }
                            connected = true;
                        }
                        cancelTimeout();
                        Log.i(TAG, "CEM engine session " + sessionId + " gen=" + generation
                                + " caps=" + caps.size());
                        listener.onConnected(peer, identity, fingerprint);
                    }

                    @Override
                    public void onHandshakeFailed(org.cem.loader.ipc.IpcException error) {
                        failed("handshake failed: " + error.code + ": " + error.getMessage());
                    }
                });
                peer.startClient(identity, requiredCapabilities);
            } catch (Throwable t) {
                failed("cannot start engine session: " + t);
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            failed("engine service disconnected");
        }

        @Override
        public void onBindingDied(ComponentName name) {
            failed("engine service binding died");
        }
    };

    /**
     * Forwards to the Binder transport once the connection exists.
     *
     * <p>The peer needs its transport at construction, while the Binder
     * transport's callback needs the peer. This indirection breaks the cycle
     * without creating a second peer whose callback binding would be wrong.
     */
    private static final class DelegatingTransport implements
            org.cem.loader.ipc.IpcTransport {
        private volatile org.cem.loader.ipc.IpcTransport delegate;

        void setDelegate(org.cem.loader.ipc.IpcTransport value) {
            this.delegate = value;
        }

        @Override
        public void send(byte[] frame) throws IOException {
            org.cem.loader.ipc.IpcTransport target = delegate;
            if (target == null) {
                throw new IOException("engine binder not connected yet");
            }
            target.send(frame);
        }

        @Override
        public void close() {
            org.cem.loader.ipc.IpcTransport target = delegate;
            if (target != null) {
                target.close();
            }
        }

        @Override
        public String describe() {
            org.cem.loader.ipc.IpcTransport target = delegate;
            return target == null ? "pending" : target.describe();
        }
    }

    public EngineBridge(Context context, HostIdentity identity, HostFingerprint fingerprint,
                        EngineHostConfig config, List<String> requiredCapabilities,
                        Listener listener, long timeoutMs) {
        this.context = context.getApplicationContext();
        this.identity = identity;
        this.fingerprint = fingerprint;
        this.config = config;
        this.requiredCapabilities = requiredCapabilities;
        this.listener = listener;
        this.timeoutMs = Math.max(1000, timeoutMs);
        // A peer is needed before the binder arrives because the callback
        // transport needs somewhere to deliver frames. It is not replaced; the
        // delegating transport is pointed at the real Binder in
        // onServiceConnected, so one peer spans bind arrival and handshake.
        this.peer = new IpcPeer(IpcPeer.Role.CLIENT, transportRef,
                config.engineBuildId, config.protocolVersion,
                new org.cem.loader.ipc.IpcScheduler.Default());
        // Some snapshot requests also need an authenticated CDP frame tree.
        // Only the Java model read runs on the UI thread.
        peer.setDispatchExecutor(HOST_READS)
                .allowHostRequest(CapabilityIds.HOST_TAB_SNAPSHOT,
                        (method, params, token) -> HostTabBridge.queryTabs(peer, token, params))
                .allowHostRequest(CapabilityIds.HOST_EXTENSION_TAB_CREATE,
                        (method, params, token) -> HostTabBridge.createExtensionTab(peer, token, params));
        // A session that completed its handshake has no pending request to
        // notice the engine's death; without this the bridge would report a
        // live session forever. The listener turns peer closure into the same
        // failure path a failed bind takes.
        this.peer.setClosedListener(new IpcPeer.ClosedListener() {
            @Override
            public void onClosed(String reason) {
                // Reaches failed() after a completed handshake too: a dead
                // engine is a failure of an otherwise established session, and
                // the owner must invalidate its provider and reconnect.
                failed("engine peer closed: " + reason);
            }
        });
    }

    /** Starts the bind/handshake. Must not be called on the UI thread. */
    public void connect() {
        if (!identity.complete()) {
            failed("host identity incomplete: " + identity.missingFields());
            return;
        }
        if (!packagePinned()) {
            failed("engine host package is not installed with the pinned signer");
            return;
        }
        synchronized (this) {
            handler = new Handler(Looper.getMainLooper());
        }
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                failed("engine bind/handshake timed out", true);
            }
        }, timeoutMs);
        Intent intent = new Intent(config.action).setPackage(config.packageName);
        // The runtime is a separate package, so the system does not apply
        // Chrome's per-app locale/theme to it. Hand the host UI configuration
        // to the service before it starts its native runtime; the page then
        // renders with the same language and light/dark choice as Chrome.
        try {
            intent.putExtra("chromorph_locale",
                    java.util.Locale.getDefault().toLanguageTag());
            int nightMode = context.getResources().getConfiguration().uiMode
                    & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
            intent.putExtra("chromorph_night_mode",
                    nightMode == android.content.res.Configuration.UI_MODE_NIGHT_YES);
        } catch (Throwable t) {
            Log.w(TAG, "Could not pass host locale/theme to the engine: " + t);
        }
        boolean ok;
        try {
            ok = context.bindService(intent, connection, Context.BIND_AUTO_CREATE);
        } catch (Throwable t) {
            failed("bindService threw: " + t);
            return;
        }
        boolean abandoned;
        synchronized (this) {
            bound = ok;
            abandoned = failureDelivered || closingByOwner;
        }
        if (abandoned) {
            unbind();
            return;
        }
        if (!ok) {
            failed("bindService returned false for " + config.packageName);
        }
    }

    public synchronized IpcPeer peer() {
        return peer;
    }

    /**
     * The raw Binder transport, used by the grafted popup UI to transfer the
     * host Surface and input events outside the JSON frame protocol. Null
     * before the service connection exists or after the bridge was closed.
     */
    public BinderIpcTransport binderTransport() {
        return binderTransport;
    }

    public void close(String reason) {
        synchronized (this) {
            if (closingByOwner || failureDelivered) {
                return;
            }
            closingByOwner = true;
        }
        cancelTimeout();
        if (peer != null) {
            peer.close(reason);
        }
        unbind();
    }

    private void failed(String reason) {
        failed(reason, false);
    }

    private void failed(String reason, boolean timeout) {
        synchronized (this) {
            if (failureDelivered || closingByOwner || (timeout && connected)) {
                return;
            }
            failureDelivered = true;
        }
        cancelTimeout();
        Log.w(TAG, "CEM engine bridge: " + reason);
        if (peer != null) {
            peer.close(reason);
        }
        unbind();
        listener.onFailure(peer, reason);
    }

    private void cancelTimeout() {
        Handler h;
        synchronized (this) {
            h = handler;
        }
        if (h != null) {
            h.removeCallbacksAndMessages(null);
        }
    }

    private void unbind() {
        boolean wasBound;
        synchronized (this) {
            wasBound = bound;
            bound = false;
            binderTransport = null;
        }
        if (wasBound) {
            try {
                context.unbindService(connection);
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * Checks the engine package exists and its signer certificate matches the
     * module's pin. Visibility failures are reported as a failure, not assumed
     * away.
     */
    private boolean packagePinned() {
        try {
            String signer = HostIdentityFactory.signerDigest(context, config.packageName);
            if (signer == null) {
                Log.w(TAG, "CEM engine host " + config.packageName
                        + " is absent or its signer is unreadable");
                return false;
            }
            if (!signer.equals(config.signerSha256)) {
                Log.w(TAG, "CEM engine host signer mismatch: " + signer
                        + " != " + config.signerSha256);
                return false;
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "CEM cannot verify engine host package", t);
            return false;
        }
    }
}
