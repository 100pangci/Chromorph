// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader;

import android.app.Application;
import android.content.pm.PackageManager;
import android.util.Log;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.IXposedHookZygoteInit;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

import org.cem.loader.compatibility.HostAdapter;
import org.cem.loader.compatibility.HostAdapterRegistry;
import org.cem.loader.compatibility.HostFingerprint;
import org.cem.loader.host.HostCapabilityReport;
import org.cem.loader.host.HostProbe;
import org.cem.loader.lifecycle.BrowserProcessHook;
import org.cem.loader.nativebridge.NativeLoader;

/**
 * LSPosed entry point.
 *
 * <p>Responsibilities, in order:
 *
 * <ol>
 *   <li>Identify the host package and version.
 *   <li>Probe the host for the capabilities CEM needs, and write a report.
 *   <li>Select a version adapter. Refuse to continue when none matches.
 *   <li>Install lifecycle hooks that let the engine bind to BrowserProcess.
 * </ol>
 *
 * <p>No extension logic lives here. This class exists to answer "can CEM attach safely?" and to
 * arrange the attach; the extension behaviour comes from the engine.
 */
public class CemModule implements IXposedHookLoadPackage, IXposedHookZygoteInit {

    private static final String TAG = "CEM";

    private static final String[] SUPPORTED_PACKAGES = {
        "com.android.chrome",
        "com.chrome.beta",
        "com.chrome.dev",
        "com.chrome.canary",
    };

    /** Set once per host process. */
    private static volatile HostAdapter sAdapter;
    private static volatile HostCapabilityReport sReport;

    @Override
    public void initZygote(StartupParam startupParam) {
        Log.i(TAG, "CEM module loaded in zygote (" + startupParam.modulePath + ")");
        // This is the only reliable source of the *module's* APK path inside a
        // host process: context.getPackageCodePath() returns the host's APK, and
        // the class loader's code source may point at a generated dex. The
        // engine is extracted from this APK, so it must be recorded here.
        NativeLoader.setModuleApkPath(startupParam.modulePath);
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!isSupportedPackage(lpparam.packageName)) {
            return;
        }
        Log.i(TAG, "CEM attaching to " + lpparam.packageName + " (" + lpparam.processName + ")");

        // Only graft into the main browser process. Extension state lives in the
        // browser process; child processes inherit what they need through IPC.
        if (!lpparam.packageName.equals(lpparam.processName)) {
            Log.i(TAG, "CEM skipping child process " + lpparam.processName);
            return;
        }

