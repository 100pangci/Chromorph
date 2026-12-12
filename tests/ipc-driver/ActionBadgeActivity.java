// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.cem.ipcdriver;

import android.app.Activity;
import android.os.Bundle;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * G6 phase: install the action/badge fixture and keep the engine session open
 * while the host toolbar is driven from the acceptance script.
 *
 * <p>Unexported and without intent extras like the other phases. The activity
 * finishes on its own once the worker has recorded the toolbar click and the
 * runtime reports the updated badge.
 */
public final class ActionBadgeActivity extends Activity {

    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        final DriverCore core = new DriverCore(this);
        worker.execute(new Runnable() {
            @Override
            public void run() {
                core.runActionBadge();
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        finish();
                    }
                });
            }
        });
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        // Let an already-running report write finish; shutdownNow() could
        // interrupt the worker between reading the result and writing the
        // report, turning a device result into a misleading script timeout.
        worker.shutdown();
    }
}
