// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.chromorph.extension_runtime;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcelable;
import android.os.SystemClock;
import android.util.Base64;
import android.view.Surface;
import android.util.Log;

import org.cem.enginehost.EngineRuntime;
import org.cem.loader.capability.CapabilityIds;
import org.cem.loader.ipc.IpcException;
import org.cem.loader.ipc.IpcPeer;
import org.cem.loader.ipc.Json;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * EngineRuntime adapter over the Chromorph extension APK's existing native
 * runtime.
 *
 * <p>It is a seam, not a second implementation: the browser process,
 * BrowserContext, ExtensionSystem, ExtensionRegistry and service workers are
 * the ones started by {@link ExtensionRuntimeService}. This class only maps
 * the Phase 7 IPC contract onto that state through the same JNI entry points
 * the G3/G4 smoke path already exercises.
 *
 * <p>Every advertised capability is backed by the native runtime's real
 * upstream object: UnpackedInstaller and ExtensionRegistrar for management,
 * StorageFrontend for storage, ExtensionActionManager for the action,
 * EventRouter for events, MessageService for external messages and
 * CompositeMatcher for DNR. A method that is not wired here stays
 * UNSUPPORTED; the HELLO_ACK capability table never claims an intention.
 */
public final class NativeExtensionEngineRuntime implements EngineRuntime {

    private static final String TAG = "CEMEngine";
    /** Longest HELLO_ACK waits for the native ladder; handshake is 10s. */
    private static final long CAPABILITY_WAIT_MS = 8000;
    /** Longest one JNI registry read may take. */
    private static final long UI_CALL_TIMEOUT_MS = 8000;
    private static final long POLL_INTERVAL_MS = 100;
    /** How long one asynchronous native operation may take. */
    private static final long OPERATION_TIMEOUT_MS = 30000;
    /** Largest extension archive carried in one install request. */
    private static final int MAX_ARCHIVE_BYTES = 256 * 1024;
    /** Largest signed CRX3 carried in one install request. */
    // The CRX travels base64-encoded inside one IPC frame. Wire.MAX_PAYLOAD
    // is 256 KiB, so 160 KiB of raw bytes leaves room for base64 expansion
    // (4/3) and the request envelope; a larger cap would only fail later,
    // inside the transport, with a less specific error.
    private static final int MAX_CRX_BYTES = 160 * 1024;
    private static final int MAX_ARCHIVE_ENTRIES = 128;
    private static final long MAX_EXTRACTED_BYTES = 1024 * 1024;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Context mContext;
    private final ExtensionPopupController mPopupController;
    private final Set<String> mLoggedRestores = new HashSet<>();
    private final Set<String> mLoggedCrxRestores = new HashSet<>();
    private volatile boolean mReadyLogged;
    private volatile boolean mRestoreSummaryLogged;
    private volatile boolean mCrxRestoreSummaryLogged;

    private NativeExtensionEngineRuntime(Context context) {
        mContext = context.getApplicationContext();
        mPopupController = new ExtensionPopupController(mContext);
    }

    public static NativeExtensionEngineRuntime create(Context context) {
        return new NativeExtensionEngineRuntime(context);
    }

    // ------------------------------------------------------------------
    // EngineRuntime
    // ------------------------------------------------------------------

    @Override
    public Map<String, Object> health() {
        Map<String, Object> status = readStatus();
        String state = runtimeStateName(status);
        logReady(state);
        boolean ready = "READY".equals(state);
        Map<String, Object> health = new LinkedHashMap<>();
        health.put("ok", Boolean.valueOf(ready));
        health.put("service", "reachable");
        health.put("protocol", Long.valueOf(ExtensionRuntimeInfo.PROTOCOL_VERSION));
        health.put("host_build_id", ExtensionRuntimeInfo.ENGINE_BUILD_ID);
        health.put("runtime_state", state);
        health.put("stage", stageName(status, state));
        health.put("ladder", ladder());
        if (!ready) {
            Object error = status.get("error");
            health.put("reason", error instanceof String && !((String) error).isEmpty()
                    ? (String) error : "runtime is " + state);
        }
        copyStatusFields(status, health);
        return health;
    }

    @Override
    public Map<String, Object> state() {
        Map<String, Object> status = readStatus();
        String state = runtimeStateName(status);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("state", state);
        result.put("stage", stageName(status, state));
        result.put("ladder", ladder());
        result.put("host_build_id", ExtensionRuntimeInfo.ENGINE_BUILD_ID);
        result.put("protocol", Long.valueOf(ExtensionRuntimeInfo.PROTOCOL_VERSION));
        Object error = status.get("error");
        result.put("reason", error == null ? "" : error);
        copyStatusFields(status, result);
        return result;
    }

