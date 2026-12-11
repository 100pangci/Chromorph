// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

import android.content.Context;
import android.util.Log;

import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;

import org.cem.loader.compatibility.HostFingerprint;

import java.lang.reflect.Method;

/**
 * Probes the host for the classes and methods CEM would need.
 *
 * <p>Reflection only. Absence is recorded, never worked around by guessing.
 *
 * <p>Critical: this runs inside the module, so the default {@code Class.forName}
 * would search the <em>module's</em> class loader and never see any
 * {@code org.chromium.*} class. The host class loader must be passed in
 * explicitly, and the probe must not initialise the class
 * ({@code initialize=false}) -- class init can run browser code and would make
 * a read-only probe have side effects.
 */
public final class HostProbe {

    private static final String TAG = "CEM";

    private HostProbe() {}

    @NonNull
    public static HostCapabilityReport probe(@NonNull Context context,
                                             @NonNull HostFingerprint fingerprint,
                                             @NonNull ClassLoader hostClassLoader) {
        HostCapabilityReport report = new HostCapabilityReport();
        collect(context, fingerprint, hostClassLoader, report, false);
        return report;
    }

    /**
     * Re-runs the probe into an existing report, replacing earlier verdicts.
     *
     * <p>See {@link HostCapabilityReport#put}: the early pass at {@code Application.onCreate}
     * cannot see split-APK classes, so its "absent" verdicts for {@code Profile} and
     * {@code ChromeTabbedActivity} are a property of the observation time, not of the host.
     * The late pass runs after Chrome attaches its splits and must overwrite them.
     */
    public static void reprobe(@NonNull Context context,
                               @NonNull HostFingerprint fingerprint,
                               @NonNull ClassLoader hostClassLoader,
                               @NonNull HostCapabilityReport report) {
        collect(context, fingerprint, hostClassLoader, report, true);
    }

    private static void collect(@NonNull Context context,
                                @NonNull HostFingerprint fingerprint,
                                @NonNull ClassLoader hostClassLoader,
                                @NonNull HostCapabilityReport report,
                                boolean replace) {

        // 1. Extension Java surface. These are the classes the plan calls the
        //    "always compiled" seam: the interface side is present in every
        //    Chrome build, the implementation side only when the extension
        //    system is compiled in.
        probeClass(report, hostClassLoader, "extension_ui",
                "org.chromium.chrome.browser.ui.extensions.ExtensionUi", replace);
        probeClass(report, hostClassLoader, "extension_ui_backend",
                "org.chromium.chrome.browser.ui.extensions.ExtensionUiBackend", replace);
        probeClass(report, hostClassLoader, "extension_ui_backend_impl",
                "org.chromium.chrome.browser.ui.extensions.ExtensionUiBackendImpl", replace);
        probeClass(report, hostClassLoader, "extensions_menu_bridge",
                "org.chromium.chrome.browser.ui.extensions.ExtensionsMenuBridge", replace);

        // 2. Host classes the engine must graft against. Names must be the
        //    real target types: `Profile` is not an extension registry, and
        //    BrowserControlsVisibilityManager is not the BrowserProcess.
        probeClass(report, hostClassLoader, "profiles",
                "org.chromium.chrome.browser.profiles.Profile", replace);
        probeClass(report, hostClassLoader, "tab_model_selector",
                "org.chromium.chrome.browser.tabmodel.TabModelSelector", replace);
        probeClass(report, hostClassLoader, "chrome_tabbed_activity",
                "org.chromium.chrome.browser.ChromeTabbedActivity", replace);

        // 3. Lifecycle anchors. BrowserStartupControllerImpl's @CalledByNative
        //    methods are name-locked by the JNI Zero keep rules, so this class
        //    name is stable across Chrome upgrades even though the engine-facing
        //    extension classes are not. The lifecycle hooks resolve through it.
        probeClass(report, hostClassLoader, "browser_startup_controller",
                "org.chromium.content.browser.BrowserStartupControllerImpl", replace);
        probeClass(report, hostClassLoader, "application_status",
                "org.chromium.base.ApplicationStatus", replace);

        // 4. Factory seams: the stub-vs-impl switch for extension bridges.
        probeFactory(report, hostClassLoader, "factory/browser_window_helper",
                "org.chromium.chrome.browser.ui.extensions.browser_window_helper."
                        + "ExtensionBrowserWindowHelperBridgeFactory", replace);
        probeFactory(report, hostClassLoader, "factory/side_panel",
                "org.chromium.chrome.browser.ui.extensions.side_panel."
                        + "ExtensionSidePanelManagerBridgeFactory", replace);
        probeFactory(report, hostClassLoader, "factory/windowing",
                "org.chromium.chrome.browser.ui.extensions.windowing."
                        + "ExtensionWindowControllerBridgeFactory", replace);

        // 5. Native library presence, without loading it.
        probeNativeLib(report, context, "libchrome.so", replace);
        probeNativeLib(report, context, "libmonochrome.so", replace);
    }

    private static void add(@NonNull HostCapabilityReport report, boolean replace,
                            String name, HostCapabilityReport.State state, String detail) {
        if (replace) {
            report.put(name, state, detail);
        } else {
            report.add(name, state, detail);
        }
    }

    private static void probeClass(HostCapabilityReport report, ClassLoader loader,
                                   String name, String className, boolean replace) {
        // initialize=false: probing must not run static initialisers.
        Class<?> cls = loadClass(className, loader);
        if (cls != null) {
            add(report, replace, name, HostCapabilityReport.State.PRESENT, cls.getName());
        } else {
            add(report, replace, name, HostCapabilityReport.State.ABSENT,
                    "class not found: " + className);
        }
    }

