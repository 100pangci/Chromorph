// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.cem.ipcdriver;

import android.app.Activity;
import android.os.Bundle;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * G6 cleanup: uninstall the fixture left installed by {@link ActionBadgeActivity}.
 *
 * <p>Unexported and without intent extras. The id is read from the driver's
 * own private id file, never from an intent.
 */
public final class ActionBadgeCleanupActivity extends Activity {

    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        final DriverCore core = new DriverCore(this);
        worker.execute(new Runnable() {
            @Override
            public void run() {
                core.runActionBadgeCleanup();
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
        // Preserve an in-flight cleanup/report write instead of interrupting
        // it; the executor exits once the submitted task completes.
        worker.shutdown();
    }
}
