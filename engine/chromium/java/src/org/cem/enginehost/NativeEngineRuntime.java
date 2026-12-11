// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.enginehost;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;

import org.cem.loader.capability.CapabilityIds;
import org.cem.loader.ipc.IpcException;
import org.cem.loader.ipc.IpcPeer;
import org.cem.loader.ipc.Json;

import org.chromium.chrome.browser.init.ChromeBrowserInitializer;
import org.chromium.chrome.browser.profiles.Profile;
import org.chromium.chrome.browser.profiles.ProfileManager;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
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
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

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
    /** How long unpacked installation may take on the native side. */
    private static final long INSTALL_TIMEOUT_MS = 20000;
    /** Poll interval while an unpacked install is running. */
    private static final long INSTALL_POLL_INTERVAL_MS = 100;

    /**
     * Upper bound for an extension archive carried in one install request.
     * The IPC frame limit is 256 KiB and base64 expands 4:3, so 64 KiB of
     * archive stays comfortably inside a single frame. Larger extensions need
     * a chunked transfer in a later milestone; refusing here is better than a
     * request that dies at the transport.
     */
    private static final int MAX_ARCHIVE_BYTES = 64 * 1024;
    /** Caps for what one archive may unpack to. */
    private static final long MAX_EXTRACTED_BYTES = 1024L * 1024L;
    private static final int MAX_ARCHIVE_ENTRIES = 128;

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
    private final Context appContext;

    private volatile Stage stage = Stage.HOST_STARTED;
    private volatile String failure = "";
    private volatile Map<String, Object> nativeStatus = Collections.emptyMap();
    private volatile List<Map<String, Object>> capabilities = initialCapabilities();
    private volatile boolean extensionListUsable;
    private volatile String listProbeJson = "";
    private long readyDeadlineUptimeMs;
    private boolean shutdownRequested;
    /** One-shot: restore IPC-installed unpacked extensions after READY. */
    private boolean restoreRequested;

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

    private NativeEngineRuntime(Context appContext) {
        this.appContext = appContext;
    }

    /**
     * Creates and starts the runtime. Returns immediately; the service's
     * session can be bound while the browser process is still starting, and
     * capability negotiation waits for the ladder to reach READY or FAILED.
     */
    public static NativeEngineRuntime create(Context context) {
        // Only the application context is retained, and only for the
        // extension staging directory. The browser process and its profile own
        // every other piece of runtime state; an Activity or Service context
        // must never be held here.
        Context appContext = context.getApplicationContext();
        final NativeEngineRuntime runtime = new NativeEngineRuntime(
                appContext != null ? appContext : context);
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
                // Chromium does not restore unpacked extensions installed
                // over IPC, so the engine reloads them from its own record
                // once the plugin system is up. Start that before declaring
                // EXTENSIONS_READY, and wait for the asynchronous reloads so
                // the first registry probe sees the restored set.
                if (!restoreRequested) {
                    restoreRequested = true;
                    Log.i(TAG, "CEM native runtime: unpacked restore: "
                            + EngineHostBridge.restoreUnpacked());
                    mainHandler.postDelayed(poller, PROFILE_POLL_INTERVAL_MS);
                    return;
                }
                Object restores = status.get("unpacked_restores_in_progress");
                if (restores instanceof Number
                        && ((Number) restores).intValue() > 0) {
                    mainHandler.postDelayed(poller, PROFILE_POLL_INTERVAL_MS);
                    return;
                }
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
        if (CapabilityIds.ENGINE_EXTENSION_INSTALL.equals(method)) {
            requireReady("engine.extension.install");
            return installExtension(params);
        }
        if (CapabilityIds.ENGINE_EXTENSION_UNINSTALL.equals(method)
                || CapabilityIds.ENGINE_EXTENSION_ENABLE.equals(method)
                || CapabilityIds.ENGINE_EXTENSION_DISABLE.equals(method)
                || CapabilityIds.ENGINE_EXTENSION_RELOAD.equals(method)) {
            requireReady(method);
            return manageExtension(method, params);
        }
        if (CapabilityIds.ENGINE_EXTENSION_STORAGE.equals(method)) {
            requireReady(method);
            return storageOperation(params);
        }
        if (CapabilityIds.ENGINE_EXTENSION_ACTION.equals(method)) {
            requireReady(method);
            return actionOperation(params);
        }
        if (CapabilityIds.ENGINE_EVENT_DISPATCH.equals(method)) {
            requireReady(method);
            return eventDispatchOperation(params);
        }
        if (CapabilityIds.ENGINE_EVENT_BROADCAST.equals(method)) {
            requireReady(method);
            return broadcastEventOperation(params);
        }
        if (CapabilityIds.ENGINE_RUNTIME_MESSAGE.equals(method)) {
            requireReady(method);
            return runtimeMessageOperation(params);
        }
        if (CapabilityIds.ENGINE_DNR_EVALUATE.equals(method)) {
            requireReady(method);
            return dnrEvaluateOperation(params);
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
    // Extension management
    // ------------------------------------------------------------------

    /**
     * Installs an unpacked extension carried either as a base64 zip ({@code
     * zip}) or as a directory path already inside this runtime's staging
     * directory ({@code path}). The archive is unpacked under {@code
     * filesDir/cem/extension-staging/} and handed to Chromium's real
     * UnpackedInstaller; the reply is only produced after the native
     * completion callback fired, so it reflects the registry rather than an
     * optimistic acceptance.
     *
     * <p>The staging directory is deliberately separate from {@code
     * filesDir/cem/extensions}: the bootstrap turns every directory there into
     * a {@code --load-extension} switch on the next start, which would load an
     * IPC-installed extension a second time from the command line. Directories
     * under the staging root are only ever loaded through the registry path
     * recorded by UnpackedInstaller, and must stay in place for that reason.
     */
    private Map<String, Object> installExtension(Map<String, Object> params)
            throws IpcException {
        final String path = prepareInstallDirectory(params);
        String acceptedJson = callOnUiThread(new Callable<String>() {
            @Override
            public String call() {
                return EngineHostBridge.installUnpacked(path);
            }
        });
        parseNativeResult(acceptedJson, "engine.extension.install");
        Log.i(TAG, "CEM extension install accepted: " + acceptedJson);
        Map<String, Object> operation = awaitLastOperation(
                "engine.extension.install");
        Log.i(TAG, "CEM extension install result: " + operation);
        if (!Boolean.TRUE.equals(operation.get("ok"))) {
            throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                    "engine.extension.install failed: " + operation.get("detail"));
        }
        Object id = operation.get("id");
        final String extensionId = id instanceof String ? (String) id : null;
        Map<String, Object> result = new LinkedHashMap<>(operation);
        result.put("state", "INSTALLED");
        result.put("path", path);
        if (extensionId != null) {
            // The completion callback already saw the registry entry; read it
            // once more through the ordinary path so the caller gets exactly
            // the row engine.extension.get would return.
            Map<String, Object> row = parseNativeResult(
                    callOnUiThread(new Callable<String>() {
                        @Override
                        public String call() {
                            return EngineHostBridge.getExtension(extensionId);
                        }
                    }), "engine.extension.get");
            result.put("extension", row.get("extension"));
        }
        return result;
    }

    /**
     * Runs one storage request through the engine's StorageFrontend.
     *
     * <p>The native call only accepts the request; the ValueStore work runs
     * on Chromium's storage sequence, so completion is observed through the
     * same status poll the install path uses.
     */
    private Map<String, Object> storageOperation(Map<String, Object> params)
            throws IpcException {
        if (params == null || !(params.get("id") instanceof String)
                || ((String) params.get("id")).isEmpty()) {
            throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                    "engine.extension.storage requires a non-empty id");
        }
        final String request = Json.write(params);
        String acceptedJson = callOnUiThread(new Callable<String>() {
            @Override
            public String call() {
                return EngineHostBridge.storage(request);
            }
        });
        parseNativeResult(acceptedJson, "engine.extension.storage");
        Map<String, Object> operation = awaitLastOperation(
                "engine.extension.storage");
        Log.i(TAG, "CEM extension storage result: " + operation);
        if (!Boolean.TRUE.equals(operation.get("ok"))) {
            throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                    "engine.extension.storage failed: "
                            + operation.get("detail"));
        }
        return operation;
    }

    /**
     * Reads the real manifest action of an extension ({@code op=get}) or
     * dispatches {@code action.onClicked} through the engine's EventRouter
     * ({@code op=click}).
     *
     * <p>Both are UI-thread operations on state Chromium owns: the action
     * object is the one the toolbar would show, and the click is delivered to
     * the extension's registered listener (starting its MV3 worker if
     * needed).
     */
    private Map<String, Object> actionOperation(Map<String, Object> params)
            throws IpcException {
        final String id = requireExtensionId("engine.extension.action", params);
        Object rawOp = params.get("op");
        final String op = rawOp instanceof String ? (String) rawOp : "get";
        if (!"get".equals(op) && !"click".equals(op)) {
            throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                    "engine.extension.action op must be get or click");
        }
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("op", op);
        request.put("id", id);
        final String json = Json.write(request);
        return parseNativeResult(
                callOnUiThread(new Callable<String>() {
                    @Override
                    public String call() {
                        return EngineHostBridge.action(json);
                    }
                }), "engine.extension.action");
    }

    /**
     * Dispatches one event through the real EventRouter.
     *
     * <p>The extension must be installed; {@code event} must be an API event
     * name and {@code args}, when present, an array. Delivery to a lazy MV3
     * worker is asynchronous, so the reply's {@code listener} flag may be
     * false while the worker is still starting.
     */
    private Map<String, Object> eventDispatchOperation(Map<String, Object> params)
            throws IpcException {
        final String id = requireExtensionId("engine.event.dispatch", params);
        Object rawEvent = params.get("event");
        if (!(rawEvent instanceof String) || ((String) rawEvent).isEmpty()) {
            throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                    "engine.event.dispatch requires a non-empty event");
        }
        final String request = Json.write(params);
        return parseNativeResult(
                callOnUiThread(new Callable<String>() {
                    @Override
                    public String call() {
                        return EngineHostBridge.dispatchEvent(request);
                    }
                }), "engine.event.dispatch");
    }

    /**
     * Evaluates a request against the extension's loaded static DNR rulesets
     * through the real {@code CompositeMatcher}.
     *
     * <p>{@code NO_RULESETS} is retryable: static rulesets load
     * asynchronously after install.
     */
    private Map<String, Object> dnrEvaluateOperation(Map<String, Object> params)
            throws IpcException {
        final String id = requireExtensionId("engine.dnr.evaluate", params);
        Object rawUrl = params.get("url");
        if (!(rawUrl instanceof String) || ((String) rawUrl).isEmpty()) {
            throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                    "engine.dnr.evaluate requires a non-empty url");
        }
        final String request = Json.write(params);
        return parseNativeResult(
                callOnUiThread(new Callable<String>() {
                    @Override
                    public String call() {
                        return EngineHostBridge.dnrEvaluate(request);
                    }
                }), "engine.dnr.evaluate");
    }

    /** Fans a host-observed event out to every enabled listener. */
    private Map<String, Object> broadcastEventOperation(Map<String, Object> params)
            throws IpcException {
        Object raw = params.get("event");
        if (!(raw instanceof String) || ((String) raw).isEmpty()) {
            throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                    "engine.event.broadcast requires a non-empty event");
        }
        final String request = Json.write(params);
        return parseNativeResult(
                callOnUiThread(new Callable<String>() {
                    @Override
                    public String call() {
                        return EngineHostBridge.broadcastEvent(request);
                    }
                }), "engine.event.broadcast");
    }

    /**
     * Opens a real MessageService channel to the extension and reads the
     * worker's response.
     *
     * <p>Android's UI message pump cannot run a nested loop
     * ({@code MessagePumpAndroid::Run} hits NOTREACHED re-entrantly), so the
     * send transaction returns {@code state=pending} plus a request id, and
     * {@code action=result} transactions poll for the recorded answer. The
     * worker's reply arrives through the real {@code MessagePort} callback;
     * neither side blocks the browser UI thread.
     */
    private Map<String, Object> runtimeMessageOperation(Map<String, Object> params)
            throws IpcException {
        final String id = requireExtensionId("engine.runtime.message", params);
        Object action = params.get("action");
        boolean poll = "result".equals(action) || "cancel".equals(action);
        Object raw = params.get("message");
        if (!poll && (!(raw instanceof String) || ((String) raw).isEmpty())) {
            throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                    "engine.runtime.message requires non-empty message JSON");
        }
        final String request = Json.write(params);
        return parseNativeResult(
                callOnUiThread(new Callable<String>() {
                    @Override
                    public String call() {
                        return EngineHostBridge.runtimeMessage(request);
                    }
                }), "engine.runtime.message");
    }

    /** Runs one registrar operation and returns its native result. */
    private Map<String, Object> manageExtension(final String method,
                                                Map<String, Object> params)
            throws IpcException {        final String id = requireExtensionId(method, params);
        final Boolean enable = CapabilityIds.ENGINE_EXTENSION_ENABLE.equals(method)
                ? Boolean.TRUE
                : (CapabilityIds.ENGINE_EXTENSION_DISABLE.equals(method)
                        ? Boolean.FALSE : null);
        String json = callOnUiThread(new Callable<String>() {
            @Override
            public String call() {
                if (CapabilityIds.ENGINE_EXTENSION_UNINSTALL.equals(method)) {
                    return EngineHostBridge.uninstall(id);
                }
                if (CapabilityIds.ENGINE_EXTENSION_RELOAD.equals(method)) {
                    return EngineHostBridge.reload(id);
                }
                return EngineHostBridge.setEnabled(id, enable.booleanValue());
            }
        });
        Map<String, Object> result = parseNativeResult(json, method);
        Log.i(TAG, "CEM extension management result: method=" + method
                + " id=" + id + " result=" + result);
        return result;
    }

    private static String requireExtensionId(String method,
                                             Map<String, Object> params)
            throws IpcException {
        Object raw = params.get("id");
        if (!(raw instanceof String) || ((String) raw).isEmpty()) {
            throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                    method + " requires a non-empty id");
        }
        return (String) raw;
    }

    /**
     * Waits for the native completion callback of {@code method}.
     *
     * <p>Runs on the IPC dispatch thread. The UI thread is only borrowed for
     * each short status read; UnpackedInstaller does its work on Chromium's
     * own task runners.
     */
    private Map<String, Object> awaitLastOperation(String method)
            throws IpcException {
        long deadline = SystemClock.uptimeMillis() + INSTALL_TIMEOUT_MS;
        Map<String, Object> last = Collections.emptyMap();
        while (SystemClock.uptimeMillis() < deadline) {
            String statusJson = callOnUiThread(new Callable<String>() {
                @Override
                public String call() {
                    return EngineHostBridge.status();
                }
            });
            Map<String, Object> status;
            try {
                status = Json.parseObject(statusJson);
            } catch (Throwable t) {
                throw new IpcException(IpcException.Code.INTERNAL,
                        "status returned unparseable native JSON", t);
            }
            Object raw = status.get("last_operation");
            if (raw instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> operation = (Map<String, Object>) raw;
                last = operation;
                if (method.equals(String.valueOf(operation.get("method")))
                        && !"pending".equals(String.valueOf(operation.get("state")))) {
                    return operation;
                }
            }
            try {
                Thread.sleep(INSTALL_POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IpcException(IpcException.Code.CANCELLED,
                        method + " interrupted", e);
            }
        }
        throw new IpcException(IpcException.Code.TIMEOUT,
                method + " did not complete within " + INSTALL_TIMEOUT_MS
                        + " ms; last operation=" + last);
    }

    private String prepareInstallDirectory(Map<String, Object> params)
            throws IpcException {
        Object zip = params.get("zip");
        if (zip instanceof String && !((String) zip).isEmpty()) {
            return extractArchive((String) zip);
        }
        Object rawPath = params.get("path");
        if (rawPath instanceof String && !((String) rawPath).isEmpty()) {
            return validateManagedDirectory((String) rawPath);
        }
        throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                "engine.extension.install requires a base64 'zip' or a 'path'"
                        + " inside the engine extension staging directory");
    }

    private File extensionRoot() throws IpcException {
        // Keep this name in sync with EXTENSION_STAGING_DIR in the patch
        // helper; the bootstrap must not scan it.
        File root = new File(appContext.getFilesDir(), "cem/extension-staging");
        if (!root.isDirectory() && !root.mkdirs()) {
            throw new IpcException(IpcException.Code.INTERNAL,
                    "cannot create the extension staging directory " + root);
        }
        return root;
    }

    /**
     * Accepts only a directory that this runtime itself manages. Paths are
     * compared canonically so a symlink or ".." cannot escape the root, and
     * the manifest must exist before the native installer is invoked.
     */
    private String validateManagedDirectory(String path) throws IpcException {
        try {
            File root = extensionRoot().getCanonicalFile();
            File candidate = new File(path).getCanonicalFile();
            if (!candidate.equals(root)
                    && !candidate.getPath().startsWith(
                            root.getPath() + File.separator)) {
                throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                        "install path is outside " + root);
            }
            if (!candidate.isDirectory()) {
                throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                        "install path is not a directory: " + candidate);
            }
            if (!new File(candidate, "manifest.json").isFile()) {
                throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                        "install path has no manifest.json: " + candidate);
            }
            return candidate.getPath();
        } catch (IOException e) {
            throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                    "cannot resolve install path " + path + ": " + e, e);
        }
    }

    /**
     * Unpacks one base64 zip into a fresh directory under the extension root.
     *
     * <p>The directory is kept after installation because Chromium's unpacked
     * installer records the path and reloads from it; it does not copy the
     * files. Every entry is bounds-checked against the target root, and the
     * total expanded size is capped.
     */
    private String extractArchive(String base64) throws IpcException {
        byte[] archive;
        try {
            archive = Base64.decode(base64, Base64.DEFAULT);
        } catch (IllegalArgumentException e) {
            throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                    "install zip is not valid base64", e);
        }
        if (archive.length == 0 || archive.length > MAX_ARCHIVE_BYTES) {
            throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                    "install zip size " + archive.length + " is outside 1.."
                            + MAX_ARCHIVE_BYTES + " bytes");
        }
        File target;
        try {
            File root = extensionRoot().getCanonicalFile();
            target = new File(root, "unpacked-" + SystemClock.uptimeMillis()
                    + "-" + Integer.toHexString(
                            (int) (Math.random() * 0x7fffffff)));
            if (!target.mkdirs()) {
                throw new IOException("cannot create " + target);
            }
        } catch (IOException e) {
            throw new IpcException(IpcException.Code.INTERNAL,
                    "cannot prepare an unpack directory: " + e, e);
        }
        long total = 0;
        int entries = 0;
        try (ZipInputStream zip = new ZipInputStream(
                new ByteArrayInputStream(archive))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (++entries > MAX_ARCHIVE_ENTRIES) {
                    throw new IOException("archive has more than "
                            + MAX_ARCHIVE_ENTRIES + " entries");
                }
                File out = new File(target, entry.getName());
                if (!out.getCanonicalPath().startsWith(
                        target.getCanonicalPath() + File.separator)) {
                    throw new IOException("archive entry escapes the target: "
                            + entry.getName());
                }
                if (entry.isDirectory()) {
                    if (!out.isDirectory() && !out.mkdirs()) {
                        throw new IOException("cannot create " + out);
                    }
                    continue;
                }
                File parent = out.getParentFile();
                if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                    throw new IOException("cannot create " + parent);
                }
                try (OutputStream sink = new FileOutputStream(out)) {
                    byte[] buffer = new byte[8192];
                    int read;
                    while ((read = zip.read(buffer)) != -1) {
                        total += read;
                        if (total > MAX_EXTRACTED_BYTES) {
                            throw new IOException("archive expands beyond "
                                    + MAX_EXTRACTED_BYTES + " bytes");
                        }
                        sink.write(buffer, 0, read);
                    }
                }
            }
        } catch (IOException e) {
            deleteRecursively(target);
            throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                    "cannot unpack the install archive: " + e.getMessage(), e);
        }
        if (!new File(target, "manifest.json").isFile()) {
            deleteRecursively(target);
            throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                    "install archive has no manifest.json at its root");
        }
        return target.getPath();
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) {
            return;
        }
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        // Best effort: a failed cleanup must not mask the original error.
        file.delete();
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
            // Keep the native error code in the message: callers distinguish
            // NOT_FOUND (an expected post-uninstall state) from real failures
            // without inventing a second error channel.
            Object code = result.get("code");
            String label = code == null ? "failed" : "failed [" + code + "]";
            throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                    what + " " + label + ": "
                            + (detail == null ? result : detail));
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
        // Management is real Chromium state too: install goes through
        // UnpackedInstaller, enable/disable/uninstall/reload through
        // ExtensionRegistrar, both on the engine's own profile. It is only
        // AVAILABLE once the runtime ladder reached EXTENSIONS_READY.
        String managementStatus = ready ? "AVAILABLE"
                : (stage == Stage.FAILED ? "DEGRADED" : "UNSUPPORTED");
        String managementDetail = ready
                ? "real UnpackedInstaller/ExtensionRegistrar on the engine profile"
                : unavailableReason;
        String[] management = {
                CapabilityIds.ENGINE_EXTENSION_INSTALL,
                CapabilityIds.ENGINE_EXTENSION_UNINSTALL,
                CapabilityIds.ENGINE_EXTENSION_ENABLE,
                CapabilityIds.ENGINE_EXTENSION_DISABLE,
                CapabilityIds.ENGINE_EXTENSION_RELOAD,
        };
        for (String id : management) {
            rows.add(row(id, managementStatus, managementDetail));
        }
        // Storage is the real StorageFrontend over the profile's local
        // ValueStore; it shares the EXTENSIONS_READY gate with management.
        String storageStatus = ready ? "AVAILABLE"
                : (stage == Stage.FAILED ? "DEGRADED" : "UNSUPPORTED");
        rows.add(row(CapabilityIds.ENGINE_EXTENSION_STORAGE, storageStatus,
                ready ? "real StorageFrontend on the engine profile"
                        : unavailableReason));
        // Action, event and DNR evaluation all run on the same native
        // runtime: the action object and event router are extensions-layer
        // UI-thread state, the DNR matcher is the real CompositeMatcher over
        // the loaded static rulesets.
        String liveStatus = ready ? "AVAILABLE"
                : (stage == Stage.FAILED ? "DEGRADED" : "UNSUPPORTED");
        rows.add(row(CapabilityIds.ENGINE_EXTENSION_ACTION, liveStatus,
                ready ? "real ExtensionAction state and EventRouter click dispatch"
                        : unavailableReason));
        rows.add(row(CapabilityIds.ENGINE_EVENT_DISPATCH, liveStatus,
                ready ? "real EventRouter dispatch to the extension's listeners"
                        : unavailableReason));
        rows.add(row(CapabilityIds.ENGINE_EVENT_BROADCAST, liveStatus,
                ready ? "fan-out of host-observed chrome.* events to real listeners"
                        : unavailableReason));
        rows.add(row(CapabilityIds.ENGINE_RUNTIME_MESSAGE, liveStatus,
                ready ? "real MessageService channel to the worker (onMessageExternal)"
                        : unavailableReason));
        rows.add(row(CapabilityIds.ENGINE_DNR_EVALUATE, liveStatus,
                ready ? "real CompositeMatcher evaluation of static rulesets"
                        : unavailableReason));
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
                CapabilityIds.ENGINE_EVENT_BROADCAST,
                CapabilityIds.ENGINE_RUNTIME_MESSAGE,
                CapabilityIds.ENGINE_DNR_EVALUATE,
        };
        // Pre-startup placeholder only: these rows say UNSUPPORTED until the
        // runtime ladder reaches EXTENSIONS_READY, at which point
        // capabilities() replaces them with the validated status.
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
