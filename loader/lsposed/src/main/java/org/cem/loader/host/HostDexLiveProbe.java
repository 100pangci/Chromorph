// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

import android.app.Application;
import android.util.Log;

import org.cem.loader.capability.CapabilityIds;

import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Exercises the DEX-level host contracts instead of only observing that their
 * classes exist.
 *
 * <p>Class presence is a DISCOVERED fact; the capability registry only accepts
 * AVAILABLE after the contract itself ran. Three contracts have a real object
 * to call on an official Chrome process:
 *
 * <ul>
 *   <li>{@code host.browser_process} — the host's own
 *       {@code BrowserStartupControllerImpl.getInstance()} answers
 *       {@code isFullBrowserStarted()};
 *   <li>{@code profile.regular} — {@code ProfileResolver} reaches the real
 *       regular Profile factory and reads its {@code BrowserContextHandle}
 *       pointer;
 *   <li>{@code tabs.model_list} / {@code tabs.model_active} — the live
 *       {@code TabModel} snapshot the tab bridge already enumerates.
 * </ul>
 *
 * <p>Every call runs on the main looper because the host asserts that thread
 * for its Profile factory and tab models. Failures are reported as absent
 * evidence, never as a guessed success.
 */
public final class HostDexLiveProbe {

    private static final String TAG = "CEM";

    private HostDexLiveProbe() {}

    /** One exercised DEX contract. */
    public static final class Read {
        public final boolean available;
        public final String detail;
        public final Map<String, String> facts;

        Read(boolean available, String detail, Map<String, String> facts) {
            this.available = available;
            this.detail = detail == null ? "" : detail;
            this.facts = facts == null ? new LinkedHashMap<String, String>() : facts;
        }

        static Read unavailable(String reason) {
            return new Read(false, reason, null);
        }
    }