    @Override
    public List<Map<String, Object>> capabilities() {
        String state = awaitTerminalState();
        Log.i(TAG, "capabilities: native state=" + state);
        boolean ready = "READY".equals(state);
        boolean failed = "FAILED".equals(state);
        String metaStatus = ready ? "AVAILABLE" : "DEGRADED";
        String unavailableReason = ready ? "runtime is READY"
                : (failed ? "runtime failed" : "runtime is " + state);
        List<Map<String, Object>> rows = new ArrayList<>();
        rows.add(row(CapabilityIds.ENGINE_HEALTH, metaStatus,
                ready ? "extension runtime and registry are ready" : unavailableReason));
        rows.add(row(CapabilityIds.ENGINE_CAPABILITIES, metaStatus,
                ready ? "live capability snapshot from the extension runtime"
                        : unavailableReason));
        rows.add(row(CapabilityIds.ENGINE_RUNTIME_STATE, metaStatus,
                ready ? "state ladder reached READY" : unavailableReason));

        // The registry read is what makes list/get truthful. A ready runtime
        // with a failing registry probe must not advertise them.
        String extensionStatus = "UNSUPPORTED";
        String extensionDetail = unavailableReason;
        if (ready) {
            try {
                Map<String, Object> probe = readNativeMap(
                        new Callable<String>() {
                            @Override
                            public String call() {
                                return ExtensionRuntimeServiceJni.get()
                                        .nativeListExtensions();
                            }
                        }, "engine.extension.list probe");
                if (Boolean.TRUE.equals(probe.get("ok"))) {
                    extensionStatus = "AVAILABLE";
                    extensionDetail = "real ExtensionRegistry read through JNI";
                } else {
                    extensionDetail = "registry probe failed: " + probe;
                }
            } catch (IpcException e) {
                extensionDetail = "registry probe failed: " + e.getMessage();
            }
        }
        rows.add(row(CapabilityIds.ENGINE_EXTENSION_LIST, extensionStatus,
                extensionDetail));
        rows.add(row(CapabilityIds.ENGINE_EXTENSION_GET, extensionStatus,
                extensionDetail));

        // Management/storage/action/events/messaging/DNR are wired through
        // the corresponding upstream objects. They are advertised only when
        // the extension system (and therefore the registrar and keyed
        // services those methods use) is ready.
        String wiredStatus = ready ? "AVAILABLE" : "DEGRADED";
        String wiredDetail = ready
                ? "real ExtensionRegistrar/UnpackedInstaller on the runtime profile"
                : unavailableReason;
        rows.add(row(CapabilityIds.ENGINE_EXTENSION_INSTALL, wiredStatus, wiredDetail));
        rows.add(row(CapabilityIds.ENGINE_EXTENSION_UNINSTALL, wiredStatus, wiredDetail));
        rows.add(row(CapabilityIds.ENGINE_EXTENSION_ENABLE, wiredStatus, wiredDetail));
        rows.add(row(CapabilityIds.ENGINE_EXTENSION_DISABLE, wiredStatus, wiredDetail));
        rows.add(row(CapabilityIds.ENGINE_EXTENSION_RELOAD, wiredStatus, wiredDetail));
        rows.add(row(CapabilityIds.ENGINE_EXTENSION_STORAGE, wiredStatus,
                ready ? "real StorageFrontend over the runtime profile"
                        : unavailableReason));
        rows.add(row(CapabilityIds.ENGINE_EXTENSION_ACTION, wiredStatus,
                ready ? "real ExtensionActionManager from the installed manifest"
                        : unavailableReason));
        rows.add(row(CapabilityIds.ENGINE_EXTENSIONS_MENU, wiredStatus,
                ready ? "upstream ExtensionsMenuViewModel state computed from the"
                        + " runtime's ExtensionRegistry, PermissionsManager and"
                        + " ExtensionActionManager"
                        : unavailableReason));
        rows.add(row(CapabilityIds.ENGINE_EXTENSION_POPUP, wiredStatus,
                ready ? "real popup WebContents rendered by the runtime's"
                        + " extension renderer over a host Surface"
                        : unavailableReason));
        rows.add(row(CapabilityIds.ENGINE_EXTENSIONS_PAGE, wiredStatus,
                ready ? "upstream chrome://extensions WebUI served by the"
                        + " runtime and rendered over the popup host"
                        : unavailableReason));
        rows.add(row(CapabilityIds.ENGINE_EVENT_DISPATCH, wiredStatus,
                ready ? "real EventRouter dispatch to extension listeners"
                        : unavailableReason));
        rows.add(row(CapabilityIds.ENGINE_EVENT_BROADCAST, wiredStatus,
                ready ? "real EventRouter fan-out to enabled listeners"
                        : unavailableReason));
        rows.add(row(CapabilityIds.ENGINE_RUNTIME_MESSAGE, wiredStatus,
                ready ? "real MessageService external channel to the extension"
                        : unavailableReason));
        rows.add(row(CapabilityIds.ENGINE_DNR_EVALUATE, wiredStatus,
                ready ? "real CompositeMatcher decision for the extension"
                        : unavailableReason));
        return rows;
    }