        try {
            installHooks(lpparam);
        } catch (Throwable t) {
            Log.e(TAG, "CEM attach failed; host left unmodified", t);
        }
    }

    private void installHooks(XC_LoadPackage.LoadPackageParam lpparam) {
        // Application creation is the earliest point at which the host context
        // exists and the module can query its package info.
        XposedHelpers.findAndHookMethod(
                Application.class,
                "onCreate",
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        // Nothing may escape this callback: an exception thrown
                        // into the host's Application.onCreate can crash Chrome
                        // on launch. The host must be left untouched on failure.
                        try {
                            Application app = (Application) param.thisObject;
                            if (!lpparam.packageName.equals(app.getPackageName())) {
                                return;
                            }
                            onHostApplicationCreated(app, lpparam);
                        } catch (Throwable t) {
                            Log.e(TAG, "CEM post-attach failed; host left unmodified", t);
                        }
                    }
                });

        // The extension toolbar needs the live activity, and the manifest-derived
        // hooks (T2) fire too late on a warm start: the tabbed activity may have
        // finished initialising before the late pass installs them. Hooking the
        // framework Activity.onCreate covers every activity in this process from
        // the first launch, names no obfuscated host class, and hands the
        // injector an instance it can retry against until the view tree exists.
        try {
            XposedHelpers.findAndHookMethod(
                    android.app.Activity.class,
                    "onCreate",
                    android.os.Bundle.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                Object self = param.thisObject;
                                if (self instanceof android.app.Activity) {
                                    org.cem.loader.ui.ExtensionToolbarInjector.onActivityReady(
                                            (android.app.Activity) self);
                                }
                            } catch (Throwable ignored) {
                                // UI grafting is best-effort.
                            }
                        }
                    });
        } catch (Throwable t) {
            Log.w(TAG, "CEM activity hook unavailable: " + t);
        }
    }

    private void onHostApplicationCreated(Application app, XC_LoadPackage.LoadPackageParam lpparam) {
        HostFingerprint fingerprint;
        try {
            fingerprint = HostFingerprint.from(app, lpparam.packageName);
        } catch (Exception e) {
            Log.e(TAG, "CEM cannot fingerprint host", e);
            return;
        }
        Log.i(TAG, "CEM host: " + fingerprint);

        // The application's own loader sees split-APK classes; lpparam's does
        // not. Record it before probing so the probe can fall back to it.
        HostProbe.setApplicationLoader(app.getClassLoader());

        // Probe through the host's own class loader: the module's loader cannot
        // see org.chromium.* and would report every capability absent.
        HostCapabilityReport report = HostProbe.probe(app, fingerprint, lpparam.classLoader);

        // Native symbol probing answers a different question ("which exported
        // symbols does the running process provide?"), and its result is only
        // meaningful in the browser process. Merge it so the report is not
        // Java-only; a missing libcem_loader is itself a recorded gap.
        String nativeReport = NativeLoader.probeHost(app, fingerprint);
        if (nativeReport != null) {
            mergeNativeReport(report, nativeReport);
        } else {
            report.addGap("native_probe", "libcem_loader.so unavailable");
        }

        sReport = report;
        Log.i(TAG, report.summary());
        Log.i(TAG, report.describe());

        HostAdapter adapter = new HostAdapterRegistry().select(fingerprint);
        if (adapter == null) {
            Log.w(TAG, "CEM: unsupported host package " + fingerprint.packageName
                    + "; refusing to attach (this is intentional)");
            return;
        }
        sAdapter = adapter;
        Log.i(TAG, "CEM adapter: " + adapter.id());

        // The adapter answers whether a version-pinned extension class exists. When it does
        // not, the engine cannot be bound to a host extension registry — but the lifecycle
        // hooks are still installed. They resolve their targets from JNI-locked names and the
        // live manifest (see lifecycle/HookTargets), so they keep working after a Chrome
        // update, and they are what makes an upgraded host diagnosable instead of silent.
        if (adapter.extensionRegistryClass() == null) {
            Log.w(TAG, "CEM: host has no pinned extension system mapping; "
                    + "engine injection is not attempted for this build");
            report.addGap("extension_system",
                    "no extension-system class mapping for host "
                            + fingerprint.chromiumTag);
        }

        BrowserProcessHook.install(lpparam, adapter, fingerprint, report);
    }

    /**
     * Folds the loader's serialized report into the Java capability report.
     *
     * <p>Format: {@code status=N;message=...;engine_build=...;engine_abi=N;caps=name:1,...}
     */
    private static void mergeNativeReport(HostCapabilityReport report, String serialized) {
        String caps = null;
        String status = "?";
        String message = "";
        for (String part : serialized.split(";")) {
            int eq = part.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = part.substring(0, eq);
            String value = part.substring(eq + 1);
            if ("caps".equals(key)) {
                caps = value;
            } else if ("status".equals(key)) {
                status = value;
            } else if ("message".equals(key)) {
                message = value;
            }
        }
        if (caps != null && !caps.isEmpty()) {
            for (String cap : caps.split(",")) {
                int colon = cap.lastIndexOf(':');
                if (colon <= 0) {
                    continue;
                }
                String name = cap.substring(0, colon);
                boolean present = "1".equals(cap.substring(colon + 1));
                report.add("native/" + name,
                        present ? HostCapabilityReport.State.PRESENT
                                : HostCapabilityReport.State.ABSENT,
                        "loader status " + status + (message.isEmpty() ? "" : ": " + message));
            }
        } else {
            report.add("native/probe", HostCapabilityReport.State.UNKNOWN,
                    "loader status " + status + " " + message);
        }
    }

    private static boolean isSupportedPackage(String packageName) {
        for (String supported : SUPPORTED_PACKAGES) {
            if (supported.equals(packageName)) {
                return true;
            }
        }
        return false;
    }

    /** For the module settings UI. */
    public static HostCapabilityReport lastReport() {
        return sReport;
    }
}