    /** Runs one probe on the main looper and returns the bounded result. */
    public static Read probe(final Application app, final String capabilityId) {
        if (app == null) {
            return Read.unavailable("no host Application");
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            return read(app, capabilityId);
        }
        final Read[] out = new Read[1];
        final CountDownLatch latch = new CountDownLatch(1);
        new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                try {
                    out[0] = read(app, capabilityId);
                } catch (Throwable t) {
                    out[0] = Read.unavailable("host call failed: " + t);
                } finally {
                    latch.countDown();
                }
            }
        });
        try {
            if (!latch.await(3, TimeUnit.SECONDS)) {
                return Read.unavailable("host call timed out");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Read.unavailable("interrupted while calling the host");
        }
        return out[0] == null ? Read.unavailable("no host result") : out[0];
    }

    private static Read read(Application app, String capabilityId) {
        Read result;
        if (CapabilityIds.HOST_BROWSER_PROCESS.equals(capabilityId)) {
            result = browserProcess(app);
        } else if (CapabilityIds.PROFILE_REGULAR.equals(capabilityId)) {
            result = regularProfile(app);
        } else if (CapabilityIds.TAB_MODEL_LIST.equals(capabilityId)) {
            result = tabList();
        } else if (CapabilityIds.TAB_MODEL_ACTIVE.equals(capabilityId)) {
            result = activeTab();
        } else {
            result = Read.unavailable("no exercised contract for " + capabilityId);
        }
        // The refresh path re-runs this probe every few seconds. Log the
        // browser-process diagnosis only when it changes, so a host build whose
        // controller shape differs leaves one explanatory line instead of
        // silently staying RESOLVED.
        if (CapabilityIds.HOST_BROWSER_PROCESS.equals(capabilityId)
                && !result.available) {
            synchronized (HostDexLiveProbe.class) {
                if (!result.detail.equals(sLastBrowserProcessDetail)) {
                    sLastBrowserProcessDetail = result.detail;
                    Log.i(TAG, "CEM browser_process probe: " + result.detail);
                }
            }
        }
        return result;
    }

    /** Last logged browser-process diagnosis; avoids a 5 s log repetition. */
    private static volatile String sLastBrowserProcessDetail = "";

    private static Read browserProcess(Application app) {
        Class<?> impl = HostProbe.hostClass(
                "org.chromium.content.browser.BrowserStartupControllerImpl",
                app.getClassLoader());
        if (impl == null) {
            return Read.unavailable("BrowserStartupControllerImpl not visible");
        }
        try {
            // The singleton factory is obfuscated/renamed per build and has
            // moved between a no-arg static and a Context-taking static.
            // Resolve it by shape: a static returning the controller type that
            // takes either nothing or the host Application. Matching by shape
            // is what the host's own call sites compile to after R8.
            Object controller = null;
            String factory = null;
            for (Class<?> current = impl; current != null && current != Object.class;
                    current = current.getSuperclass()) {
                for (Method method : current.getDeclaredMethods()) {
                    if (!java.lang.reflect.Modifier.isStatic(method.getModifiers())) {
                        continue;
                    }
                    Class<?> returnType = method.getReturnType();
                    if (returnType == void.class || returnType.isPrimitive()) {
                        continue;
                    }
                    if (!returnType.isAssignableFrom(impl)
                            && !impl.isAssignableFrom(returnType)) {
                        continue;
                    }
                    int count = method.getParameterCount();
                    boolean contextFactory = count == 1
                            && method.getParameterTypes()[0].isInstance(app);
                    if (count != 0 && !contextFactory) {
                        continue;
                    }
                    try {
                        method.setAccessible(true);
                        Object value = count == 0 ? method.invoke(null)
                                : method.invoke(null, app);
                        if (value != null) {
                            controller = value;
                            factory = current.getSimpleName() + "#" + method.getName()
                                    + (count == 0 ? "()" : "(Context)");
                            break;
                        }
                    } catch (Throwable ignored) {
                        // a factory that throws is not usable; try the next one
                    }
                }
                if (controller != null) {
                    break;
                }
            }
            if (controller == null) {
                // Keep the named lookup as a last resort for builds where the
                // shape scan was too strict.
                for (String name : new String[]{"getInstance", "get", "instance"}) {
                    try {
                        Method method = impl.getMethod(name);
                        Object value = method.invoke(null);
                        if (value != null) {
                            controller = value;
                            factory = name + "()";
                            break;
                        }
                    } catch (NoSuchMethodException ignored) {
                        // try the next name
                    }
                }
            }
            if (controller == null) {
                return Read.unavailable(
                        "no BrowserStartupController factory answered");
            }
            boolean full = false;
            String startedName = null;
            Method started = null;
            for (String name : new String[]{"isFullBrowserStarted",
                    "isBrowserStartupComplete", "isStartupSuccessfullyCompleted"}) {
                try {
                    started = controller.getClass().getMethod(name);
                    startedName = name;
                    break;
                } catch (NoSuchMethodException ignored) {
                    // try the next accessor name
                }
            }
            if (started == null) {
                // Released builds rename the accessor (measured: f()boolean).
                // Use it only when exactly one unnamed no-arg boolean remains
                // after removing a method whose meaning is known to differ;
                // two candidates would be a guess, not evidence.
                java.util.List<Method> candidates = new java.util.ArrayList<>();
                for (Class<?> current = controller.getClass();
                        current != null && current != Object.class;
                        current = current.getSuperclass()) {
                    for (Method method : current.getDeclaredMethods()) {
                        if (java.lang.reflect.Modifier.isStatic(method.getModifiers())
                                || method.getParameterCount() != 0) {
                            continue;
                        }
                        Class<?> returnType = method.getReturnType();
                        if (returnType != boolean.class && returnType != Boolean.class) {
                            continue;
                        }
                        if ("shouldStartGpuProcessOnBrowserStartup".equals(
                                method.getName())) {
                            continue;
                        }
                        candidates.add(method);
                    }
                }
                if (candidates.size() == 1) {
                    started = candidates.get(0);
                    startedName = started.getName() + " (structural)";
                }
            }
            if (started != null) {
                try {
                    started.setAccessible(true);
                    Object value = started.invoke(controller);
                    full = value instanceof Boolean && (Boolean) value;
                } catch (Throwable t) {
                    return Read.unavailable(
                            "started-state accessor threw: " + t);
                }
            }
            if (startedName == null) {
                // One-time shape dump: the names are R8-renamed on released
                // builds, so the diagnosis must name what the controller
                // actually exposes instead of guessing again on the next run.
                return Read.unavailable(
                        "controller has no started-state accessor; exposes "
                                + methodShape(impl));
            }
            Map<String, String> facts = new LinkedHashMap<>();
            facts.put("controller", impl.getName());
            facts.put("factory", factory);
            facts.put("instance", controller.getClass().getName());
            facts.put("started_accessor", startedName);
            facts.put("full_browser_started", Boolean.toString(full));
            return full
                    ? new Read(true, "real BrowserStartupController instance reported "
                            + "full browser started", facts)
                    : Read.unavailable("full browser not started yet");
        } catch (Throwable t) {
            Log.w(TAG, "CEM host.browser_process probe failed", t);
            return Read.unavailable("BrowserStartupController call failed: " + t);
        }
    }

    /** One-line shape dump of a class's no-arg accessors and static factories. */
    private static String methodShape(Class<?> type) {
        StringBuilder out = new StringBuilder();
        for (Class<?> current = type; current != null && current != Object.class;
                current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                boolean interesting = method.getParameterCount() == 0
                        && (method.getReturnType() == boolean.class
                        || method.getReturnType() == Boolean.class);
                boolean factory = java.lang.reflect.Modifier.isStatic(
                        method.getModifiers());
                if (!interesting && !factory) {
                    continue;
                }
                if (out.length() > 0) {
                    out.append("; ");
                }
                out.append(current.getSimpleName()).append('.')
                        .append(method.getName()).append("()")
                        .append(method.getReturnType().getSimpleName());
            }
        }
        return out.length() == 0 ? "(none)" : out.toString();
    }

    private static Read regularProfile(Application app) {
        try {
            ProfileResolver.Resolution resolution =
                    ProfileResolver.resolveRegularProfile(app);
            if (!resolution.ok()) {
                return Read.unavailable(resolution.describe());
            }
            Map<String, String> facts = new LinkedHashMap<>();
            facts.put("profile_ptr", "0x" + Long.toHexString(resolution.pointer));
            facts.put("profile_class", resolution.profile == null ? "unknown"
                    : resolution.profile.getClass().getName());
            return new Read(true, "real Profile factory returned a BrowserContext: "
                    + resolution.describe(), facts);
        } catch (Throwable t) {
            return Read.unavailable("Profile factory call failed: " + t);
        }
    }

    private static Read tabList() {
        List<HostTabBridge.TabView> tabs = HostTabBridge.snapshot();
        if (tabs.isEmpty()) {
            return Read.unavailable("TabModel currently has no tabs");
        }
        StringBuilder ids = new StringBuilder();
        for (HostTabBridge.TabView tab : tabs) {
            if (ids.length() > 0) {
                ids.append(',');
            }
            ids.append(tab.hostTabId);
        }
        Map<String, String> facts = new LinkedHashMap<>();
        facts.put("tabs", Integer.toString(tabs.size()));
        facts.put("tab_ids", ids.toString());
        return new Read(true, "enumerated " + tabs.size()
                + " live tabs from the host TabModel: " + ids, facts);
    }

    private static Read activeTab() {
        for (HostTabBridge.TabView tab : HostTabBridge.snapshot()) {
            if (tab.active) {
                Map<String, String> facts = new LinkedHashMap<>();
                facts.put("tab_id", Integer.toString(tab.hostTabId));
                facts.put("url", tab.url);
                facts.put("incognito", Boolean.toString(tab.incognito));
                return new Read(true, "read the active tab from the real TabModel: id="
                        + tab.hostTabId + " url=" + tab.url, facts);
            }
        }
        return Read.unavailable("no active tab in the current TabModel");
    }
}