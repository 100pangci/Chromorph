// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromorph.extension_runtime;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import org.chromium.base.library_loader.LibraryProcessType;
import org.chromium.content_public.browser.BrowserStartupController;
import org.jni_zero.JniType;
import org.jni_zero.JNINamespace;
import org.jni_zero.NativeMethods;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;

/**
 * Foreground service that boots the Chromium content browser process in-process and then asks the
 * native extension runtime to load the sample unpacked MV3 extensions. There is deliberately no
 * Activity: the service is the process anchor, not a second browser.
 *
 * <p>The G3 sample is always loaded. The G4 sample (service worker + storage +
 * declarativeNetRequest) is loaded only when the start intent carries {@code chromorph_g4=true},
 * so the original G3 smoke test keeps reproducing the minimal path.
 */
@JNINamespace("org::chromorph::extension_runtime")
public class ExtensionRuntimeService extends Service {
    private static final String TAG = "ChromorphExtRuntime";
    private static final String CHANNEL_ID = "chromorph_extension_runtime";
    private static final String CHANNEL_NAME = "Chromorph extension runtime";
    private static final int NOTIFICATION_ID = 1;
    private static final String SMOKE_EXTENSION_DIR = "g3_smoke";
    private static final String G4_EXTENSION_DIR = "g4_smoke";
    private static final String EXTRA_G4 = "chromorph_g4";

    private boolean mBrowserStarted;
    private boolean mNativeStarted;

    @Override
    public void onCreate() {
        super.onCreate();
        startForeground(NOTIFICATION_ID, buildForegroundNotification());

        try {
            BrowserStartupController.getInstance()
                    .startBrowserProcessesSync(
                            LibraryProcessType.PROCESS_BROWSER,
                            /* singleProcess= */ false,
                            /* startGpuProcess= */ false);
            mBrowserStarted = true;
        } catch (Throwable t) {
            Log.e(TAG, "Content browser startup failed", t);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!mBrowserStarted) {
            Log.e(TAG, "Ignoring start request: content browser is not running");
            return START_STICKY;
        }
        if (mNativeStarted) {
            Log.i(TAG, "Ignoring duplicate start request: runtime is already running");
            return START_STICKY;
        }

        File extensionDir =
                new File(getDir("unpacked_extensions", MODE_PRIVATE), SMOKE_EXTENSION_DIR);
        try {
            writeSmokeExtension(extensionDir);
        } catch (IOException e) {
            Log.e(TAG, "Failed to materialize the smoke extension", e);
            return START_STICKY;
        }

        String g4Path = "";
        if (intent != null && intent.getBooleanExtra(EXTRA_G4, false)) {
            File g4ExtensionDir =
                    new File(getDir("unpacked_extensions", MODE_PRIVATE), G4_EXTENSION_DIR);
            try {
                writeG4Extension(g4ExtensionDir);
                g4Path = g4ExtensionDir.getAbsolutePath();
            } catch (IOException e) {
                Log.e(TAG, "Failed to materialize the G4 extension", e);
                return START_STICKY;
            }
        }

        mNativeStarted = true;
        String status =
                ExtensionRuntimeServiceJni.get()
                        .nativeStart(extensionDir.getAbsolutePath(), g4Path);
        Log.i(TAG, "nativeStart: " + status);
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        ExtensionRuntimeServiceJni.get().nativeStop();
        Log.i(TAG, "nativeStop");
        super.onDestroy();
    }

    @Override
    protected void dump(FileDescriptor fd, PrintWriter writer, String[] args) {
        writer.println(ExtensionRuntimeServiceJni.get().nativeStatus());
    }

