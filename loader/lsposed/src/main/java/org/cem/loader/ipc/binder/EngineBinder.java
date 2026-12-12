// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.ipc.binder;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Parcelable;
import android.os.RemoteException;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import org.cem.loader.ipc.IpcPeer;
import org.cem.loader.ipc.IpcTransport;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Server-side Binder endpoint exported by the engine host app.
 *
 * <p>Uses the same framed protocol as the JVM-tested peer; Binder is only the
 * pipe. Every transaction authenticates the calling UID before any bytes reach
 * the protocol layer:
 *
 * <ul>
 *   <li>the UID is resolved by the concrete {@link PeerVerifier} to a package
 *       and signer digest;
 *   <li>unknown UIDs, unknown packages and signer mismatches are refused;
 *   <li>a connection must register a callback before it may send frames, and
 *       subsequent frames must come from the same UID;
 *   <li>the engine host additionally declares the service non-exported unless
 *       the device owner grants the explicit permission, so default is deny.
 * </ul>
 *
 * <p>Refusal status codes are per transaction, because the transactions do
 * not share an encoding:
 *
 * <ul>
 *   <li>{@code CODE_REGISTER} answers 1 (accepted) or 0 (refused);
 *   <li>{@code CODE_SEND} answers {@link #STATUS_OK} on success and a typed
 *       non-zero code otherwise — in particular {@link #STATUS_DENIED} for an
 *       unauthenticated caller, so a refusal can never be read as success;
 *   <li>{@code CODE_UNREGISTER} answers 0; a caller that is not the registered
 *       client cannot change the registration, and a refusal there leaks
 *       nothing.
 * </ul>
 *
 * <p>One binder carries at most one client registration. Re-registering from
 * the same UID replaces the callback and invalidates the previous death
 * recipient; a death notification from a replaced callback can never clear
 * the current registration (each registration carries a generation).
 */
public final class EngineBinder extends Binder implements IpcTransport {

    public static final int STATUS_OK = 0;
    /** The caller failed per-transaction authentication. */
    public static final int STATUS_DENIED = 10;
    /** The caller has not registered its callback (or registered another one). */
    public static final int STATUS_NOT_REGISTERED = 11;
    /** The protocol peer exists but has no live session to forward to. */
    public static final int STATUS_NO_SESSION = 12;
    /** The frame was absent or larger than the wire allows. */
    public static final int STATUS_BAD_FRAME = 13;
    /** The caller is authenticated but the runtime refused the auxiliary object. */
    public static final int STATUS_REJECTED = 14;

    /** Resolves a calling UID to an authenticated identity. Must default to deny. */
    public interface PeerVerifier {
        IpcPeer.Authenticator.Decision verify(int uid);
    }

    /**
     * Optional sink for the non-JSON host objects that cannot travel through
     * the framed protocol: the popup output Surface and forwarded input.
     * Authentication and registration have already been checked when these
     * are called.
     */
    public interface PopupSink {
        boolean attachPopupSurface(String popupId, Surface surface, int width,
                                   int height);

        boolean popupInput(String popupId, int kind, Parcelable event);
    }

    private final PeerVerifier verifier;
    private PopupSink popupSink;
    private final ThreadLocal<IpcPeer.Authenticator.Decision> caller =
            new ThreadLocal<>();
    private IpcPeer peer;
    private IBinder clientCallback;
    private IBinder.DeathRecipient clientDeath;
    private int clientUid = -1;
    /** Increments on every successful registration; binds a death to its owner. */
    private long clientGeneration;
    private volatile boolean closed;

    public EngineBinder(PeerVerifier verifier) {
        if (verifier == null) {
            throw new IllegalArgumentException("verifier is required (default deny)");
        }
        this.verifier = verifier;
    }

    /** Installs the popup surface/input sink. May be called before bind. */
    public synchronized void setPopupSink(PopupSink sink) {
        this.popupSink = sink;
    }

    /**
     * The protocol peer bound to this session, or {@code null} before
     * {@link #bind}. The service uses it to publish engine-to-host events
     * (for example the uninstall confirmation request) to a subscribed host.
     */
    public synchronized IpcPeer peer() {
        return peer;
    }

    /** Attaches the protocol peer; this binder's transport is already the sink. */
    public void bind(IpcPeer peer) {
        if (peer == null) {
            throw new IllegalArgumentException("peer is null");
        }
        this.peer = peer;
        peer.setAuthenticator(new IpcPeer.Authenticator() {
            @Override
            public IpcPeer.Authenticator.Decision authenticate(Map<String, Object> hello) {
                IpcPeer.Authenticator.Decision decision = caller.get();
                return decision == null
                        ? IpcPeer.Authenticator.Decision.deny("no authenticated caller")
                        : decision;
            }
        });
    }

    /** True when a client registration currently exists. */
    public synchronized boolean hasClient() {
        return clientCallback != null;
    }

    /**
     * Dispatches a transaction that reached a per-UID router rather than this
     * binder directly.
     *
     * <p>Android calls {@code onBind} once per service instance even when
     * several client processes are connected; every client then transacts on
     * the same {@link Binder}. The engine host routes each transaction to the
     * session registered for the calling UID (see
     * {@code org.cem.enginehost.EngineIpcService}). The direct call preserves
     * the kernel-provided calling UID, so the per-transaction authentication
     * below still sees the real client.
     */
    public boolean dispatch(int code, Parcel data, Parcel reply, int flags)
            throws RemoteException {
        return onTransact(code, data, reply, flags);
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
            throws RemoteException {
        try {
            data.enforceInterface(BinderIpcTransport.DESCRIPTOR);
        } catch (SecurityException e) {
            // A caller that speaks a different interface is refused before
            // any protocol state is touched.
            return false;
        }
        int uid = Binder.getCallingUid();
        IpcPeer.Authenticator.Decision decision = verifier.verify(uid);
        if (decision == null || !decision.allowed) {
            // Deny without touching protocol state. The status code is
            // transaction-specific: a status transaction's success value is 0,
            // so a blanket 0 here would read as success on the client.
            if (reply != null) {
                reply.writeNoException();
                reply.writeInt(hasStatusReply(code) ? STATUS_DENIED : 0);
            }
            return true;
        }
        switch (code) {
            case BinderIpcTransport.CODE_REGISTER:
                return onRegister(uid, data, reply);
            case BinderIpcTransport.CODE_SEND:
                return onSend(uid, decision, data, reply);
            case BinderIpcTransport.CODE_UNREGISTER:
                return onUnregister(uid, data, reply);
            case BinderIpcTransport.CODE_ATTACH_SURFACE:
                return onAttachSurface(uid, data, reply);
            case BinderIpcTransport.CODE_POPUP_INPUT:
                return onPopupInput(uid, data, reply);
            default:
                return false;
        }
    }

    /** Transactions whose reply is a status int (0 = accepted). */
    private static boolean hasStatusReply(int code) {
        return code == BinderIpcTransport.CODE_SEND
                || code == BinderIpcTransport.CODE_ATTACH_SURFACE
                || code == BinderIpcTransport.CODE_POPUP_INPUT;
    }

    /**
     * Authenticated popup Surface transfer. The runtime receives the real
     * android.view.Surface of the official Chrome popup window; the compositor
     * in the runtime draws into it.
     */
    private boolean onAttachSurface(int uid, Parcel data, Parcel reply) {
        // Authenticate before materialising a Surface: every rejected
        // transaction would otherwise leak a native Surface object.
        PopupSink sink;
        synchronized (this) {
            if (clientCallback == null || uid != clientUid) {
                reply.writeNoException();
                reply.writeInt(STATUS_NOT_REGISTERED);
                return true;
            }
            sink = popupSink;
        }
        String popupId;
        Surface surface = null;
        int width;
        int height;
        try {
            popupId = data.readString();
            width = data.readInt();
            height = data.readInt();
            int hasSurface = data.readInt();
            if (hasSurface != 0) {
                surface = Surface.CREATOR.createFromParcel(data);
            }
        } catch (RuntimeException e) {
            if (surface != null) {
                surface.release();
            }
            reply.writeNoException();
            reply.writeInt(STATUS_BAD_FRAME);
            return true;
        }
        if (sink == null || popupId == null) {
            // Never handed to the runtime; whoever created it here owns it.
            if (surface != null) {
                surface.release();
            }
            reply.writeNoException();
            reply.writeInt(STATUS_REJECTED);
            return true;
        }
        boolean accepted;
        try {
            accepted = sink.attachPopupSurface(popupId, surface, width, height);
        } catch (RuntimeException e) {
            accepted = false;
        }
        reply.writeNoException();
        reply.writeInt(accepted ? STATUS_OK : STATUS_REJECTED);
        return true;
    }

    /**
     * Authenticated popup input delivery. The same registration and UID rules
     * as frames apply; the runtime injects the event into the popup's real
     * WebContents.
     */
    private boolean onPopupInput(int uid, Parcel data, Parcel reply) {
        // Authenticate before materialising the event; rejected transactions
        // must not leave native MotionEvent/KeyEvent objects behind.
        PopupSink sink;
        synchronized (this) {
            if (clientCallback == null || uid != clientUid) {
                reply.writeNoException();
                reply.writeInt(STATUS_NOT_REGISTERED);
                return true;
            }
            sink = popupSink;
        }
        String popupId;
        int kind;
        Parcelable event = null;
        try {
            popupId = data.readString();
            kind = data.readInt();
            int tag = data.readInt();
            if (tag == 1) {
                event = MotionEvent.CREATOR.createFromParcel(data);
            } else if (tag == 2) {
                event = KeyEvent.CREATOR.createFromParcel(data);
            } else {
                reply.writeNoException();
                reply.writeInt(STATUS_BAD_FRAME);
                return true;
            }
        } catch (RuntimeException e) {
            recycleEvent(event);
            reply.writeNoException();
            reply.writeInt(STATUS_BAD_FRAME);
            return true;
        }
        if (sink == null || popupId == null) {
            // Never handed to the runtime; the caller owns the copy that was
            // created from the parcel and must release it here.
            recycleEvent(event);
            reply.writeNoException();
            reply.writeInt(STATUS_REJECTED);
            return true;
        }
        boolean accepted;
        try {
            accepted = sink.popupInput(popupId, kind, event);
        } catch (RuntimeException e) {
            accepted = false;
        }
        reply.writeNoException();
        reply.writeInt(accepted ? STATUS_OK : STATUS_REJECTED);
        return true;
    }

    /** Releases a MotionEvent that was created from a rejected parcel. */
    private static void recycleEvent(Parcelable event) {
        if (event instanceof MotionEvent) {
            ((MotionEvent) event).recycle();
        }
        // KeyEvent is a plain Java object with no native buffer to release.
    }

    private boolean onRegister(int uid, Parcel data, Parcel reply) {
        IBinder callback = data.readStrongBinder();
        if (callback == null) {
            reply.writeNoException();
            reply.writeInt(0);
            return true;
        }
        IBinder previousCallback;
        IBinder.DeathRecipient previousDeath;
        synchronized (this) {
            if (closed) {
                reply.writeNoException();
                reply.writeInt(0);
                return true;
            }
            if (clientCallback != null && clientUid != uid) {
                // One registration per binder; a second UID must not take over
                // or evict the current client.
                reply.writeNoException();
                reply.writeInt(0);
                return true;
            }
            previousCallback = clientCallback;
            previousDeath = clientDeath;
            clientCallback = callback;
            clientDeath = null;
            clientUid = uid;
            clientGeneration++;
        }
        // A replaced callback's death recipient must be disconnected before
        // the new registration can be reported: otherwise the old binder's
        // death (process exit, unlink) would run onClientDied and clear the
        // registration that just replaced it.
        if (previousCallback != null && previousDeath != null) {
            try {
                previousCallback.unlinkToDeath(previousDeath, 0);
            } catch (Throwable ignored) {
                // The old binder is already gone; its recipient cannot fire.
            }
        }
        final long generation;
        synchronized (this) {
            generation = clientGeneration;
        }
        IBinder.DeathRecipient death = new IBinder.DeathRecipient() {
            @Override
            public void binderDied() {
                onClientDied(generation, callback);
            }
        };
        try {
            callback.linkToDeath(death, 0);
        } catch (RemoteException e) {
            synchronized (this) {
                if (clientCallback == callback) {
                    clientCallback = null;
                    clientDeath = null;
                    clientUid = -1;
                }
            }
            reply.writeNoException();
            reply.writeInt(0);
            return true;
        }
        synchronized (this) {
            // Another registration may have replaced this one while linkToDeath
            // was executing; only install the recipient if this is still it.
            if (clientCallback == callback && clientGeneration == generation) {
                clientDeath = death;
            } else {
                try {
                    callback.unlinkToDeath(death, 0);
                } catch (Throwable ignored) {
                }
            }
        }
        reply.writeNoException();
        reply.writeInt(1);
        return true;
    }

    private boolean onSend(int uid, IpcPeer.Authenticator.Decision decision,
                           Parcel data, Parcel reply) {
        byte[] frame = data.createByteArray();
        if (frame == null) {
            reply.writeNoException();
            reply.writeInt(STATUS_BAD_FRAME);
            return true;
        }
        IpcPeer attached;
        synchronized (this) {
            if (clientCallback == null || uid != clientUid) {
                reply.writeNoException();
                reply.writeInt(STATUS_NOT_REGISTERED);
                return true;
            }
            attached = peer;
        }
        if (attached == null || attached.isClosed()) {
            reply.writeNoException();
            reply.writeInt(STATUS_NO_SESSION);
            return true;
        }
        caller.set(decision);
        try {
            attached.receive(frame);
        } finally {
            caller.remove();
        }
        reply.writeNoException();
        reply.writeInt(STATUS_OK);
        return true;
    }

    private boolean onUnregister(int uid, Parcel data, Parcel reply) {
        // The client sends the callback binder it registered with. A session
        // is selected by UID, but a UID may have several successive clients
        // (a transport reconnect creates a new callback). An old client's
        // teardown must not unregister the session a newer client just
        // installed; only an exact callback match may clear this session.
        IBinder requested = null;
        try {
            requested = data.readStrongBinder();
        } catch (RuntimeException ignored) {
            // A malformed payload cannot identify a registration; leave the
            // current session untouched.
        }
        synchronized (this) {
            boolean matches = uid == clientUid && clientCallback != null
                    && (requested == clientCallback
                        || (requested != null && requested.equals(clientCallback)));
            if (matches) {
                IBinder callback = clientCallback;
                IBinder.DeathRecipient death = clientDeath;
                clientCallback = null;
                clientDeath = null;
                clientUid = -1;
                if (callback != null && death != null) {
                    try {
                        callback.unlinkToDeath(death, 0);
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        reply.writeNoException();
        reply.writeInt(0);
        return true;
    }

    private void onClientDied(long generation, IBinder callback) {
        IpcPeer attached;
        synchronized (this) {
            if (generation != clientGeneration || clientCallback != callback) {
                // A death notification from a replaced callback. It says
                // nothing about the current client and must not close the
                // session the current client is using.
                return;
            }
            clientCallback = null;
            clientDeath = null;
            clientUid = -1;
            attached = peer;
        }
        if (attached != null) {
            attached.onTransportClosed("client binder died");
        }
    }

    // ------------------------------------------------------------------
    // IpcTransport (server -> client)
    // ------------------------------------------------------------------

    @Override
    public void send(byte[] frame) throws IOException {
        IBinder callback;
        synchronized (this) {
            if (closed) {
                throw new IOException("engine binder closed");
            }
            callback = clientCallback;
            if (callback == null) {
                // A HELLO_ACK cannot be delivered if the client never
                // registered its callback. Fail loudly instead of dropping it.
                throw new IOException("no client callback registered");
            }
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(BinderIpcTransport.DESCRIPTOR);
            data.writeByteArray(frame);
            if (!callback.transact(BinderIpcTransport.CODE_DELIVER, data, reply, 0)) {
                throw new IOException("client rejected frame delivery");
            }
        } catch (RemoteException e) {
            throw new IOException("client delivery failed: " + e.getMessage(), e);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    @Override
    public void close() {
        IBinder callback;
        IBinder.DeathRecipient death;
        IpcPeer attached;
        synchronized (this) {
            closed = true;
            callback = clientCallback;
            death = clientDeath;
            clientCallback = null;
            clientDeath = null;
            clientUid = -1;
            attached = peer;
        }
        if (callback != null && death != null) {
            try {
                callback.unlinkToDeath(death, 0);
            } catch (Throwable ignored) {
            }
        }
        if (attached != null) {
            // Closing the transport without closing the peer would leave its
            // pending requests and state alive forever; IpcPeer.close is
            // idempotent and calls back into this close().
            attached.close("engine binder closed");
        }
    }

    @Override
    public String describe() {
        return "engine-binder";
    }

    /** Helper used by the engine host service to describe its transport safely. */
    public Map<String, Object> describeJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("transport", "binder");
        m.put("descriptor", BinderIpcTransport.DESCRIPTOR);
        return m;
    }
}
