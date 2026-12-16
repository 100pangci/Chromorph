// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.cem.ipcdriver;

import android.app.Activity;
import android.os.Bundle;

/** No extras, filesystem paths or extension IDs accepted from an intent. */
public class PackageProbeActivity extends Activity {
    public static final class Restore extends PackageProbeActivity {}
    public static final class Cleanup extends PackageProbeActivity {}

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        String phase = this instanceof Restore ? "restore"
                : this instanceof Cleanup ? "cleanup" : "install";
        DriverCore core = new DriverCore(this);
        new Thread(() -> {
            try {
                core.runPackageProbe(phase);
            } finally {
                runOnUiThread(this::finish);
            }
        }, "crx-probe").start();
    }
}
