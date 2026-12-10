// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.enginehost;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import org.cem.loader.capability.CapabilityIds;
import org.cem.loader.ipc.IpcException;
import org.cem.loader.ipc.IpcPeer;
import org.cem.loader.ipc.Json;

import org.chromium.chrome.browser.init.ChromeBrowserInitializer;
import org.chromium.chrome.browser.profiles.Profile;
import org.chromium.chrome.browser.profiles.ProfileManager;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Engine runtime backed by an embedded Chromium browser process.
 *
 * <p>This is the real runtime, not a facade: the host APK is a Chromium build
 * with the extension system compiled in, and this class starts that browser
 * process, takes the regular {@link Profile} it creates, and answers every
 * extension question from the profile's real
 * {@code extensions::ExtensionRegistry}. The runtime is only READY once the
 * browser process is up and the extension system reports itself ready; before
 * that, capability negotiation says DEGRADED/UNSUPPORTED instead of
 * fabricating AVAILABLE.
 *
 * <p>Threading: browser startup and every registry access run on the UI
 * thread. IPC requests arrive on the service's dispatch threads, so each
 * request is posted to the UI thread and the caller blocks on its own worker
 * thread. The UI thread is never blocked waiting for a request.
 *
 * <p>Ownership: the profile belongs to the browser process that this app's
 * Application created. Nothing here reaches into another app's Profile, and no
 * Chrome user data is read: the host has its own application data directory
 * and its own profile directory.
 */
public final class NativeEngineRuntime implements EngineRuntime {

    private static final String TAG = "CEMEngine";

    /** Longest the HELLO_ACK may wait for the runtime; the handshake is 10s. */
    private static final long CAPABILITY_WAIT_MS = 8000;
    /** How long a registry request may wait for the UI thread. */
    private static final long UI_CALL_TIMEOUT_MS = 8000;
    /** How long startup may take before the runtime reports FAILED. */
    private static final long READY_DEADLINE_MS = 30000;
    /** Poll interval while the extension system finishes loading. */
    private static final long POLL_INTERVAL_MS = 150;
    /** Poll interval while browser startup finishes adding the profile. */
    private static final long PROFILE_POLL_INTERVAL_MS = 100;

    /**
     * Browser startup is process-wide. A Service instance can be recreated in
     * the same process (unbind then bind again), and Chromium's synchronous
     * startup is not meant to run twice, so the one-shot is guarded here
     * rather than relying on the service lifetime.
     */
    private static final Object STARTUP_LOCK = new Object();
    private static boolean sBrowserStartupRan;

    private enum Stage {
        HOST_STARTED,
        BROWSER_STARTING,
        PROFILE_READY,
        EXTENSIONS_READY,
        FAILED
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final CountDownLatch terminal = new CountDownLatch(1);

    private volatile Stage stage = Stage.HOST_STARTED;
    private volatile String failure = "";
    private volatile Map<String, Object> nativeStatus = Collections.emptyMap();
    private volatile List<Map<String, Object>> capabilities = initialCapabilities();
    private volatile boolean extensionListUsable;
    private volatile String listProbeJson = "";
    private long readyDeadlineUptimeMs;
    private boolean shutdownRequested;

    private final Runnable poller = new Runnable() {
        @Override
        public void run() {
            pollRuntime();
        }
    };

    private final Runnable profilePoller = new Runnable() {
        @Override
        public void run() {
            waitForProfileAndAttach();
        }
    };

    private NativeEngineRuntime() {}

    /**
     * Creates and starts the runtime. Returns immediately; the service's
     * session can be bound while the browser process is still starting, and
     * capability negotiation waits for the ladder to reach READY or FAILED.
     */
    public static NativeEngineRuntime create(Context context) {
        // The context is not retained: the browser process and its profile
        // own all runtime state, and this class must not keep an Activity or
        // Service context alive.
        final NativeEngineRuntime runtime = new NativeEngineRuntime();
        runtime.mainHandler.post(new Runnable() {
            @Override
            public void run() {
                runtime.initialize();
            }
        });
        return runtime;
    }

    // ------------------------------------------------------------------
    // Startup and state ladder
    // ------------------------------------------------------------------

    private void initialize() {
        if (shutdownRequested) {
            return;
        }
        stage = Stage.BROWSER_STARTING;
        publishCapabilities();
        Log.i(TAG, "CEM native runtime: starting browser process");
        readyDeadlineUptimeMs = SystemClock.uptimeMillis() + READY_DEADLINE_MS;
        try {
            // The same synchronous startup path Chrome uses for its services
            // and synchronous activities: load the native library, run
            // ContentMain and wait for the browser process to exist. It creates
            // the regular profile as part of browser startup, so no Activity is
            // needed.
            startBrowserProcessOnce();
            waitForProfileAndAttach();
        } catch (Throwable t) {
            fail("browser process startup failed: " + t);
        }
    }

