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

/**
 * Binder client transport for {@link IpcPeer}.
 *
 * <p>No AIDL is involved: the wire is already a framed byte protocol, so the
 * Binder surface is three plain transactions (register callback, send frame,
 * unregister). This keeps the protocol implementation independent of the AIDL
 * toolchain and makes the same {@link IpcPeer} code testable on the JVM with an
 * in-memory transport.
 *
 * <p>Authentication of this client by the server is done server-side from
 * {@code Binder.getCallingUid()} on every transaction. The reverse direction is
 * checked here: the callback binder that delivers server frames is private to
 * this transport, and {@code onTransact} accepts a delivery only from the
 * engine host's UID. Without that check any process that obtained the callback
 * binder could inject frames into this peer.
 */
public final class BinderIpcTransport implements IpcTransport {

    public static final String DESCRIPTOR = "org.cem.engine.ipc.IEngineIpc";
    public static final int CODE_REGISTER = 1;
    public static final int CODE_SEND = 2;
    public static final int CODE_UNREGISTER = 3;
    public static final int CODE_DELIVER = 4;
    /**
     * Host popup output surface: popup id, pixel width/height, and a
     * {@link Surface} (or an explicit null for detach). This is not a JSON
     * frame because a Surface only transfers as a Parcelable/Binder handle.
     * The transaction authenticates exactly like {@link #CODE_SEND}.
     */
    public static final int CODE_ATTACH_SURFACE = 5;
    /**
     * Forwarded input for a host popup: popup id, kind and a Parcelable
     * {@link MotionEvent}/{@link KeyEvent}. The runtime injects it into the
     * real popup WebContents.
     */
    public static final int CODE_POPUP_INPUT = 6;

    private final IBinder remote;
    private final IpcPeer peer;
    private final int engineUid;
    private final Binder callback;
    private final IBinder.DeathRecipient deathRecipient;
    private volatile boolean closed;

    /**
     * @param engineUid the engine host application UID whose frames this
     *                  transport accepts; any other caller of the callback
     *                  binder is refused. A negative value refuses every
     *                  delivery rather than accepting an unverifiable one.
     */
    public BinderIpcTransport(IBinder remote, IpcPeer peer, int engineUid)
            throws IOException {
        this.remote = remote;
        this.peer = peer;
        this.engineUid = engineUid;
        this.callback = new Binder() {
            @Override
            protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                    throws RemoteException {
                if (code != CODE_DELIVER) {
                    return false;
                }
                data.enforceInterface(DESCRIPTOR);
                if (BinderIpcTransport.this.engineUid < 0
                        || Binder.getCallingUid() != BinderIpcTransport.this.engineUid) {
                    // Not the engine host: refuse without touching the peer.
                    return false;
                }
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
                android.util.Log.w("CEM", "CEM engine binder died; closing IPC session");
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
                // STATUS_DENIED (10) is called out separately: it means the
                // engine refused this caller's authentication, not a transient
                // protocol condition, and must never be retried with the same
                // credentials.
                throw new IOException("engine binder send status " + status
                        + (status == 10 ? " (unauthorized)" : ""));
            }
        } catch (RemoteException e) {
            throw new IOException("engine binder send failed: " + e.getMessage(), e);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /**
     * Transfers the official Chrome popup's output Surface to the engine.
     *
     * @param surface the real Surface owned by the host SurfaceView, or null
     *                to detach
     * @return whether the engine accepted the transfer
     */
    public boolean attachPopupSurface(String popupId, Surface surface,
                                      int width, int height) {
        if (closed || popupId == null || popupId.isEmpty()) {
            return false;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeString(popupId);
            data.writeInt(width);
            data.writeInt(height);
            data.writeInt(surface == null ? 0 : 1);
            if (surface != null) {
                surface.writeToParcel(data, 0);
            }
            if (!remote.transact(CODE_ATTACH_SURFACE, data, reply, 0)) {
                return false;
            }
            reply.readException();
            return reply.readInt() == EngineBinder.STATUS_OK;
        } catch (RemoteException | RuntimeException e) {
            android.util.Log.w("CEM", "CEM popup surface transfer failed: " + e);
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /**
     * Forwards one input event for a host popup. The engine owns the event
     * after this call and recycles it.
     */
    public boolean sendPopupInput(String popupId, int kind, Parcelable event) {
        if (closed || popupId == null || popupId.isEmpty() || event == null) {
            return false;
        }
        int tag;
        if (event instanceof MotionEvent) {
            tag = 1;
        } else if (event instanceof KeyEvent) {
            tag = 2;
        } else {
            return false;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeString(popupId);
            data.writeInt(kind);
            data.writeInt(tag);
            event.writeToParcel(data, 0);
            if (!remote.transact(CODE_POPUP_INPUT, data, reply, 0)) {
                return false;
            }
            reply.readException();
            return reply.readInt() == EngineBinder.STATUS_OK;
        } catch (RemoteException | RuntimeException e) {
            android.util.Log.w("CEM", "CEM popup input delivery failed: " + e);
            return false;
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
