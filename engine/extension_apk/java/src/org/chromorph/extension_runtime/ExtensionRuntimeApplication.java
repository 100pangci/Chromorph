// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromorph.extension_runtime;

import android.app.Application;
import android.content.Context;

import org.chromium.base.ApplicationStatus;
import org.chromium.base.CommandLine;
import org.chromium.base.ContextUtils;
import org.chromium.base.PathUtils;
import org.chromium.base.library_loader.LibraryLoader;
import org.chromium.base.library_loader.LibraryProcessType;
import org.chromium.net.NetworkChangeNotifier;

/**
 * Application entry point of the standalone Chromorph extension runtime.
 *
 * <p>This process hosts the Chromium content browser process (without any Activity) that owns the
 * real ExtensionSystem, ExtensionRegistry and extension profile. It is not a browser: no tabs, no
 * window and no UI are created.
 */
public class ExtensionRuntimeApplication extends Application {
    private static final String PRIVATE_DATA_DIRECTORY_SUFFIX = "chromorph_extension_runtime";
    private static final String COMMAND_LINE_FILE =
            "/data/local/tmp/chromorph-extension-runtime-command-line";

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(base);
        boolean isBrowserProcess = !ContextUtils.getProcessName().contains(":");
        ContextUtils.initApplicationContext(this);
        LibraryLoader.getInstance()
                .setLibraryProcessType(
                        isBrowserProcess
                                ? LibraryProcessType.PROCESS_BROWSER
                                : LibraryProcessType.PROCESS_CHILD);
        if (isBrowserProcess) {
            PathUtils.setPrivateDataDirectorySuffix(PRIVATE_DATA_DIRECTORY_SUFFIX);
            ApplicationStatus.initialize(this);
            // Loads /data/local/tmp flags if present; the native CommandLine is
            // created when LibraryLoader switches the Java implementation over.
            if (!CommandLine.isInitialized()) {
                CommandLine.initFromFile(COMMAND_LINE_FILE);
            }
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        if (!ContextUtils.getProcessName().contains(":")) {
            NetworkChangeNotifier.init();
            NetworkChangeNotifier.setAutoDetectConnectivityState(true);
        }
    }
}