    /**
     * Runs Chromium's synchronous startup at most once per process.
     *
     * <p>This method runs on the UI thread. The lock is uncontended in normal
     * operation; it exists so a recreated Service cannot start a second
     * browser main loop.
     */
    private static void startBrowserProcessOnce() {
        synchronized (STARTUP_LOCK) {
            if (sBrowserStartupRan) {
                return;
            }
            ChromeBrowserInitializer.getInstance().handleSynchronousStartup();
            sBrowserStartupRan = true;
        }
    }

    /**
     * Waits for the regular profile to be added by browser startup, then
     * attaches the native runtime to it.
     *
     * <p>handleSynchronousStartup normally returns with the initial profile
     * already added, but the profile is created by profile_manager as part of
     * startup and Java's ProfileManager throws until its onProfileAdded
     * callback has run. Waiting with a deadline makes that ordering an
     * ordinary startup delay instead of a permanent FAILED state.
     */
    private void waitForProfileAndAttach() {
        if (shutdownRequested) {
            return;
        }
        Profile profile = null;
        try {
            if (ProfileManager.isInitialized()) {
                profile = ProfileManager.getLastUsedRegularProfile();
            }
        } catch (Throwable t) {
            // Documented behavior while startup has not added the profile.
            Log.i(TAG, "CEM native runtime: profile not ready yet: " + t);
        }
        if (profile == null) {
            if (SystemClock.uptimeMillis() >= readyDeadlineUptimeMs) {
                fail("browser startup completed but no regular profile was"
                        + " created within " + READY_DEADLINE_MS + " ms");
                return;
            }
            mainHandler.postDelayed(profilePoller, PROFILE_POLL_INTERVAL_MS);
            return;
        }
        stage = Stage.PROFILE_READY;
        publishCapabilities();
        Map<String, Object> attach = Json.parseObject(EngineHostBridge.attach(profile));
        Log.i(TAG, "CEM native runtime: profile attached: " + attach);
        mainHandler.post(poller);
    }

    private void pollRuntime() {
        if (shutdownRequested) {
            return;
        }
        try {
            Map<String, Object> status = Json.parseObject(EngineHostBridge.status());
            nativeStatus = status;
            String nativeState = String.valueOf(status.get("state"));
            if ("READY".equals(nativeState)) {
                // One real registry round trip is what upgrades the extension
                // list capability from "the API exists" to "the data flows".
                String probe = EngineHostBridge.listExtensions();
                Map<String, Object> probeResult = Json.parseObject(probe);
                boolean ok = Boolean.TRUE.equals(probeResult.get("ok"));
                extensionListUsable = ok;
                listProbeJson = probe;
                stage = Stage.EXTENSIONS_READY;
                publishCapabilities();
                terminal.countDown();
                Log.i(TAG, "CEM native runtime READY: " + status
                        + (ok ? "; registry probe ok" : "; registry probe failed: " + probe));
                return;
            }
            if ("FAILED".equals(nativeState)) {
                fail("extension runtime failed: " + status.get("reason"));
                return;
            }
            if (SystemClock.uptimeMillis() >= readyDeadlineUptimeMs) {
                fail("extension system did not become ready within "
                        + READY_DEADLINE_MS + " ms: " + status);
                return;
            }
            mainHandler.postDelayed(poller, POLL_INTERVAL_MS);
        } catch (Throwable t) {
            fail("runtime state polling failed: " + t);
        }
    }

    private void fail(String reason) {
        if (stage == Stage.FAILED) {
            return;
        }
        stage = Stage.FAILED;
        failure = reason == null ? "runtime failed" : reason;
        publishCapabilities();
        terminal.countDown();
        Log.e(TAG, "CEM native runtime FAILED: " + failure);
    }

    // ------------------------------------------------------------------
    // EngineRuntime
    // ------------------------------------------------------------------

    @Override
    public Map<String, Object> health() {
        Map<String, Object> health = new LinkedHashMap<>();
        boolean ready = stage == Stage.EXTENSIONS_READY;
        health.put("ok", Boolean.valueOf(ready));
        health.put("service", "reachable");
        health.put("protocol", Long.valueOf(EngineHostInfo.PROTOCOL_VERSION));
        health.put("host_build_id", EngineHostInfo.ENGINE_BUILD_ID);
        health.put("runtime_state", runtimeStateName());
        health.put("stage", stage.name());
        health.put("ladder", ladder());
        if (!ready) {
            health.put("reason", failure.isEmpty()
                    ? "runtime is " + stage.name()
                    : failure);
        }
        copyNativeStatusInto(health);
        return health;
    }

