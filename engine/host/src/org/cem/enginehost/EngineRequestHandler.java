// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.enginehost;

import org.cem.loader.capability.CapabilityIds;
import org.cem.loader.ipc.IpcException;
import org.cem.loader.ipc.IpcPeer;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Routes authenticated requests to the engine runtime.
 *
 * <p>The service answers three meta methods itself; every method under the
 * {@code engine.} namespace is forwarded to the runtime, which decides whether
 * it can serve it. Unknown methods are UNKNOWN_METHOD rather than being
 * silently ignored. Values are JSON-encodable primitives, lists and maps only.
 */
public final class EngineRequestHandler implements IpcPeer.Handler {

    private final EngineRuntime runtime;

    public EngineRequestHandler(EngineRuntime runtime) {
        if (runtime == null) {
            throw new IllegalArgumentException("runtime is required");
        }
        this.runtime = runtime;
    }

    @Override
    public Map<String, Object> handle(String method, Map<String, Object> params,
                                      IpcPeer.CancelToken token) throws IpcException {
        if (CapabilityIds.ENGINE_HEALTH.equals(method)) {
            return runtime.health();
        }
        if (CapabilityIds.ENGINE_CAPABILITIES.equals(method)) {
            Map<String, Object> result = new LinkedHashMap<>();
            List<Map<String, Object>> rows = runtime.capabilities();
            result.put("capabilities", rows == null
                    ? Collections.<Map<String, Object>>emptyList() : rows);
            return result;
        }
        if (CapabilityIds.ENGINE_RUNTIME_STATE.equals(method)) {
            return runtime.state();
        }
        if (method.startsWith("engine.")) {
            return runtime.invoke(method, params == null
                    ? Collections.<String, Object>emptyMap() : params, token);
        }
        throw new IpcException(IpcException.Code.UNKNOWN_METHOD,
                "unknown method: " + method);
    }
}