    /**
     * Resolves a class through the supplied loader, then through the live
     * Application's split-aware loader.
     *
     * <p>LSPosed's {@code lpparam.classLoader} is bound to base.apk and cannot see
     * split-APK classes. On split-installed Chrome that makes Profile and
     * ChromeTabbedActivity report absent while they are actually present; a
     * capability matrix built from that verdict would be wrong.
     */
    @Nullable
    private static Class<?> loadClass(@NonNull String className,
                                      @NonNull ClassLoader primary) {
        return loadClass(className, primary, false);
    }

    /**
     * Resolves one host class through the supplied loader and then through the
     * live Application's split-aware loader, without initialising it.
     *
     * <p>Bridges that anchor on split-hosted classes (TabImpl, GURL,
     * JavascriptInjectorImpl, OriginMatcher) must use this instead of
     * {@code Class.forName(..., lpparam.classLoader)}; that loader only sees
     * base.apk and reports every split class as absent.
     */
    @Nullable
    public static Class<?> hostClass(@NonNull String className,
                                     @NonNull ClassLoader primary) {
        return loadClass(className, primary, false);
    }

    @Nullable
    private static Class<?> loadClass(@NonNull String className,
                                      @NonNull ClassLoader primary,
                                      boolean initialize) {
        try {
            return Class.forName(className, initialize, primary);
        } catch (Throwable ignored) {
            // Fall through.
        }
        ClassLoader app = splitAwareLoader();
        if (app == null || app == primary) {
            return null;
        }
        try {
            return Class.forName(className, initialize, app);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static volatile ClassLoader sAppLoader;

    /** Records the application loader so probes can see split-APK classes. */
    public static void setApplicationLoader(@Nullable ClassLoader loader) {
        sAppLoader = loader;
    }

    @Nullable
    private static ClassLoader splitAwareLoader() {
        return sAppLoader;
    }

    /**
     * A factory stub always exists; what matters is whether its {@code create()}
     * returns null (stub) or an instance (implementation compiled in). The
     * probe calls it, so PRESENT here means "the extension bridge is really
     * available", not merely "a class with this name exists".
     */
    private static void probeFactory(HostCapabilityReport report, ClassLoader loader,
                                     String name, String className, boolean replace) {
        try {
            Class<?> cls = loadClass(className, loader, true);
            if (cls == null) {
                throw new ClassNotFoundException(className);
            }
            Method create = cls.getDeclaredMethod("create");
            create.setAccessible(true);
            Object result = create.invoke(null);
            if (result == null) {
                add(report, replace, name, HostCapabilityReport.State.EXISTS_UNINITIALIZED,
                        "stub factory returned null (extension bridge not compiled in)");
            } else {
                add(report, replace, name, HostCapabilityReport.State.PRESENT,
                        "factory returned " + result.getClass().getName());
            }
        } catch (ClassNotFoundException e) {
            add(report, replace, name, HostCapabilityReport.State.ABSENT,
                    "factory class not found: " + className);
        } catch (Throwable t) {
            // InvocationTargetException wraps whatever the factory threw.
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            add(report, replace, name, HostCapabilityReport.State.UNKNOWN,
                    "factory probe failed: " + cause.getClass().getSimpleName()
                            + ": " + cause.getMessage());
        }
    }

    /**
     * Reports whether a native library is present in the installed (split) APKs.
     *
     * <p>{@code ApplicationInfo.nativeLibraryDir} only points at the *base* APK's
     * extracted lib directory and uses the ABI directory name that the build
     * happened to choose. Measured on Chrome 158: the ABI is {@code arm64}, not
     * {@code arm64-v8a}, and reading the directory from the filesystem reported
     * "absent" for libchrome.so even though it was loaded in the process. The
     * check therefore walks every APK in {@code splitSourceDirs} (which includes
     * the base APK) and looks for any entry ending in the library name.
     */
    private static void probeNativeLib(HostCapabilityReport report, Context context, String lib,
                                       boolean replace) {
        java.util.List<String> apks = new java.util.ArrayList<>();
        try {
            android.content.pm.ApplicationInfo info = context.getApplicationInfo();
            if (info.sourceDir != null) {
                apks.add(info.sourceDir);
            }
            if (info.splitSourceDirs != null) {
                for (String split : info.splitSourceDirs) {
                    if (split != null) {
                        apks.add(split);
                    }
                }
            }
        } catch (Throwable t) {
            add(report, replace, "native/" + lib, HostCapabilityReport.State.UNKNOWN,
                    t.toString());
            return;
        }

        for (String apkPath : apks) {
            try (java.util.zip.ZipFile apk = new java.util.zip.ZipFile(apkPath)) {
                java.util.Enumeration<? extends java.util.zip.ZipEntry> entries =
                        apk.entries();
                while (entries.hasMoreElements()) {
                    java.util.zip.ZipEntry entry = entries.nextElement();
                    String name = entry.getName();
                    if (name.startsWith("lib/") && name.endsWith("/" + lib)) {
                        add(report, replace, "native/" + lib,
                                HostCapabilityReport.State.PRESENT, apkPath + "!" + name);
                        return;
                    }
                }
            } catch (Throwable ignored) {
                // A malformed or unreadable split must not hide the others.
            }
        }
        add(report, replace, "native/" + lib, HostCapabilityReport.State.ABSENT,
                "not present in any installed APK");
    }

    /**
     * Reports whether a no-arg static method exists. Kept package-private because only
     * version adapters should call it, and only for methods they are about to verify.
     */
    static boolean hasStaticMethod(Class<?> cls, String name, Class<?>... params) {
        try {
            Method m = cls.getDeclaredMethod(name, params);
            return java.lang.reflect.Modifier.isStatic(m.getModifiers());
        } catch (NoSuchMethodException e) {
            return false;
        }
    }
}