    @Override
    public Map<String, Object> state() {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("state", runtimeStateName());
        state.put("stage", stage.name());
        state.put("ladder", ladder());
        state.put("host_build_id", EngineHostInfo.ENGINE_BUILD_ID);
        state.put("protocol", Long.valueOf(EngineHostInfo.PROTOCOL_VERSION));
        state.put("reason", failure);
        copyNativeStatusInto(state);
        return state;
    }

    @Override
    public List<Map<String, Object>> capabilities() {
        if (stage != Stage.EXTENSIONS_READY && stage != Stage.FAILED) {
            // The HELLO_ACK is the one place a capability snapshot must be as
            // truthful as possible; start it before the browser answers.
            try {
                terminal.await(CAPABILITY_WAIT_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        return capabilities;
    }

    @Override
    public Map<String, Object> invoke(String method, Map<String, Object> params,
                                      IpcPeer.CancelToken token) throws IpcException {
        if (CapabilityIds.ENGINE_EXTENSION_LIST.equals(method)) {
            requireReady("engine.extension.list");
            Map<String, Object> result = parseNativeResult(
                    callOnUiThread(new Callable<String>() {
                        @Override
                        public String call() {
                            return EngineHostBridge.listExtensions();
                        }
                    }), "engine.extension.list");
            return result;
        }
        if (CapabilityIds.ENGINE_EXTENSION_GET.equals(method)) {
            requireReady("engine.extension.get");
            Object rawId = params.get("id");
            if (!(rawId instanceof String) || ((String) rawId).isEmpty()) {
                throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                        "engine.extension.get requires a non-empty id");
            }
            final String id = (String) rawId;
            return parseNativeResult(
                    callOnUiThread(new Callable<String>() {
                        @Override
                        public String call() {
                            return EngineHostBridge.getExtension(id);
                        }
                    }), "engine.extension.get");
        }
        throw new IpcException(IpcException.Code.NOT_AVAILABLE,
                method + " is not implemented by this engine runtime build;"
                        + " the capability must stay UNSUPPORTED until it is");
    }

    @Override
    public void shutdown() {
        shutdownRequested = true;
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (stage == Stage.PROFILE_READY || stage == Stage.EXTENSIONS_READY) {
                        EngineHostBridge.shutdown();
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "CEM native runtime shutdown failed", t);
                }
            }
        });
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private void requireReady(String what) throws IpcException {
        if (stage != Stage.EXTENSIONS_READY) {
            throw new IpcException(IpcException.Code.NOT_AVAILABLE,
                    what + " unavailable: runtime is " + stage.name()
                            + (failure.isEmpty() ? "" : " (" + failure + ")"));
        }
    }