    @Override
    public Map<String, Object> invoke(String method, Map<String, Object> params,
                                      IpcPeer.CancelToken token) throws IpcException {
        if (CapabilityIds.ENGINE_EXTENSION_LIST.equals(method)) {
            requireReady(method);
            checkCancelled(method, token);
            return readNativeMap(new Callable<String>() {
                @Override
                public String call() {
                    return ExtensionRuntimeServiceJni.get().nativeListExtensions();
                }
            }, method);
        }
        if (CapabilityIds.ENGINE_EXTENSION_GET.equals(method)) {
            requireReady(method);
            final String id = requireId(method, params);
            checkCancelled(method, token);
            return readNativeMap(new Callable<String>() {
                @Override
                public String call() {
                    return ExtensionRuntimeServiceJni.get().nativeGetExtension(id);
                }
            }, method);
        }
        if (CapabilityIds.ENGINE_EXTENSION_INSTALL.equals(method)) {
            requireReady(method);
            checkCancelled(method, token);
            return installExtension(params);
        }
        if (CapabilityIds.ENGINE_EXTENSION_UNINSTALL.equals(method)) {
            requireReady(method);
            final String id = requireId(method, params);
            checkCancelled(method, token);
            return readNativeMap(new Callable<String>() {
                @Override
                public String call() {
                    return ExtensionRuntimeServiceJni.get().nativeUninstall(id);
                }
            }, method);
        }
        if (CapabilityIds.ENGINE_EXTENSION_ENABLE.equals(method)
                || CapabilityIds.ENGINE_EXTENSION_DISABLE.equals(method)) {
            requireReady(method);
            final String id = requireId(method, params);
            final boolean enabled = CapabilityIds.ENGINE_EXTENSION_ENABLE.equals(method);
            checkCancelled(method, token);
            return readNativeMap(new Callable<String>() {
                @Override
                public String call() {
                    return ExtensionRuntimeServiceJni.get().nativeSetEnabled(id, enabled);
                }
            }, method);
        }
        if (CapabilityIds.ENGINE_EXTENSION_RELOAD.equals(method)) {
            requireReady(method);
            final String id = requireId(method, params);
            checkCancelled(method, token);
            return readNativeMap(new Callable<String>() {
                @Override
                public String call() {
                    return ExtensionRuntimeServiceJni.get().nativeReload(id);
                }
            }, method);
        }
        if (CapabilityIds.ENGINE_EXTENSION_STORAGE.equals(method)) {
            requireReady(method);
            requireId(method, params);
            checkCancelled(method, token);
            final String request = Json.write(params);
            Map<String, Object> accepted = readNativeMap(new Callable<String>() {
                @Override
                public String call() {
                    return ExtensionRuntimeServiceJni.get().nativeStorage(request);
                }
            }, method);
            return awaitOperation(method, operationId(accepted, method));
        }
        if (CapabilityIds.ENGINE_EXTENSION_ACTION.equals(method)) {
            requireReady(method);
            requireId(method, params);
            checkCancelled(method, token);
            final String request = Json.write(params);
            return readNativeMap(new Callable<String>() {
                @Override
                public String call() {
                    return ExtensionRuntimeServiceJni.get().nativeAction(request);
                }
            }, method);
        }
        if (CapabilityIds.ENGINE_EXTENSIONS_MENU.equals(method)) {
            requireReady(method);
            // state names no extension; the mutation ops validate their own
            // id/origin fields in native code. A generic id check here would
            // reject every menu snapshot before it reached the view model.
            checkCancelled(method, token);
            final String request = Json.write(params);
            return readNativeMap(new Callable<String>() {
                @Override
                public String call() {
                    return ExtensionRuntimeServiceJni.get().nativeExtensionMenu(request);
                }
            }, method);
        }
        if (CapabilityIds.ENGINE_EXTENSION_POPUP.equals(method)) {
            requireReady(method);
            // Unlike the management methods, this request is a small state
            // machine: open names an extension in "id", while state/close
            // name a live popup in "popup_id". The controller validates the
            // field each op requires; a generic id check would reject every
            // state poll before it reached the popup.
            checkCancelled(method, token);
            final String request = Json.write(params);
            // handle() opens/reads/closes a real popup WebContents and must
            // run on the process UI thread; readNativeMap marshals there.
            return readNativeMap(new Callable<String>() {
                @Override
                public String call() {
                    return mPopupController.handle(request);
                }
            }, method);
        }
        if (CapabilityIds.ENGINE_EXTENSIONS_PAGE.equals(method)) {
            requireReady(method);
            // open has no id (the page is not an extension); state/close name
            // the live page by popup_id, which the controller validates per
            // op just like the popup request.
            checkCancelled(method, token);
            final String request = Json.write(params);
            return readNativeMap(new Callable<String>() {
                @Override
                public String call() {
                    return mPopupController.handlePage(request);
                }
            }, method);
        }
        if (CapabilityIds.ENGINE_EVENT_DISPATCH.equals(method)) {
            requireReady(method);
            requireId(method, params);
            checkCancelled(method, token);
            final String request = Json.write(params);
            return readNativeMap(new Callable<String>() {
                @Override
                public String call() {
                    return ExtensionRuntimeServiceJni.get().nativeDispatchEvent(request);
                }
            }, method);
        }
        if (CapabilityIds.ENGINE_EVENT_BROADCAST.equals(method)) {
            requireReady(method);
            checkCancelled(method, token);
            final String request = Json.write(params);
            return readNativeMap(new Callable<String>() {
                @Override
                public String call() {
                    return ExtensionRuntimeServiceJni.get().nativeBroadcastEvent(request);
                }
            }, method);
        }
        if (CapabilityIds.ENGINE_RUNTIME_MESSAGE.equals(method)) {
            requireReady(method);
            requireId(method, params);
            checkCancelled(method, token);
            final String request = Json.write(params);
            return readNativeMap(new Callable<String>() {
                @Override
                public String call() {
                    return ExtensionRuntimeServiceJni.get().nativeRuntimeMessage(request);
                }
            }, method);
        }
        if (CapabilityIds.ENGINE_DNR_EVALUATE.equals(method)) {
            requireReady(method);
            requireId(method, params);
            checkCancelled(method, token);
            final String request = Json.write(params);
            return readNativeMap(new Callable<String>() {
                @Override
                public String call() {
                    return ExtensionRuntimeServiceJni.get().nativeDnrEvaluate(request);
                }
            }, method);
        }
        throw new IpcException(IpcException.Code.NOT_AVAILABLE,
                method + " is not implemented by this extension runtime build;"
                        + " the capability must stay UNSUPPORTED until it is");
    }