    private Notification buildForegroundNotification() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel =
                    new NotificationChannel(
                            CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW);
            manager.createNotificationChannel(channel);
            return new Notification.Builder(this, CHANNEL_ID)
                    .setContentTitle(CHANNEL_NAME)
                    .setContentText("Extension subsystem is running")
                    .setSmallIcon(android.R.drawable.stat_notify_sync)
                    .setOngoing(true)
                    .build();
        }
        return new Notification.Builder(this)
                .setContentTitle(CHANNEL_NAME)
                .setContentText("Extension subsystem is running")
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setOngoing(true)
                .build();
    }

    private static void writeSmokeExtension(File directory) throws IOException {
        if (!directory.exists() && !directory.mkdirs()) {
            throw new IOException("Cannot create " + directory);
        }
        File manifest = new File(directory, "manifest.json");
        String json =
                "{\n"
                        + "  \"manifest_version\": 3,\n"
                        + "  \"name\": \"Chromorph G3 Smoke\",\n"
                        + "  \"version\": \"1.0.0\",\n"
                        + "  \"description\": \"Minimal MV3 extension loaded by the Chromorph"
                        + " native extension runtime.\",\n"
                        + "  \"permissions\": [\"storage\"]\n"
                        + "}\n";
        writeFile(manifest, json);
    }

    private static void writeG4Extension(File directory) throws IOException {
        if (!directory.exists() && !directory.mkdirs()) {
            throw new IOException("Cannot create " + directory);
        }
        String manifest =
                "{\n"
                        + "  \"manifest_version\": 3,\n"
                        + "  \"name\": \"Chromorph G4 Runtime Probe\",\n"
                        + "  \"version\": \"1.0.0\",\n"
                        + "  \"description\": \"MV3 service worker with storage and static"
                        + " declarativeNetRequest rules for the native extension runtime.\",\n"
                        + "  \"background\": {\"service_worker\": \"background.js\"},\n"
                        + "  \"permissions\": [\"storage\", \"declarativeNetRequest\"],\n"
                        + "  \"declarative_net_request\": {\n"
                        + "    \"rule_resources\": [\n"
                        + "      {\"id\": \"g4_static_rules\", \"enabled\": true,"
                        + " \"path\": \"rules.json\"}\n"
                        + "    ]\n"
                        + "  }\n"
                        + "}\n";
        writeFile(new File(directory, "manifest.json"), manifest);

        String rules =
                "[\n"
                        + "  {\n"
                        + "    \"id\": 1,\n"
                        + "    \"priority\": 1,\n"
                        + "    \"action\": {\"type\": \"block\"},\n"
                        + "    \"condition\": {\n"
                        + "      \"urlFilter\": \"||g4-blocked.example/\",\n"
                        + "      \"resourceTypes\": [\"main_frame\"]\n"
                        + "    }\n"
                        + "  },\n"
                        + "  {\n"
                        + "    \"id\": 2,\n"
                        + "    \"priority\": 1,\n"
                        + "    \"action\": {\"type\": \"allow\"},\n"
                        + "    \"condition\": {\n"
                        + "      \"urlFilter\": \"||g4-allowed.example/\",\n"
                        + "      \"resourceTypes\": [\"main_frame\"]\n"
                        + "    }\n"
                        + "  }\n"
                        + "]\n";
        writeFile(new File(directory, "rules.json"), rules);

        String background =
                "// Chromorph G4 probe: exercises the MV3 service worker, storage.local\n"
                        + "// and declarativeNetRequest static rules from the native runtime.\n"
                        + "const RUN_KEY = \"g4_sw_starts\";\n"
                        + "const NONCE_KEY = \"g4_install_nonce\";\n"
                        + "\n"
                        + "async function probe(tag) {\n"
                        + "  const stored = await chrome.storage.local.get([RUN_KEY, NONCE_KEY]);\n"
                        + "  const starts = (stored[RUN_KEY] || 0) + 1;\n"
                        + "  const nonce = stored[NONCE_KEY] ||\n"
                        + "      `${Date.now().toString(36)}-${Math.random().toString(36).slice(2)}`;\n"
                        + "  await chrome.storage.local.set({[RUN_KEY]: starts, [NONCE_KEY]: nonce});\n"
                        + "  let rulesets = null;\n"
                        + "  try {\n"
                        + "    rulesets = await chrome.declarativeNetRequest.getEnabledRulesets();\n"
                        + "  } catch (e) {\n"
                        + "    rulesets = `error: ${e.message}`;\n"
                        + "  }\n"
                        + "  console.log(`CHROMORPH_G4 ${tag} starts=${starts} nonce=${nonce}"
                        + " rulesets=${JSON.stringify(rulesets)}`);\n"
                        + "}\n"
                        + "\n"
                        + "chrome.runtime.onInstalled.addListener((details) => probe(`installed:${details.reason}`));\n"
                        + "chrome.runtime.onStartup.addListener(() => probe(\"startup\"));\n"
                        + "probe(\"worker-start\");\n";
        writeFile(new File(directory, "background.js"), background);
    }

    private static void writeFile(File file, String contents) throws IOException {
        try (FileOutputStream stream = new FileOutputStream(file);
                OutputStreamWriter writer =
                        new OutputStreamWriter(stream, StandardCharsets.UTF_8)) {
            writer.write(contents);
        }
    }

    @NativeMethods
    interface Natives {
        @JniType("std::string")
        String nativeStart(
                @JniType("std::string") String extensionDirectory,
                @JniType("std::string") String g4ExtensionDirectory);

        @JniType("std::string")
        String nativeStatus();

        void nativeStop();
    }
}
