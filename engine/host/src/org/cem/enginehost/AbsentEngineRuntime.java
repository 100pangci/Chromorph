// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.enginehost;

import android.content.Context;

import org.cem.loader.capability.CapabilityIds;
import org.cem.loader.ipc.IpcException;
import org.cem.loader.ipc.IpcPeer;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipFile;

/**
 * Runtime implementation for a host APK that does not embed the engine.
 *
 * <p>This is not a placeholder that pretends to work: it exists so the
 * production IPC path can be exercised on a real device before the native
 * runtime is embedded, and so the compatibility report names the exact gap.
 * It advertises:
 *
 * <ul>
 *   <li>{@code engine.health} as DEGRADED — the service answers, but the
 *       runtime ladder has not reached READY;
 *   <li>{@code engine.runtime_state}/{@code engine.capabilities} as DEGRADED,
 *       reporting {@code UNAVAILABLE};
 *   <li>every extension, event and DNR capability as UNSUPPORTED.
 * </ul>
 *
 * <p>If {@code libcem_engine.so} is present in the APK but no JNI bridge is
 * compiled in, the reason says so rather than claiming the library is absent.
 * Detection only inspects the APK; it never {@code dlopen}s a library it cannot
 * call.
 */
public final class AbsentEngineRuntime implements EngineRuntime {

    private static final String TAG = "CEMEngine";

    private final String reason;

    private AbsentEngineRuntime(String reason) {
        this.reason = reason;
    }

    /** Detects what is bundled in this host APK and records the truth. */
    public static AbsentEngineRuntime detect(Context context) {
        String reason;
        try {
            String apk = context.getApplicationInfo().sourceDir;
            if (apk == null || !bundlesEngine(new File(apk))) {
                reason = "libcem_engine.so is not bundled in the engine host APK";
            } else {
                reason = "libcem_engine.so is bundled but this host has no JNI"
                        + " bridge compiled; the Java service cannot call the C ABI";
            }
        } catch (Throwable t) {
            reason = "cannot inspect engine host APK: " + t.getClass().getSimpleName();
        }
        return new AbsentEngineRuntime(reason);
    }

    /** Visible for tests: a runtime with a caller-supplied reason. */
    static AbsentEngineRuntime withReason(String reason) {
        return new AbsentEngineRuntime(reason);
    }

    private static boolean bundlesEngine(File apk) {
        try (ZipFile zip = new ZipFile(apk)) {
            return zip.getEntry("lib/arm64-v8a/libcem_engine.so") != null
                    || zip.getEntry("lib/armeabi-v7a/libcem_engine.so") != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public Map<String, Object> health() {
        Map<String, Object> health = new LinkedHashMap<>();
        health.put("ok", Boolean.FALSE);
        health.put("service", "reachable");
        health.put("protocol", Long.valueOf(EngineHostInfo.PROTOCOL_VERSION));
        health.put("host_build_id", EngineHostInfo.ENGINE_BUILD_ID);
        health.put("runtime_state", "UNAVAILABLE");
        health.put("reason", reason);
        return health;
    }

    @Override
    public Map<String, Object> state() {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("state", "UNAVAILABLE");
        state.put("ladder", Arrays.asList("HOST_STARTED", "UNAVAILABLE"));
        state.put("host_build_id", EngineHostInfo.ENGINE_BUILD_ID);
        state.put("reason", reason);
        return state;
    }

    @Override
    public List<Map<String, Object>> capabilities() {
        List<Map<String, Object>> rows = new ArrayList<>();
        // Transport-level answers exist and are exercised by a real round
        // trip, but they report the runtime as unavailable; DEGRADED is the
        // strongest honest status.
        rows.add(row(CapabilityIds.ENGINE_HEALTH, "DEGRADED", reason));
        rows.add(row(CapabilityIds.ENGINE_CAPABILITIES, "DEGRADED", reason));
        rows.add(row(CapabilityIds.ENGINE_RUNTIME_STATE, "DEGRADED", reason));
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
            rows.add(row(id, "UNSUPPORTED", reason));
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

    @Override
    public Map<String, Object> invoke(String method, Map<String, Object> params,
                                      IpcPeer.CancelToken token) throws IpcException {
        // No method that needs extension state can be served. This is a typed,
        // retryable=false refusal, not an empty success.
        throw new IpcException(IpcException.Code.NOT_AVAILABLE,
                "engine runtime is unavailable: " + reason);
    }

    @Override
    public void shutdown() {
        // Nothing owned.
    }
}