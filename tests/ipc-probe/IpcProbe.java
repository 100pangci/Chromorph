// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.cem.ipcprobe;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.util.Log;

/**
 * Unauthorized Binder client for the engine IPC service.
 *
 * <p>Binds {@code org.cem.enginehost.IPC} exactly as the loader does and
 * issues raw transactions. This app is not in the engine host's ACL, so the
 * expected answers are:
 *
 * <ul>
 *   <li>{@code CODE_REGISTER} → 0 (refused);
 *   <li>{@code CODE_SEND} → 10 (STATUS_DENIED); a 0 here would mean an
 *       unauthenticated frame was accepted;
 *   <li>the process must not crash the service or hang the transaction.
 * </ul>
 *
 * <p>The raw Parcel is intentional: importing the loader's transport would
 * still compile against the server interface, but a probe that shared the
 * authenticated path would test the wrong thing. The transaction codes and
 * the interface token are the public wire contract.
 */
public final class IpcProbe extends Activity {

    private static final String TAG = "CEMIPCPROBE";
    private static final String ACTION = "org.cem.enginehost.IPC";
    private static final String PACKAGE = "org.cem.enginehost";
    private static final String DESCRIPTOR = "org.cem.engine.ipc.IEngineIpc";
    private static final int CODE_REGISTER = 1;
    private static final int CODE_SEND = 2;

    private ServiceConnection connection;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        connection = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {
                probe(service);
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                Log.i(TAG, "CEMIPCPROBE disconnected");
            }
        };
        boolean bound;
        try {
            bound = bindService(new Intent(ACTION).setPackage(PACKAGE),
                    connection, BIND_AUTO_CREATE);
        } catch (Throwable t) {
            Log.e(TAG, "CEMIPCPROBE bind threw", t);
            bound = false;
        }
        Log.i(TAG, "CEMIPCPROBE bind=" + bound);
        if (!bound) {
            finish();
            return;
        }
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!isFinishing()) {
                    Log.i(TAG, "CEMIPCPROBE timeout waiting for service");
                    finish();
                }
            }
        }, 10000);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (connection != null) {
            try {
                unbindService(connection);
            } catch (Throwable ignored) {
            }
        }
    }

    private void probe(IBinder service) {
        try {
            int register = transact(service, CODE_REGISTER, true);
            int send = transact(service, CODE_SEND, false);
            // The expected pair is (0, 10). register=0 alone is not proof
            // (an accepted registration of a null callback is also 0), but a
            // send other than 10 would mean the unauthenticated frame was
            // read as something else.
            Log.i(TAG, "CEMIPCPROBE result register=" + register + " send=" + send
                    + " verdict=" + (register == 0 && send == 10
                    ? "DENIED_AS_EXPECTED" : "UNEXPECTED"));
        } catch (Throwable t) {
            Log.e(TAG, "CEMIPCPROBE probe threw", t);
        } finally {
            finish();
        }
    }

    private static int transact(IBinder service, int code, boolean strong) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            if (strong) {
                data.writeStrongBinder(new Binder());
            } else {
                data.writeByteArray(new byte[]{1, 2, 3});
            }
            if (!service.transact(code, data, reply, 0)) {
                return -999;
            }
            reply.readException();
            return reply.readInt();
        } catch (Throwable t) {
            Log.e(TAG, "CEMIPCPROBE transact " + code + " threw", t);
            return -998;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }
}
