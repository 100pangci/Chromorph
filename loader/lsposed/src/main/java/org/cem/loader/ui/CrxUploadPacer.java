// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later
package org.cem.loader.ui;

import org.cem.loader.ipc.IpcException;

import java.util.concurrent.Callable;

/** One per transfer, used only by the sequential upload IO worker. */
public final class CrxUploadPacer {
    public interface Delay {
        void sleep(long milliseconds) throws InterruptedException;
    }

    private final Delay delay;
    private int retriesLeft = 2;

    public CrxUploadPacer(Delay delay) {
        this.delay = delay;
    }

    public <T> T append(Callable<T> send) throws Exception {
        // At most 100 chunks/s, leaving room for ordinary requests in the
        // peer's shared 200/s control window even on a fast local Binder.
        delay.sleep(10);
        while (true) {
            try {
                return send.call();
            } catch (IpcException error) {
                // IpcPeer rejects RATE_LIMITED before handler dispatch. An
                // ambiguous outcome (timeout, disconnect) must never replay.
                if (error.code != IpcException.Code.RATE_LIMITED || retriesLeft == 0) {
                    throw error;
                }
                --retriesLeft;
                delay.sleep(1000);
            }
        }
    }
}