    private static String requireId(String method, Map<String, Object> params)
            throws IpcException {
        Object raw = params.get("id");
        if (!(raw instanceof String) || ((String) raw).isEmpty()) {
            throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                    method + " requires a non-empty id");
        }
        return (String) raw;
    }

    // ------------------------------------------------------------------
    // Management / asynchronous operations
    // ------------------------------------------------------------------

    /**
     * Installs an unpacked extension carried either as a base64 zip
     * ({@code zip}) or as a directory path already inside this runtime's
     * staging root ({@code path}).
     *
     * <p>The staging directory is deliberately separate from the smoke
     * extensions the service writes for its own device tests: an IPC install
     * is only ever loaded through the registry path, never by a bootstrap
     * load. Every directory under the staging root is created here; a caller
     * cannot make the native side load an arbitrary directory.
     */
    private Map<String, Object> installExtension(Map<String, Object> params)
            throws IpcException {
        Object crx = params.get("crx");
        if (crx instanceof String && !((String) crx).isEmpty()) {
            return installCrxFile(writeCrxFile((String) crx), "");
        }
        final String path;
        Object zip = params.get("zip");
        if (zip instanceof String && !((String) zip).isEmpty()) {
            path = extractArchive((String) zip);
        } else if (params.get("path") instanceof String) {
            path = resolveStagingPath((String) params.get("path"));
        } else {
            throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                    "engine.extension.install requires a base64 'zip' or a"
                            + " 'path' inside the extension staging directory");
        }
        Map<String, Object> accepted = readNativeMap(new Callable<String>() {
            @Override
            public String call() {
                return ExtensionRuntimeServiceJni.get().nativeInstallUnpacked(path);
            }
        }, "engine.extension.install");
        Log.i(TAG, "extension install accepted: " + accepted);
        Map<String, Object> operation = awaitOperation(
                "engine.extension.install",
                operationId(accepted, "engine.extension.install"));
        Log.i(TAG, "extension install result: " + operation);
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
            Map<String, Object> row = readNativeMap(new Callable<String>() {
                @Override
                public String call() {
                    return ExtensionRuntimeServiceJni.get().nativeGetExtension(extensionId);
                }
            }, "engine.extension.get");
            result.put("extension", row.get("extension"));
        }
        return result;
    }

    /**
     * Installs one signed CRX3 archive through Chromium's real CrxInstaller.
     *
     * <p>The archive arrives base64-encoded, is written into the runtime's
     * private staging directory, and is then handed to the native installer.
     * The runtime never parses or re-signs the file: the upstream verifier
     * checks the RSA proof over the signed header and archive and derives the
     * extension id from the embedded public key. A tampered archive fails here
     * exactly as it would in Chrome.
     */
    private Map<String, Object> installCrxFile(final String path, final String session)
            throws IpcException {
        final Map<String, Object> accepted;
        try {
            accepted = readNativeMap(new Callable<String>() {
                @Override
                public String call() {
                    return ExtensionRuntimeServiceJni.get().nativeInstallCrx(path, session);
                }
            }, "engine.extension.install");
        } catch (IpcException e) {
            // The native installer rejected the file synchronously, so nothing
            // else can be reading it. Delete it here instead of leaking one
            // staging file per malformed CRX.
            deleteStagedCrx(path);
            throw e;
        }
        Log.i(TAG, "CRX3 install accepted: " + accepted);
        Map<String, Object> operation;
        try {
            operation = awaitOperation(
                    "engine.extension.install",
                    operationId(accepted, "engine.extension.install"));
        } catch (IpcException e) {
            // The operation is still outstanding; the unpacker may still be
            // reading the source. Keep it and let writeCrxFile() remove stale
            // staging archives on a later call.
            throw e;
        }
        Log.i(TAG, "CRX3 install result: " + operation);
        // The installed extension lives in the runtime profile; the staging
        // copy is only the installer's source.
        deleteStagedCrx(path);
        if (!Boolean.TRUE.equals(operation.get("ok"))) {
            // The typed verifier reason stays in the message: the wire error
            // has no structured fields, and callers (the G8 acceptance) must
            // be able to distinguish a signature rejection from a generic
            // unpack failure instead of matching human-readable text alone.
            String failure = "engine.extension.install CRX3 failed: "
                    + operation.get("detail")
                    + " error_type=" + operation.get("error_type");
            if (operation.get("sandbox_failure_detail") != null) {
                failure += " sandbox_failure_detail="
                        + operation.get("sandbox_failure_detail");
            }
            throw new IpcException(IpcException.Code.INVALID_ARGUMENT, failure);
        }
        Object id = operation.get("id");
        final String extensionId = id instanceof String ? (String) id : null;
        Map<String, Object> result = new LinkedHashMap<>(operation);
        result.put("state", "INSTALLED");
        if (extensionId != null) {
            Map<String, Object> row = readNativeMap(new Callable<String>() {
                @Override
                public String call() {
                    return ExtensionRuntimeServiceJni.get()
                            .nativeGetExtension(extensionId);
                }
            }, "engine.extension.get");
            result.put("extension", row.get("extension"));
        }
        return result;
    }

    /** A transfer cannot outlive its authenticated peer, even across resume. */
    IpcPeer.Handler withCrxUpload(IpcPeer peer, IpcPeer.Handler next) {
        CrxUpload upload = new CrxUpload();
        peer.setClosedListener(reason -> upload.close());
        return (method, params, token) -> {
            if (!CapabilityIds.ENGINE_EXTENSION_INSTALL.equals(method)
                    || params == null || !params.containsKey("crx_upload")) {
                return next.handle(method, params, token);
            }
            requireReady(method);
            checkCancelled(method, token);
            File root = stagingRoot();
            if ("begin".equals(params.get("crx_upload"))) deleteStaleStagedCrx(root);
            String session = ExtensionRuntimeService.installSession(peer);
            return upload.handle(root, params, token, !session.isEmpty(),
                    path -> installCrxFile(path, session));
        };
    }

    /** Writes one base64 CRX3 into a fresh file under the staging root. */
    private String writeCrxFile(String encoded) throws IpcException {
        byte[] data;
        try {
            data = Base64.decode(encoded, Base64.DEFAULT);
        } catch (IllegalArgumentException e) {
            throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                    "install crx is not valid base64", e);
        }
        if (data.length > MAX_CRX_BYTES) {
            throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                    "install crx exceeds " + MAX_CRX_BYTES + " bytes");
        }
        File root = stagingRoot();
        deleteStaleStagedCrx(root);
        File target = new File(root, UUID.randomUUID().toString() + ".crx");
        try (FileOutputStream out = new FileOutputStream(target)) {
            out.write(data);
            out.getFD().sync();
        } catch (IOException e) {
            deleteStagedCrx(target.getAbsolutePath());
            throw new IpcException(IpcException.Code.INTERNAL,
                    "cannot write the install CRX to " + target + ": " + e, e);
        }
        return target.getAbsolutePath();
    }

    /** Removes one staged CRX; failure is logged, never fatal. */
    private void deleteStagedCrx(String path) {
        File staged = new File(path);
        if (staged.exists() && !staged.delete()) {
            Log.w(TAG, "cannot remove the staged CRX " + path);
        }
    }

    /**
     * Deletes CRX staging files older than one hour. A file this old cannot
     * belong to a live install: awaitOperation gives up after 30 seconds, so
     * only the timeout path can leave one behind.
     */
    private void deleteStaleStagedCrx(File root) {
        final long cutoff = System.currentTimeMillis() - 60L * 60L * 1000L;
        File[] entries = root.listFiles();
        if (entries == null) {
            return;
        }
        for (File entry : entries) {
            if (entry.isFile() && entry.getName().endsWith(".crx")
                    && entry.lastModified() < cutoff && entry.delete()) {
                Log.i(TAG, "removed stale staged CRX " + entry);
            }
        }
    }

    /** Reads the native operation id that an accepted response carries. */
    private static long operationId(Map<String, Object> accepted, String method)
            throws IpcException {
        Object raw = accepted.get("operation_id");
        if (raw instanceof Number) {
            return ((Number) raw).longValue();
        }
        throw new IpcException(IpcException.Code.INTERNAL,
                method + " was accepted without an operation id: " + accepted);
    }

    /**
     * Polls the native management state until the completed-result table holds
     * the entry for this exact operation id.
     *
     * <p>Install and storage run on separate IPC dispatcher threads. Each
     * completion is stored under its monotonic operation id until the waiter
     * reads it, so one completion cannot answer the other's waiter, a later
     * request cannot overwrite an unread result, and a stale result from an
     * earlier request with the same method name is never returned.
     *
     * <p>UnpackedInstaller and StorageFrontend complete on the UI thread,
     * while this method runs on the IPC dispatcher. It never blocks the UI
     * thread and never runs a nested message loop.
     */
    private Map<String, Object> awaitOperation(String method,
                                               long expectedOperationId)
            throws IpcException {
        long deadline = SystemClock.uptimeMillis() + OPERATION_TIMEOUT_MS;
        Map<String, Object> last = null;
        while (SystemClock.uptimeMillis() < deadline) {
            Map<String, Object> state = readNativeJson(new Callable<String>() {
                @Override
                public String call() {
                    return ExtensionRuntimeServiceJni.get().nativeManagementState();
                }
            }, "management state");
            if (!Boolean.TRUE.equals(state.get("started"))) {
                throw new IpcException(IpcException.Code.NOT_AVAILABLE,
                        method + " lost its native runtime before completing");
            }
            Object raw = state.get("operation_results");
            if (raw instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> operations = (Map<String, Object>) raw;
                Object completed = operations.get(Long.toString(expectedOperationId));
                if (completed instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> operation = (Map<String, Object>) completed;
                    last = operation;
                    if (!"pending".equals(String.valueOf(operation.get("state")))) {
                        return operation;
                    }
                }
            }
            try {
                Thread.sleep(POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IpcException(IpcException.Code.CANCELLED,
                        method + " interrupted while waiting for the native result", e);
            }
        }
        throw new IpcException(IpcException.Code.TIMEOUT,
                method + " did not finish within " + OPERATION_TIMEOUT_MS
                        + " ms; last operation=" + last);
    }

    private File stagingRoot() throws IpcException {
        File root = new File(mContext.getFilesDir(), "cem/extension-staging");
        if (!root.isDirectory() && !root.mkdirs()) {
            throw new IpcException(IpcException.Code.INTERNAL,
                    "cannot create the extension staging directory " + root);
        }
        return root;
    }

    /** Resolves a caller path only when it is already under the staging root. */
    private String resolveStagingPath(String path) throws IpcException {
        File root = stagingRoot();
        File candidate = new File(path);
        try {
            String rootPrefix = root.getCanonicalPath() + File.separator;
            String resolved = candidate.getCanonicalPath();
            if (!resolved.startsWith(rootPrefix)) {
                throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                        "install path is outside " + root);
            }
            if (!candidate.isDirectory()) {
                throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                        "install path is not a directory: " + path);
            }
            if (!new File(candidate, "manifest.json").isFile()) {
                throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                        "install path has no manifest.json: " + path);
            }
            return resolved;
        } catch (IOException e) {
            throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                    "cannot resolve install path " + path + ": " + e, e);
        }
    }

    /**
     * Unpacks one base64 zip into a fresh directory under the staging root.
     * Bounded in entry count and total size; path escapes are rejected.
     */
    private String extractArchive(String encoded) throws IpcException {
        byte[] data;
        try {
            data = Base64.decode(encoded, Base64.DEFAULT);
        } catch (IllegalArgumentException e) {
            throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                    "install zip is not valid base64", e);
        }
        if (data.length > MAX_ARCHIVE_BYTES) {
            throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                    "install zip exceeds " + MAX_ARCHIVE_BYTES + " bytes");
        }
        File root = stagingRoot();
        File target = new File(root, UUID.randomUUID().toString());
        if (!target.mkdirs()) {
            throw new IpcException(IpcException.Code.INTERNAL,
                    "cannot create " + target);
        }
        int entries = 0;
        long extracted = 0;
        try (ZipInputStream stream = new ZipInputStream(new ByteArrayInputStream(data))) {
            ZipEntry entry;
            while ((entry = stream.getNextEntry()) != null) {
                if (++entries > MAX_ARCHIVE_ENTRIES) {
                    throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                            "install zip has more than " + MAX_ARCHIVE_ENTRIES
                                    + " entries");
                }
                File destination = new File(target, entry.getName());
                String prefix = target.getCanonicalPath() + File.separator;
                if (!destination.getCanonicalPath().startsWith(prefix)) {
                    throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                            "install zip escapes its target directory: "
                                    + entry.getName());
                }
                if (entry.isDirectory()) {
                    if (!destination.isDirectory() && !destination.mkdirs()) {
                        throw new IpcException(IpcException.Code.INTERNAL,
                                "cannot create " + destination);
                    }
                    continue;
                }
                File parent = destination.getParentFile();
                if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                    throw new IpcException(IpcException.Code.INTERNAL,
                            "cannot create " + parent);
                }
                extracted += copyEntry(stream, destination,
                        MAX_EXTRACTED_BYTES - extracted);
            }
        } catch (IOException e) {
            throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                    "cannot unpack the install zip: " + e, e);
        }
        if (!new File(target, "manifest.json").isFile()) {
            throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                    "install zip has no manifest.json at its root");
        }
        return target.getAbsolutePath();
    }

    private static long copyEntry(InputStream in, File destination, long remaining)
            throws IOException, IpcException {
        if (remaining <= 0) {
            throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                    "install zip extracts to more than " + MAX_EXTRACTED_BYTES
                            + " bytes");
        }
        long total = 0;
        byte[] buffer = new byte[8192];
        try (OutputStream out = new FileOutputStream(destination)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > remaining) {
                    throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                            "install zip extracts to more than "
                                    + MAX_EXTRACTED_BYTES + " bytes");
                }
                out.write(buffer, 0, read);
            }
        }
        return total;
    }

    @Override
    public boolean attachPopupSurface(String popupId, Surface surface,
                                      int width, int height) {
        if (popupId == null || popupId.isEmpty()) {
            return false;
        }
        // The surface arrives from official Chrome on a Binder thread; the
        // controller posts the compositor call to the UI thread.
        mPopupController.attachSurface(popupId, surface, width, height);
        return true;
    }

    @Override
    public boolean popupInput(String popupId, int kind, Parcelable event) {
        if (popupId == null || popupId.isEmpty() || event == null) {
            return false;
        }
        mPopupController.input(popupId, kind, event);
        return true;
    }

    /**
     * Committed main-frame navigation of a page, from the native host.
     * Returns the page's new document generation, or -1 when it could not be
     * read synchronously (the event then carries no generation and the host
     * falls back to its own commit counting).
     */
    long onPageDocumentCommitted(final String popupId, final boolean sameDocument) {
        if (popupId == null || popupId.isEmpty() || sameDocument) {
            return -1;
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            // Native reports on the UI thread; bumping here keeps the order
            // with the page's queued requests.
            return mPopupController.onDocumentCommitted(popupId, false);
        }
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                mPopupController.onDocumentCommitted(popupId, false);
            }
        });
        return -1;
    }

    @Override
    public void shutdown() {
        // The owning service stops the native runtime; this adapter owns no
        // separate native state and must not tear the service down twice.
        // Any popup window objects still tracked here are released; the native
        // side already dropped its WebContents in nativeStop.
        mPopupController.destroyAll();
    }

    // ------------------------------------------------------------------
    // Native state
    // ------------------------------------------------------------------

    private Map<String, Object> readStatus() {
        try {
            // Native status is a state snapshot, not a request result: it has
            // "ready", not "ok". Parsing it through the operation-result check
            // would turn every successful status read into an error.
            return readNativeJson(new Callable<String>() {
                @Override
                public String call() {
                    return ExtensionRuntimeServiceJni.get().nativeStatus();
                }
            }, "native status");
        } catch (IpcException e) {
            Log.w(TAG, "native status call failed: " + e.getMessage());
            Map<String, Object> failed = new LinkedHashMap<>();
            failed.put("ready", Boolean.FALSE);
            failed.put("error", e.getMessage());
            return failed;
        }
    }

    /**
     * Waits until the native ladder is ready or failed (or the handshake
     * budget ends). READY additionally waits for the unpacked restore pass:
     * an extension the previous process installed must be in the registry
     * before the host starts driving events at it.
     */
    private String awaitTerminalState() {
        long deadline = SystemClock.uptimeMillis() + CAPABILITY_WAIT_MS;
        String state = runtimeStateName(readStatus());
        while (!"FAILED".equals(state) && SystemClock.uptimeMillis() < deadline) {
            if ("READY".equals(state) && restoresFinished()) {
                break;
            }
            try {
                Thread.sleep(POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            state = runtimeStateName(readStatus());
        }
        logReady(state);
        if ("READY".equals(state)) {
            logRestoreEvidence();
        }
        return state;
    }

    /**
     * Reports the unpacked extensions the native restore pass revived. The
     * acceptance driver reads this evidence from logcat, so every restored
     * id is reported once per runtime process under this class's tag.
     */
    private void logRestoreEvidence() {
        try {
            Map<String, Object> management = readManagementState();
            Object raw = management.get("restored_extension_ids");
            int restored = 0;
            if (raw instanceof List) {
                restored = ((List<?>) raw).size();
                for (Object item : (List<?>) raw) {
                    if (item instanceof String && mLoggedRestores.add((String) item)) {
                        Log.i(TAG, "CEM restored unpacked extension " + item);
                    }
                }
            }
            if (!mRestoreSummaryLogged) {
                mRestoreSummaryLogged = true;
                Log.i(TAG, "CEM unpacked restore: loaded=" + restored
                        + " installed=" + management.get("installed_count"));
            }
            Object rawCrx = management.get("restored_crx_extension_ids");
            int restoredCrx = 0;
            if (rawCrx instanceof List) {
                restoredCrx = ((List<?>) rawCrx).size();
                for (Object item : (List<?>) rawCrx) {
                    if (item instanceof String && mLoggedCrxRestores.add((String) item)) {
                        Log.i(TAG, "CEM restored CRX extension " + item);
                    }
                }
            }
            if (!mCrxRestoreSummaryLogged) {
                mCrxRestoreSummaryLogged = true;
                Log.i(TAG, "CEM CRX restore: loaded=" + restoredCrx
                        + " installed=" + management.get("installed_count"));
            }
        } catch (IpcException e) {
            Log.w(TAG, "restore evidence unavailable: " + e.getMessage());
        }
    }

    private boolean restoresFinished() {
        try {
            Map<String, Object> management = readManagementState();
            Object restores = management.get("unpacked_restores_in_progress");
            return !(restores instanceof Number) || ((Number) restores).intValue() == 0;
        } catch (IpcException e) {
            return false;
        }
    }

    private Map<String, Object> readManagementState() throws IpcException {
        return readNativeJson(new Callable<String>() {
            @Override
            public String call() {
                return ExtensionRuntimeServiceJni.get().nativeManagementState();
            }
        }, "management state");
    }

    private void logReady(String state) {
        if ("READY".equals(state) && !mReadyLogged) {
            mReadyLogged = true;
            // Keep the Phase 7 acceptance line: the loader and the M6/M9
            // drivers gate cold start on this exact prefix.
            Log.i(TAG, "CEM native runtime READY: native registry is available");
        }
    }

    private void requireReady(String what) throws IpcException {
        String state = runtimeStateName(readStatus());
        if (!"READY".equals(state)) {
            throw new IpcException(IpcException.Code.NOT_AVAILABLE,
                    what + " unavailable: runtime is " + state);
        }
    }

    private static void checkCancelled(String what, IpcPeer.CancelToken token)
            throws IpcException {
        if (token != null && token.isCancelled()) {
            throw new IpcException(IpcException.Code.CANCELLED,
                    what + " cancelled before the native read");
        }
    }

    Map<String, Object> exchangeContent(Map<String, Object> request, IpcPeer.CancelToken token,
                                         IpcPeer peer) throws IpcException {
        requireReady("engine.content.exchange");
        return readNativeMap(() -> {
            checkCancelled("engine.content.exchange", token);
            if (!peer.isActive()) {
                throw new IpcException(IpcException.Code.SESSION_INVALID, "detached host");
            }
            return ExtensionRuntimeServiceJni.get().nativeContentExchange(Json.write(request));
        }, "engine.content.exchange");
    }

    private Map<String, Object> readNativeJson(Callable<String> call, String what)
            throws IpcException {
        String json = callOnUiThread(call);
        try {
            return Json.parseObject(json);
        } catch (Throwable t) {
            throw new IpcException(IpcException.Code.INTERNAL,
                    what + " returned unparseable native JSON", t);
        }
    }

    private Map<String, Object> readNativeMap(Callable<String> call, String what)
            throws IpcException {
        Map<String, Object> result = readNativeJson(call, what);
        if (!Boolean.TRUE.equals(result.get("ok"))) {
            Object code = result.get("code");
            Object detail = result.get("detail");
            throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                    what + " failed" + (code == null ? "" : " [" + code + "]")
                            + ": " + (detail == null ? result : detail));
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

    private static String runtimeStateName(Map<String, Object> status) {
        if (Boolean.TRUE.equals(status.get("ready"))) {
            return "READY";
        }
        Object error = status.get("error");
        if (error instanceof String && !((String) error).isEmpty()) {
            return "FAILED";
        }
        return "INITIALIZING";
    }

    private static String stageName(Map<String, Object> status, String state) {
        Object stage = status.get("stage");
        if (stage instanceof String && !((String) stage).isEmpty()) {
            return (String) stage;
        }
        return "READY".equals(state) ? "READY"
                : ("FAILED".equals(state) ? "FAILED" : "STARTING");
    }

    private static List<String> ladder() {
        return Arrays.asList("STARTING", "READY");
    }

    private static void copyStatusFields(Map<String, Object> status,
                                         Map<String, Object> target) {
        for (Map.Entry<String, Object> entry : status.entrySet()) {
            String key = entry.getKey();
            if ("ready".equals(key) || "stage".equals(key) || "error".equals(key)
                    || target.containsKey(key)) {
                continue;
            }
            target.put(key, entry.getValue());
        }
    }

    private static Map<String, Object> row(String id, String status, String detail) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("status", status);
        row.put("detail", detail);
        return row;
    }
}
