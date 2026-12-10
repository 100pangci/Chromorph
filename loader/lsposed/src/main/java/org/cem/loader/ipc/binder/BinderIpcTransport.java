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

/**
 * Binder client transport for {@link IpcPeer}.
 *
 * <p>No AIDL is involved: the wire is already a framed byte protocol, so the
 * Binder surface is three plain transactions (register callback, send frame,
 * unregister). This keeps the protocol implementation independent of the AIDL
 * toolchain and makes the same {@link IpcPeer} code testable on the JVM with an
 * in-memory transport.
 *
 * <p>Authentication is not performed here. The server verifies
 * {@code Binder.getCallingUid()} on every transaction; the client verifies the
 * service package/signer through PackageManager before binding.
 */
public final class BinderIpcTransport implements IpcTransport {

    public static final String DESCRIPTOR = "org.cem.engine.ipc.IEngineIpc";
    public static final int CODE_REGISTER = 1;
    public static final int CODE_SEND = 2;
    public static final int CODE_UNREGISTER = 3;
    public static final int CODE_DELIVER = 4;

    private final IBinder remote;
    private final IpcPeer peer;
    private final Binder callback;
    private final IBinder.DeathRecipient deathRecipient;
    private volatile boolean closed;

    public BinderIpcTransport(IBinder remote, IpcPeer peer) throws IOException {
        this.remote = remote;
        this.peer = peer;
        this.callback = new Binder() {
            @Override
            protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                    throws RemoteException {
                if (code != CODE_DELIVER) {
                    return false;
                }
                data.enforceInterface(DESCRIPTOR);
                byte[] frame = data.createByteArray();
                if (frame != null) {
                    peer.receive(frame);
                }
                if (reply != null) {
                    reply.writeNoException();
                }
                return true;
            }
        };
        this.deathRecipient = new IBinder.DeathRecipient() {
            @Override
            public void binderDied() {
                peer.onTransportClosed("engine binder died");
            }
        };
        try {
            remote.linkToDeath(deathRecipient, 0);
            if (!register()) {
                remote.unlinkToDeath(deathRecipient, 0);
                throw new IOException("engine refused callback registration");
            }
        } catch (RemoteException e) {
            throw new IOException("cannot link to engine binder: " + e.getMessage(), e);
        }
    }

    private boolean register() {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeStrongBinder(callback);
            if (!remote.transact(CODE_REGISTER, data, reply, 0)) {
                return false;
            }
            reply.readException();
            return reply.readInt() == 1;
        } catch (RemoteException e) {
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    @Override
    public void send(byte[] frame) throws IOException {
        if (closed) {
            throw new IOException("transport closed");
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeByteArray(frame);
            if (!remote.transact(CODE_SEND, data, reply, 0)) {
                throw new IOException("engine binder transaction rejected");
            }
            reply.readException();
            int status = reply.readInt();
            if (status != 0) {
                throw new IOException("engine binder send status " + status);
            }
        } catch (RemoteException e) {
            throw new IOException("engine binder send failed: " + e.getMessage(), e);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeStrongBinder(callback);
            remote.transact(CODE_UNREGISTER, data, reply, 0);
        } catch (RemoteException ignored) {
            // The association is ending either way.
        } finally {
            reply.recycle();
            data.recycle();
            // unlinkToDeath does not throw RemoteException; a missing
            // recipient means the association is already gone.
            remote.unlinkToDeath(deathRecipient, 0);
        }
    }

    @Override
    public String describe() {
        return "binder:" + remote.toString();
    }
}