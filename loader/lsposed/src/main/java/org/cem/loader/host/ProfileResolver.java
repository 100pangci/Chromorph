// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

import android.app.Application;
import android.util.Log;

import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

/**
 * Resolves a live {@code Profile}'s native {@code BrowserContext*} from the
 * running host, structurally.
 *
 * <p>This is the first half of the {@code install_unpacked} acceptance path:
 * the engine's C ABI takes an opaque {@code BrowserContext*}, and the only
 * legitimate source of one is the host's own Java object graph. The resolver
 * therefore:
 *
 * <ol>
 *   <li>takes the host's regular profile from {@code ProfileManager}'s static
 *       <em>factory</em> (the method that returns a {@code Profile} and takes
 *       no arguments -- measured as {@code ProfileManager.b()Profile} on both
 *       Chrome 158 and ChromePublic 159; the name is obfuscated, so it is
 *       resolved by shape, not by name);
 *   <li>confirms the profile class implements {@code BrowserContextHandle}
 *       (a JNI-locked interface: the native side casts it);
 *   <li>calls the interface's {@code ()J} accessor, which is exactly what the
 *       host's own JNI bridge does for {@code getNativeBrowserContextPointer()}.
 * </ol>
 *
 * <p>Every step is evidence-producing and fail-closed: a missing piece yields
 * a diagnosis string and a 0 pointer, never a guess. The returned pointer is
 * only documented to be valid while the profile object is alive; the resolver
 * therefore returns the strong profile reference alongside the pointer so the
 * caller can keep it alive for the duration of the native call (see
 * {@link Resolution}).
 *
 * <p>Threading: {@code ProfileManager.getLastUsedRegularProfile()} in upstream
 * asserts the UI thread. Callers must run on the main looper; the acceptance
 * harness does, and the engine's install path asserts the same thread
 * natively.
 */
public final class ProfileResolver {

    private static final String TAG = "CEM";

    /**
     * The interface whose {@code ()J} accessor yields the BrowserContext
     * pointer. These are binary class names, not JNI descriptors:
     * {@link Class#forName} takes dotted names, so a descriptor-shaped string
     * would fail for every loader and the resolver would silently report
     * "not visible".
     */
    static final String BROWSER_CONTEXT_HANDLE =
            "org.chromium.content_public.browser.BrowserContextHandle";
    /** The class that owns the regular-profile factory. */
    static final String PROFILE_MANAGER =
            "org.chromium.chrome.browser.profiles.ProfileManager";
    /** The profile class itself; recorded for the diagnosis. */
    static final String PROFILE = "org.chromium.chrome.browser.profiles.Profile";

    private ProfileResolver() {}

    /** One resolution outcome: the pointer, the profile that owns it, and the evidence. */
    public static final class Resolution {
        /** Host-owned {@code BrowserContext*} as a raw address; 0 when unresolved. */
        public final long pointer;
        /** The live Java profile object, kept to document the pointer's lifetime. */
        @Nullable public final Object profile;
        /** Human-readable path taken, for logcat and the acceptance report. */
        @NonNull public final String evidence;

        Resolution(long pointer, @Nullable Object profile, @NonNull String evidence) {
            this.pointer = pointer;
            this.profile = profile;
            this.evidence = evidence;
        }

        public boolean ok() {
            return pointer != 0L;
        }

        @NonNull
        public String describe() {
            return "profile_ptr=" + (pointer == 0 ? "0" : "0x" + Long.toHexString(pointer))
                    + "; " + evidence;
        }
    }

