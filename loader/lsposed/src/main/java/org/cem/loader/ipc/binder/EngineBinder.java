// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.ipc.binder;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;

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
 * <p>This class is deliberately free of engine logic: it forwards to
 * {@link IpcPeer}, whose handler answers from the engine's real state.
 */
public final class EngineBinder extends Binder implements IpcTransport {

    /** Resolves a calling UID to an authenticated identity. Must default to deny. */
    public interface PeerVerifier {
        IpcPeer.Authenticator.Decision verify(int uid);
    }

    private final PeerVerifier verifier;
    private final ThreadLocal<IpcPeer.Authenticator.Decision> caller =
            new ThreadLocal<>();
    private IpcPeer peer;
    private IBinder clientCallback;
    private int clientUid = -1;
    private volatile boolean closed;

    public EngineBinder(PeerVerifier verifier) {
        if (verifier == null) {
            throw new IllegalArgumentException("verifier is required (default deny)");
        }
        this.verifier = verifier;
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
            // Deny without touching protocol state. The client sees an
            // explicit refusal rather than a hang.
            if (reply != null) {
                reply.writeNoException();
                reply.writeInt(0);
            }
            return true;
        }
        switch (code) {
            case BinderIpcTransport.CODE_REGISTER:
                return onRegister(uid, decision, data, reply);
            case BinderIpcTransport.CODE_SEND:
                return onSend(uid, decision, data, reply);
            case BinderIpcTransport.CODE_UNREGISTER:
                return onUnregister(uid, data, reply);
            default:
                return false;
        }
    }

    private boolean onRegister(int uid, IpcPeer.Authenticator.Decision decision,
                               Parcel data, Parcel reply) {
        IBinder callback = data.readStrongBinder();
        if (callback == null) {
            reply.writeNoException();
            reply.writeInt(0);
            return true;
        }
        synchronized (this) {
            if (clientCallback != null && clientUid != uid) {
                // One callback per binder; a second UID must not take over.
                reply.writeNoException();
                reply.writeInt(0);
                return true;
            }
            clientCallback = callback;
            clientUid = uid;
        }
        try {
            callback.linkToDeath(new IBinder.DeathRecipient() {
                @Override
                public void binderDied() {
                    onClientDied();
                }
            }, 0);
        } catch (RemoteException e) {
            synchronized (this) {
                clientCallback = null;
                clientUid = -1;
            }
            reply.writeNoException();
            reply.writeInt(0);
            return true;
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
            reply.writeInt(1);
            return true;
        }
        IpcPeer attached;
        synchronized (this) {
            if (clientCallback == null || uid != clientUid) {
                reply.writeNoException();
                reply.writeInt(2);
                return true;
            }
            attached = peer;
        }
        if (attached == null) {
            reply.writeNoException();
            reply.writeInt(3);
            return true;
        }
        caller.set(decision);
        try {
            attached.receive(frame);
        } finally {
            caller.remove();
        }
        reply.writeNoException();
        reply.writeInt(0);
        return true;
    }

    private boolean onUnregister(int uid, Parcel data, Parcel reply) {
        synchronized (this) {
            if (uid == clientUid) {
                clientCallback = null;
                clientUid = -1;
            }
        }
        reply.writeNoException();
        reply.writeInt(0);
        return true;
    }

    private void onClientDied() {
        IpcPeer attached;
        synchronized (this) {
            clientCallback = null;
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
        closed = true;
        synchronized (this) {
            clientCallback = null;
            clientUid = -1;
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