    private Map<String, Object> parseNativeResult(String json, String what)
            throws IpcException {
        Map<String, Object> result;
        try {
            result = Json.parseObject(json);
        } catch (Throwable t) {
            throw new IpcException(IpcException.Code.INTERNAL,
                    what + " returned unparseable native result: " + t, t);
        }
        if (!Boolean.TRUE.equals(result.get("ok"))) {
            Object detail = result.get("detail");
            throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                    what + " failed: " + (detail == null ? result : detail));
        }
        return result;
    }

    private String callOnUiThread(final Callable<String> call) throws IpcException {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                return call.call();
            } catch (Exception e) {
                throw new IpcException(IpcException.Code.INTERNAL,
                        "native call failed on UI thread", e);
            }
        }
        final AtomicReference<String> result = new AtomicReference<>();
        final AtomicReference<Throwable> error = new AtomicReference<>();
        final CountDownLatch done = new CountDownLatch(1);
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    result.set(call.call());
                } catch (Throwable t) {
                    error.set(t);
                } finally {
                    done.countDown();
                }
            }
        });
        try {
            if (!done.await(UI_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                throw new IpcException(IpcException.Code.TIMEOUT,
                        "native runtime did not answer within "
                                + UI_CALL_TIMEOUT_MS + " ms");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IpcException(IpcException.Code.CANCELLED,
                    "native call interrupted", e);
        }
        if (error.get() != null) {
            throw new IpcException(IpcException.Code.INTERNAL,
                    "native call failed: " + error.get(), error.get());
        }
        return result.get();
    }

    private String runtimeStateName() {
        switch (stage) {
            case EXTENSIONS_READY:
                return "READY";
            case FAILED:
                return "FAILED";
            case HOST_STARTED:
            case BROWSER_STARTING:
            case PROFILE_READY:
            default:
                return "INITIALIZING";
        }
    }

    private List<String> ladder() {
        return Arrays.asList(
                Stage.HOST_STARTED.name(),
                Stage.BROWSER_STARTING.name(),
                Stage.PROFILE_READY.name(),
                Stage.EXTENSIONS_READY.name());
    }

    private void copyNativeStatusInto(Map<String, Object> target) {
        Map<String, Object> status = nativeStatus;
        if (status == null || status.isEmpty()) {
            return;
        }
        for (Map.Entry<String, Object> entry : status.entrySet()) {
            if (!target.containsKey(entry.getKey())) {
                target.put(entry.getKey(), entry.getValue());
            }
        }
    }

    private void publishCapabilities() {
        capabilities = buildCapabilities();
    }

    private List<Map<String, Object>> buildCapabilities() {
        List<Map<String, Object>> rows = new ArrayList<>();
        boolean ready = stage == Stage.EXTENSIONS_READY;
        String unavailableReason = stage == Stage.FAILED
                ? failure
                : "runtime is " + stage.name();
        String runtimeStatus = ready ? "AVAILABLE"
                : (stage == Stage.FAILED ? "DEGRADED" : "DEGRADED");
        rows.add(row(CapabilityIds.ENGINE_HEALTH, runtimeStatus,
                ready ? "browser process and extension system are ready"
                        : unavailableReason));
        rows.add(row(CapabilityIds.ENGINE_CAPABILITIES, runtimeStatus,
                ready ? "live capability snapshot from the native runtime"
                        : unavailableReason));
        rows.add(row(CapabilityIds.ENGINE_RUNTIME_STATE, runtimeStatus,
                ready ? "state ladder reached EXTENSIONS_READY"
                        : unavailableReason));
        String extensionStatus = ready && extensionListUsable ? "AVAILABLE"
                : (stage == Stage.FAILED ? "DEGRADED" : "UNSUPPORTED");
        String extensionDetail = ready
                ? (extensionListUsable
                        ? "real ExtensionRegistry read through JNI"
                        : "registry probe failed: " + listProbeJson)
                : unavailableReason;
        rows.add(row(CapabilityIds.ENGINE_EXTENSION_LIST, extensionStatus,
                extensionDetail));
        rows.add(row(CapabilityIds.ENGINE_EXTENSION_GET, extensionStatus,
                extensionDetail));
        // Management, storage, events and DNR are the next milestones. Until
        // they are implemented over the same registry, they must stay
        // UNSUPPORTED: a client that asks for them gets NOT_AVAILABLE.
        String[] notYet = {
                CapabilityIds.ENGINE_EXTENSION_INSTALL,
                CapabilityIds.ENGINE_EXTENSION_UNINSTALL,
                CapabilityIds.ENGINE_EXTENSION_ENABLE,
                CapabilityIds.ENGINE_EXTENSION_DISABLE,
                CapabilityIds.ENGINE_EXTENSION_RELOAD,
                CapabilityIds.ENGINE_EXTENSION_STORAGE,
                CapabilityIds.ENGINE_EXTENSION_ACTION,
                CapabilityIds.ENGINE_EVENT_DISPATCH,
                CapabilityIds.ENGINE_DNR_EVALUATE,
        };
        for (String id : notYet) {
            rows.add(row(id, "UNSUPPORTED",
                    "not implemented by this engine runtime build"));
        }
        return rows;
    }

    private static List<Map<String, Object>> initialCapabilities() {
        List<Map<String, Object>> rows = new ArrayList<>();
        rows.add(row(CapabilityIds.ENGINE_HEALTH, "DEGRADED",
                "runtime has not started"));
        rows.add(row(CapabilityIds.ENGINE_CAPABILITIES, "DEGRADED",
                "runtime has not started"));
        rows.add(row(CapabilityIds.ENGINE_RUNTIME_STATE, "DEGRADED",
                "runtime has not started"));
        String[] unsupported = {
                CapabilityIds.ENGINE_EXTENSION_LIST,
                CapabilityIds.ENGINE_EXTENSION_GET,
                CapabilityIds.ENGINE_EXTENSION_INSTALL,
                CapabilityIds.ENGINE_EXTENSION_UNINSTALL,
                CapabilityIds.ENGINE_EXTENSION_ENABLE,
                CapabilityIds.ENGINE_EXTENSION_DISABLE,
                CapabilityIds.ENGINE_EXTENSION_RELOAD,
                CapabilityIds.ENGINE_EXTENSION_STORAGE,
                CapabilityIds.ENGINE_EXTENSION_ACTION,
                CapabilityIds.ENGINE_EVENT_DISPATCH,
                CapabilityIds.ENGINE_DNR_EVALUATE,
        };
        for (String id : unsupported) {
            rows.add(row(id, "UNSUPPORTED", "runtime has not started"));
        }
        return rows;
    }

    private static Map<String, Object> row(String id, String status, String detail) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("status", status);
        row.put("detail", detail);
        return row;
    }
}