    /**
     * Resolves the regular profile's BrowserContext pointer from the live host.
     *
     * @param app the host Application (its class is in {@code base.apk}; the
     *            profile classes are in {@code split_chrome.apk}, so the
     *            application's own loader is consulted first)
     * @return the resolution; {@link Resolution#ok()} is false with a diagnosis
     *         when anything is missing
     */
    @NonNull
    public static Resolution resolveRegularProfile(@NonNull Application app) {
        List<ClassLoader> loaders = candidateLoaders(app);

        Class<?> profileClass = loadClass(PROFILE, loaders);
        if (profileClass == null) {
            return new Resolution(0, null, "Profile class not visible; host dex not readable");
        }
        Class<?> handleClass = loadClass(BROWSER_CONTEXT_HANDLE, loaders);
        if (handleClass == null) {
            return new Resolution(0, null,
                    "BrowserContextHandle interface not visible");
        }
        if (!handleClass.isAssignableFrom(profileClass)) {
            return new Resolution(0, null,
                    "Profile does not implement BrowserContextHandle; refusing to read a pointer");
        }

        // Structural factory: a static no-arg method returning Profile. This is
        // getLastUsedRegularProfile() before R8 renames it. Requiring static
        // and no-arg is what separates it from instance accessors such as
        // getOriginalProfile() -- both return Profile, and matching by name
        // would be wrong on every renamed build.
        Method factory = null;
        String factoryName = null;
        for (Method method : profileClass.getDeclaredMethods()) {
            if (!Modifier.isStatic(method.getModifiers())) {
                continue;
            }
            if (method.getParameterCount() != 0) {
                continue;
            }
            if (method.getReturnType() != profileClass) {
                continue;
            }
            factory = method;
            factoryName = method.getName();
            break;
        }
        // The factory is declared on ProfileManager, not on Profile. Look it up
        // there first; the Profile scan above only documents the shape.
        Class<?> managerClass = loadClass(PROFILE_MANAGER, loaders);
        Object profile = null;
        if (managerClass != null) {
            for (Method method : managerClass.getDeclaredMethods()) {
                if (!Modifier.isStatic(method.getModifiers())) {
                    continue;
                }
                if (method.getParameterCount() != 0
                        || method.getReturnType() != profileClass) {
                    continue;
                }
                try {
                    method.setAccessible(true);
                    profile = method.invoke(null);
                    factoryName = "ProfileManager#" + method.getName();
                } catch (Throwable t) {
                    return new Resolution(0, null,
                            "ProfileManager factory " + method.getName() + " threw: " + t);
                }
                break;
            }
        }
        if (profile == null) {
            // Fall back to a static factory on Profile itself (some builds
            // place a helper there); same structural rule.
            if (factory != null) {
                try {
                    factory.setAccessible(true);
                    profile = factory.invoke(null);
                    factoryName = "Profile#" + factoryName;
                } catch (Throwable t) {
                    return new Resolution(0, null,
                            "Profile factory " + factoryName + " threw: " + t);
                }
            }
        }
        if (profile == null) {
            return new Resolution(0, null,
                    "no static no-arg Profile factory found (ProfileManager/Profile)");
        }

        // The ()J accessor on the interface. The host's own JNI bridge calls
        // exactly this method for getNativeBrowserContextPointer(). Look it up
        // on the interface first so an overridden instance method in a
        // subclass cannot redirect us to a different value.
        Method accessor = null;
        for (Method method : handleClass.getDeclaredMethods()) {
            if (method.getParameterCount() == 0 && method.getReturnType() == long.class) {
                accessor = method;
                break;
            }
        }
        if (accessor == null) {
            return new Resolution(0, profile,
                    "BrowserContextHandle has no ()J accessor; cannot read the pointer");
        }
        long pointer;
        try {
            accessor.setAccessible(true);
            pointer = (Long) accessor.invoke(profile);
        } catch (Throwable t) {
            return new Resolution(0, profile,
                    "BrowserContextHandle accessor threw: " + t);
        }
        if (pointer == 0L) {
            return new Resolution(0, profile,
                    factoryName + " returned a profile whose pointer is 0 "
                            + "(profile not initialized yet?)");
        }
        return new Resolution(pointer, profile,
                factoryName + " -> " + profileClasses(profile) + "."
                        + accessor.getName() + "()J");
    }

    /** Simple names of the profile's class and its superclasses, for the report. */
    @NonNull
    private static String profileClasses(@NonNull Object profile) {
        StringBuilder sb = new StringBuilder();
        for (Class<?> c = profile.getClass(); c != null; c = c.getSuperclass()) {
            if (sb.length() > 0) {
                sb.append(" < ");
            }
            sb.append(c.getSimpleName().isEmpty() ? c.getName() : c.getSimpleName());
            if (c.getSuperclass() == Object.class) {
                break;
            }
        }
        return sb.toString();
    }

    /** Host loaders in the order measured to work: application, context, thread. */
    @NonNull
    private static List<ClassLoader> candidateLoaders(@NonNull Application app) {
        List<ClassLoader> loaders = new ArrayList<>(3);
        ClassLoader fromApp = app.getClass().getClassLoader();
        if (fromApp != null) {
            loaders.add(fromApp);
        }
        ClassLoader fromContext = app.getBaseContext() != null
                ? app.getBaseContext().getClassLoader() : null;
        if (fromContext != null && fromContext != fromApp) {
            loaders.add(fromContext);
        }
        ClassLoader thread = Thread.currentThread().getContextClassLoader();
        if (thread != null && !loaders.contains(thread)) {
            loaders.add(thread);
        }
        return loaders;
    }

    @Nullable
    private static Class<?> loadClass(@NonNull String name, @NonNull List<ClassLoader> loaders) {
        for (ClassLoader loader : loaders) {
            try {
                // initialize=false: resolving the class must not run host static
                // initializers as a side effect of a probe.
                return Class.forName(name, false, loader);
            } catch (Throwable ignored) {
                // try the next loader
            }
        }
        Log.d(TAG, "CEM profile resolver: not visible: " + name);
        return null;
    }
}
