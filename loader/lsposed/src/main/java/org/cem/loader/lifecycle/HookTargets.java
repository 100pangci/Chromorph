// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.lifecycle;

import android.app.Application;
import android.content.ComponentName;
import android.util.Log;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Resolves and installs host lifecycle hooks that keep working across Chrome version upgrades.
 *
 * <p>Hooking a hard-coded class name breaks on every build where R8 renames or vertical-merges
 * that class. Measured on Chrome 158.0.8127.107: {@code ChromeBrowserInitializer} is renamed to
 * {@code bm4} and {@code handleSynchronousStartup} is inlined away entirely, so a hook on the
 * source name can never resolve. The strategy here is layered, and every layer is anchored to a
 * name that the build system itself guarantees:
 *
 * <ol>
 *   <li><b>T1 — JNI-locked names.</b> {@code BrowserStartupControllerImpl#browserStartupComplete}
 *       and {@code #minimalBrowserStartupComplete} are {@code @CalledByNative} methods. JNI Zero
 *       ships proguard rules ({@code -keepclasseswithmembers ... @CalledByNative <methods>}) that
 *       preserve the class name and the method names in every Chrome build. Renaming them would
 *       break Chrome's own JNI registration, so the name is part of the native ABI, not an
 *       implementation detail. Verified in {@code libchrome.so}: the class name is in the JNI
 *       Zero class-name pool and both method-name strings are present.
 *   <li><b>T2 — manifest-derived names.</b> Classes referenced from AndroidManifest.xml are kept
 *       by name because the framework instantiates them reflectively. The application class and
 *       every activity are read from {@link PackageManager} at runtime, so nothing is hard-coded:
 *       a future rename in upstream source is invisible to us. On each candidate class we look for
 *       {@code finishNativeInitialization} in its own or an inherited declaration and hook the
 *       declaring class. Measured on Chrome 158: 10 manifest activities declare it, including
 *       {@code ChromeTabbedActivity}, and aliases resolve through {@code targetActivity}.
 *   <li><b>T3 — framework anchor.</b> The host application class is still derived from the live
 *       {@link Application#getClass()} and its {@code onCreate} is hooked as a last resort. This
 *       fires earlier than browser startup, so it only guarantees that an upgrade still yields a
 *       diagnosable attach rather than a silent no-op.
 * </ol>
 *
 * <p>Because every layer is either JNI-locked or manifest-derived, a Chrome update does not
 * require a new adapter or new hook code: the same module resolves the new build's real names at
 * runtime. What remains version-specific — and is deliberately not guessed — is the engine
 * artifact and its Chromium-tag gate.
 *
 * <p>All installations are best-effort: failures are recorded as gaps in the capability report
 * and never thrown into the host.
 */
public final class HookTargets {

    private static final String TAG = "CEM";

    /**
     * Class whose {@code @CalledByNative} methods signal browser-process startup completion.
     * The name is enforced by the JNI Zero keep rules; see the class comment.
     */
    public static final String BROWSER_STARTUP_CLASS =
            "org.chromium.content.browser.BrowserStartupControllerImpl";

    /** Methods in {@link #BROWSER_STARTUP_CLASS} with a build-level keep guarantee. */
    static final String[] BROWSER_STARTUP_METHODS = {
            "browserStartupComplete",
            "minimalBrowserStartupComplete",
    };

    /** Activity-level method that runs once the browser process is up. */
    static final String NATIVE_INIT_METHOD = "finishNativeInitialization";

    /** Only hook classes that belong to the Chromium code base. */
    private static final String CHROMIUM_PREFIX = "org.chromium.";

    /** Receives a callback argument for every resolved lifecycle entry point. */
    public interface Sink {
        void onBrowserProcessReady(String evidence);
    }

    /**
     * Receives every live {@link android.app.Activity} whose lifecycle entry
     * point fired. Used by the grafted extension UI to find a toolbar after the
     * activity's view tree exists; the observer must not throw into the host.
     */
    public interface ActivityObserver {
        void onActivityReady(@NonNull android.app.Activity activity);
    }

    private static volatile ActivityObserver sActivityObserver;

    /** Installs (or clears) the activity observer. Safe to call at any time. */
    public static void setActivityObserver(@Nullable ActivityObserver observer) {
        sActivityObserver = observer;
    }

    /**
     * Declaring classes already hooked by {@link #installManifestDerivedHooks}.
     * Process-wide so the post-startup retry does not double-hook.
     */
    private static final Set<Class<?>> sHookedDeclarations = new HashSet<>();

    /** Result of resolution: what was installed and what was missing. */
    public static final class Resolution {
        public final List<String> hooks = new ArrayList<>();
        public final List<String> gaps = new ArrayList<>();

        public boolean ok() {
            return !hooks.isEmpty();
        }
    }

    private HookTargets() {}

    /**
     * Resolves every hook strategy and installs the ones that apply.
     *
     * @param app  the live host application (its class name is manifest-derived)
     * @param loader the host class loader ({@code lpparam.classLoader})
     * @param sink invoked on every lifecycle event, with a short evidence string
     */
    @NonNull
    public static Resolution install(@NonNull Application app,
                                     @NonNull ClassLoader loader,
                                     @NonNull Sink sink) {
        sApplication = app;
        Resolution resolution = new Resolution();
        installJniLockedHooks(loader, sink, resolution);
        installManifestDerivedHooks(app, loader, sink, resolution);
        installApplicationFallback(app, loader, sink, resolution);
        return resolution;
    }

    /**
     * Installs only the names that are available before any split APK is attached:
     * the JNI-locked anchor and the framework Application fallback.
     *
     * <p>Measured on Chrome 158: at {@code Application.onCreate} time the class
     * loader cannot yet resolve classes that live in {@code split_chrome.apk}
     * ({@code ChromeTabbedActivity}, {@code Profile}) — only {@code base.apk}
     * classes are visible. {@link #installManifestDerivedHooks} is therefore
     * retried once the browser process is up, when Chrome has attached its
     * splits; see {@link #hookManifestEntriesLate}.
     */
    @NonNull
    public static Resolution installEarly(@NonNull Application app,
                                          @NonNull ClassLoader loader,
                                          @NonNull Sink sink) {
        sApplication = app;
        Resolution resolution = new Resolution();
        installJniLockedHooks(loader, sink, resolution);
        installApplicationFallback(app, loader, sink, resolution);
        return resolution;
    }

    /**
     * Retries manifest-derived hooks. Safe to call more than once: classes whose
     * declaring class has already been hooked are skipped by the process-wide
     * guard, so repeated passes never stack duplicate hooks.
     *
     * <p>Measured on Chrome 158: the {@code browserStartupComplete} callback can
     * fire a few milliseconds before SplitCompat attaches {@code split_chrome.apk},
     * at which point every split-hosted activity still fails {@code Class.forName}.
     * Callers therefore retry until {@link Resolution#ok()} or a deadline.
     */
    @NonNull
    public static Resolution hookManifestEntriesLate(@NonNull Application app,
                                                     @NonNull ClassLoader loader,
                                                     @NonNull Sink sink) {
        Resolution resolution = new Resolution();
        installManifestDerivedHooks(app, loader, sink, resolution);
        return resolution;
    }

    /** True once any manifest-derived (T2) hook has been installed in this process. */
    public static boolean manifestHooksInstalled() {
        return !sHookedDeclarations.isEmpty();
    }

    // ------------------------------------------------------------------
    // T1: names locked by the JNI Zero proguard rules
    // ------------------------------------------------------------------

    private static void installJniLockedHooks(@NonNull ClassLoader loader,
                                              @NonNull Sink sink,
                                              @NonNull Resolution resolution) {
        Class<?> cls;
        try {
            cls = XposedHelpers.findClassIfExists(BROWSER_STARTUP_CLASS, loader);
        } catch (Throwable t) {
            resolution.gaps.add("T1 class lookup failed: " + t.getClass().getSimpleName());
            return;
        }
        if (cls == null) {
            resolution.gaps.add("T1 " + BROWSER_STARTUP_CLASS + " not found");
            return;
        }
        for (String method : BROWSER_STARTUP_METHODS) {
            Set<XC_MethodHook.Unhook> unhooks;
            try {
                // hookAllMethods rather than findAndHookMethod: the parameter list may gain
                // fields in a future milestone, and the method name is what is guaranteed.
                unhooks = XposedBridge.hookAllMethods(cls, method, callback(sink,
                        "T1 " + BROWSER_STARTUP_CLASS + "#" + method));
            } catch (Throwable t) {
                resolution.gaps.add("T1 hook " + method + " failed: " + t.getClass().getSimpleName());
                continue;
            }
            if (unhooks != null && !unhooks.isEmpty()) {
                resolution.hooks.add("T1 " + BROWSER_STARTUP_CLASS + "#" + method);
            } else {
                resolution.gaps.add("T1 " + method + " has no hookable declaration");
            }
        }
    }

    // ------------------------------------------------------------------
    // T2: names read from the live AndroidManifest through PackageManager
    // ------------------------------------------------------------------

    private static void installManifestDerivedHooks(@NonNull Application app,
                                                    @NonNull ClassLoader loader,
                                                    @NonNull Sink sink,
                                                    @NonNull Resolution resolution) {
        Set<String> candidates = manifestClassNames(app);
        if (candidates.isEmpty()) {
            resolution.gaps.add("T2 no manifest activities resolved");
            return;
        }
        // Hook each declaring class once per process: several activities inherit
        // the same implementation, and the late retry runs this again after the
        // split APKs are attached. A per-call set would install duplicate hooks
        // on the second pass.
        Set<Class<?>> hookedDeclarations = sHookedDeclarations;
        int examined = 0;
        int loaded = 0;
        int withMethod = 0;
        for (String name : candidates) {
            if (name == null || !name.startsWith(CHROMIUM_PREFIX)) {
                continue;
            }
            examined++;
            Class<?> cls = loadWithFallback(name, loader);
            if (cls == null) {
                continue;
            }
            loaded++;
            // Resolve the class that actually declares the method. It may be an
            // R8-renamed intermediate base (`e91`) when several activities share
            // one implementation; hooking the declaration is correct precisely
            // because it covers every manifest subclass at once, and it does not
            // depend on the renamed name remaining stable: it is discovered from
            // the live superclass chain, not hard-coded.
            Class<?> declaring = findDeclaringClass(cls, NATIVE_INIT_METHOD);
            if (declaring == null) {
                continue;
            }
            withMethod++;
            if (!hookedDeclarations.add(declaring)) {
                continue;
            }
            Set<XC_MethodHook.Unhook> unhooks;
            try {
                unhooks = XposedBridge.hookAllMethods(declaring, NATIVE_INIT_METHOD,
                        callback(sink, "T2 " + declaring.getName() + "#" + NATIVE_INIT_METHOD));
            } catch (Throwable t) {
                resolution.gaps.add("T2 hook " + declaring.getName()
                        + " failed: " + t.getClass().getSimpleName());
                continue;
            }
            if (unhooks != null && !unhooks.isEmpty()) {
                String label = "T2 " + declaring.getName() + "#" + NATIVE_INIT_METHOD;
                if (declaring == cls) {
                    resolution.hooks.add(label);
                } else {
                    // Declared on a shared base; name it after the manifest
                    // activity that led us there, and record the base too.
                    resolution.hooks.add(label + " (declared by " + cls.getName()
                            + "'s base)");
                }
            }
        }
        if (examined > 0 && resolution.hooks.isEmpty()) {
            resolution.gaps.add("T2 examined " + examined + ", loaded " + loaded
                    + ", declared " + NATIVE_INIT_METHOD + " on " + withMethod
                    + " but installed no hook");
            if (loaded == 0) {
                // The names came back from PackageManager; show a sample so the
                // cause (relative names, obfuscation, wrong loader) is visible.
                StringBuilder sample = new StringBuilder("T2 sample names:");
                int shown = 0;
                for (String name : candidates) {
                    if (shown++ >= 5) {
                        break;
                    }
                    sample.append(" [").append(name).append(']');
                }
                resolution.gaps.add(sample.toString());
            }
        }
    }

    /**
     * Loads a class, retrying through the application's split-aware loader when
     * the module-provided loader cannot see it.
     *
     * <p>LSPosed supplies a loader that is bound to the process's base APK. On
     * split-installed Chrome that loader cannot resolve any class living in
     * {@code split_chrome.apk} or {@code split_on_demand.apk}, so a plain
     * {@code Class.forName(name, false, lpparam.classLoader)} reports
     * ClassNotFoundException for classes that are demonstrably present in the
     * installed package. The application's own loader (reached from live host
     * objects) does see them.
     */
    @Nullable
    private static Class<?> loadWithFallback(@NonNull String name,
                                             @NonNull ClassLoader primary) {
        try {
            return Class.forName(name, false, primary);
        } catch (Throwable ignored) {
            // Fall through to the app loader.
        }
        Application app = sApplication;
        if (app == null) {
            return null;
        }
        ClassLoader appLoader = splitAwareLoader(app, primary);
        if (appLoader == primary) {
            return null;
        }
        try {
            return Class.forName(name, false, appLoader);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * The live Application, recorded by {@link #install} so class loading can
     * reach the split-aware loader without threading a context through every call.
     */
    private static volatile Application sApplication;

    /**
     * Collects application/activity class names from the merged manifest, which includes the
     * split APKs because PackageManager returns the installed package as one record.
     *
     * <p>Aliases are resolved to their {@code targetActivity}, and both the alias name and the
     * target are included: the alias name is never a class, but including it costs one failed
     * {@code Class.forName} and keeps the logic simple.
     */
    @NonNull
    private static Set<String> manifestClassNames(@NonNull Application app) {
        Set<String> names = new LinkedHashSet<>();
        PackageManager pm = app.getPackageManager();
        String pkg = app.getPackageName();

        try {
            Intent launch = pm.getLaunchIntentForPackage(pkg);
            if (launch != null) {
                ComponentName component = launch.getComponent();
                if (component != null) {
                    names.add(component.getClassName());
                    String target = resolveTargetActivity(pm, component);
                    if (target != null) {
                        names.add(target);
                    }
                }
            }
        } catch (Throwable ignored) {
            // Launch intent is a convenience; activities below cover the normal path.
        }

        try {
            PackageInfo info = pm.getPackageInfo(pkg, PackageManager.GET_ACTIVITIES);
            if (info.activities != null) {
                for (ActivityInfo activity : info.activities) {
                    if (activity == null) {
                        continue;
                    }
                    if (activity.name != null) {
                        names.add(activity.name);
                    }
                    if (activity.targetActivity != null) {
                        names.add(activity.targetActivity);
                    }
                }
            }
        } catch (Throwable ignored) {
            // Fall through with whatever the launch intent gave us.
        }
        return names;
    }

    @Nullable
    private static String resolveTargetActivity(@NonNull PackageManager pm,
                                                @NonNull ComponentName component) {
        try {
            ActivityInfo info = pm.getActivityInfo(component, 0);
            return info == null ? null : info.targetActivity;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Walks the superclass chain looking for a declaration of {@code methodName}.
     *
     * <p>The match is name-only on purpose: a future milestone may change the parameter list, and
     * a signature check would turn a still-valid hook into a false negative. Xposed installs the
     * hook on the declaration set, not on a signature.
     */
    @Nullable
    private static Class<?> findDeclaringClass(@NonNull Class<?> cls, @NonNull String methodName) {
        for (Class<?> current = cls; current != null && current != Object.class;
                current = current.getSuperclass()) {
            for (java.lang.reflect.Method method : current.getDeclaredMethods()) {
                if (methodName.equals(method.getName())) {
                    return current;
                }
            }
        }
        return null;
    }

    /**
     * Returns the class loader that can actually see split-APK classes.
     *
     * <p>Measured on Chrome 158: {@code lpparam.classLoader} resolves only
     * {@code base.apk} classes, so {@code ChromeTabbedActivity} and
     * {@code Profile} throw {@code ClassNotFoundException} through it even after
     * the browser process is up. The split APKs are attached by SplitCompat to
     * the application's own loader, which is reachable from a live host object
     * (the Application instance's class). Walking up each candidate's loader is
     * therefore both necessary and stable across upgrades: it does not depend on
     * any class or method name.
     */
    @NonNull
    public static ClassLoader splitAwareLoader(@NonNull Application app,
                                               @NonNull ClassLoader fallback) {
        ClassLoader fromApp = app.getClass().getClassLoader();
        if (fromApp != null && fromApp != fallback) {
            return fromApp;
        }
        // The Application class itself may come from base.apk, in which case its
        // loader is the same one. In that case try the app context's package
        // manager-created loader: context.getClassLoader() is the app's loader.
        ClassLoader fromContext = app.getBaseContext() != null
                ? app.getBaseContext().getClassLoader() : null;
        return fromContext != null ? fromContext : fallback;
    }

    // ------------------------------------------------------------------
    // T3: framework fallback
    // ------------------------------------------------------------------

    private static void installApplicationFallback(@NonNull Application app,
                                                   @NonNull ClassLoader loader,
                                                   @NonNull Sink sink,
                                                   @NonNull Resolution resolution) {
        // The application class name comes from the live object, so it is correct for any build.
        String className = app.getClass().getName();
        if (!className.startsWith(CHROMIUM_PREFIX)) {
            return;
        }
        Class<?> declaring = findDeclaringClass(app.getClass(), "onCreate");
        if (declaring == null) {
            return;
        }
        try {
            Set<XC_MethodHook.Unhook> unhooks = XposedBridge.hookAllMethods(declaring, "onCreate",
                    callback(sink, "T3 " + declaring.getName() + "#onCreate"));
            if (unhooks != null && !unhooks.isEmpty()) {
                resolution.hooks.add("T3 " + declaring.getName() + "#onCreate");
            }
        } catch (Throwable t) {
            resolution.gaps.add("T3 hook failed: " + t.getClass().getSimpleName());
        }
    }

    // ------------------------------------------------------------------

    @NonNull
    private static XC_MethodHook callback(@NonNull Sink sink, @NonNull String evidence) {
        return new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                // A hook must never throw into the host: an exception from Application.onCreate
                // or an activity lifecycle method would crash Chrome on launch.
                try {
                    sink.onBrowserProcessReady(evidence);
                } catch (Throwable ignored) {
                    // Sink implementations log their own failures.
                }
                Object self = param.thisObject;
                if (self instanceof android.app.Activity) {
                    ActivityObserver observer = sActivityObserver;
                    if (observer != null) {
                        try {
                            observer.onActivityReady((android.app.Activity) self);
                        } catch (Throwable ignored) {
                            // UI grafting is best-effort and must not reach the host.
                        }
                    }
                }
            }
        };
    }
}
