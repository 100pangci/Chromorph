// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.cem.ipcdriver;

import android.app.Activity;
import android.os.Bundle;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * G7 cleanup: capture what the popup document recorded in
 * chrome.storage.local, then uninstall the action/popup fixture.
 *
 * <p>Unexported and without intent extras like the other phases.
 */
public final class ActionPopupCleanupActivity extends Activity {

    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        final DriverCore core = new DriverCore(this);
        worker.execute(new Runnable() {
            @Override
            public void run() {
                core.runActionPopupCleanup();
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
        worker.shutdown();
    }
}
