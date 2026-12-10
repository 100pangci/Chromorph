// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.ipc;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/** Injectable timer, so timeout behaviour is deterministic in tests. */
public interface IpcScheduler {

    interface Cancelable {
        void cancel();
    }

    Cancelable schedule(Runnable task, long delayMs);

    void shutdown();

    /** Default daemon-backed scheduler; never keeps a process alive. */
    final class Default implements IpcScheduler {
        private final ScheduledExecutorService executor;

        public Default() {
            executor = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread thread = new Thread(r, "cem-ipc-timer");
                    thread.setDaemon(true);
                    return thread;
                }
            });
        }

        @Override
        public Cancelable schedule(final Runnable task, long delayMs) {
            final ScheduledFuture<?> future = executor.schedule(task,
                    Math.max(0, delayMs), TimeUnit.MILLISECONDS);
            return new Cancelable() {
                @Override
                public void cancel() {
                    future.cancel(false);
                }
            };
        }

        @Override
        public void shutdown() {
            executor.shutdownNow();
        }
    }
}