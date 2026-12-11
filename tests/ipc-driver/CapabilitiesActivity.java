// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.cem.ipcdriver;

import android.app.Activity;
import android.os.Bundle;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * M4 phase: drive the engine action, event and DNR surfaces against the
 * embedded capabilities fixture.
 *
 * <p>Unexported and without intent extras, like the other driver activities.
 * The fixture is compiled into the APK and every parameter is fixed here.
 */
public final class CapabilitiesActivity extends Activity {

    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        final DriverCore core = new DriverCore(this);
        worker.execute(new Runnable() {
            @Override
            public void run() {
                core.runCapabilities();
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
        worker.shutdownNow();
    }
}
