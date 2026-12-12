// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.capability.provider;

import org.cem.loader.capability.CapabilityDescriptor;
import org.cem.loader.capability.CapabilityIds;
import org.cem.loader.capability.CapabilityProvider;
import org.cem.loader.capability.CapabilityRegistry;
import org.cem.loader.capability.CapabilityRequest;
import org.cem.loader.capability.CapabilityStatus;
import org.cem.loader.capability.ProviderException;
import org.cem.loader.capability.ProviderType;
import org.cem.loader.ipc.IpcException;
import org.cem.loader.ipc.IpcPeer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Provider for the independent extension engine, reached over the real IPC
 * session.
 *
 * <p>It reports exactly what the engine advertised in its HELLO_ACK and what a
 * live {@code engine.health} round trip proves. A missing capability in the
 * engine's declaration is UNSUPPORTED here; it is never invented from the
 * engine's version string. A declared AVAILABLE capability that fails the
 * health round trip is DEGRADED, not AVAILABLE.
 *
 * <p>The engine owns extension state. Every invoke is a real request; nothing
 * is answered from a local cache. The provider is platform-free so the same
 * path is exercised by the JVM IPC tests.
 */
public final class EngineIpcProvider implements CapabilityProvider {

    public static final String METHOD_HEALTH = "engine.health";
    public static final String METHOD_CAPABILITIES = "engine.capabilities";

    private static final String[] ENGINE_CAPABILITIES = {
            CapabilityIds.ENGINE_HEALTH,
            CapabilityIds.ENGINE_CAPABILITIES,
            CapabilityIds.ENGINE_RUNTIME_STATE,
            CapabilityIds.ENGINE_EXTENSION_LIST,
            CapabilityIds.ENGINE_EXTENSION_GET,
            CapabilityIds.ENGINE_EXTENSION_INSTALL,
            CapabilityIds.ENGINE_EXTENSION_UNINSTALL,
            CapabilityIds.ENGINE_EXTENSION_ENABLE,
            CapabilityIds.ENGINE_EXTENSION_DISABLE,
            CapabilityIds.ENGINE_EXTENSION_RELOAD,
            CapabilityIds.ENGINE_EXTENSION_STORAGE,
            CapabilityIds.ENGINE_EXTENSION_ACTION,
            CapabilityIds.ENGINE_EXTENSION_POPUP,
            CapabilityIds.ENGINE_EXTENSIONS_PAGE,
            CapabilityIds.ENGINE_EVENT_DISPATCH,
            CapabilityIds.ENGINE_EVENT_BROADCAST,
            CapabilityIds.ENGINE_RUNTIME_MESSAGE,
            CapabilityIds.ENGINE_DNR_EVALUATE,
    };

    private final String id;
    private final IpcPeer peer;
    private final long timeoutMs;
    private final List<String> capabilities = Arrays.asList(ENGINE_CAPABILITIES);

    public EngineIpcProvider(String id, IpcPeer peer, long timeoutMs) {
        this.id = id;
        this.peer = peer;
        this.timeoutMs = Math.max(100, timeoutMs);
    }

    @Override
    public String id() {
        return id;
    }

    @Override
    public ProviderType type() {
        return ProviderType.ENGINE;
    }

    @Override
    public List<CapabilityDescriptor> descriptors() {
        List<CapabilityDescriptor> out = new ArrayList<>();
        for (String capabilityId : capabilities) {
            out.add(CapabilityDescriptor.builder(capabilityId,
                            "engine capability " + capabilityId)
                    .provider(ProviderType.ENGINE)
                    .source("IPC to independent engine")
                    .thread("any; blocking request must not run on the UI thread")
                    .permission("authenticated host session")
                    .lifecycle("active engine session and engine generation")
                    .coverage("as declared by the engine in HELLO_ACK")
                    .build());
        }
        return out;
    }

    @Override
    public List<String> capabilities() {
        return capabilities;
    }

    @Override
    public void discover(CapabilityRegistry registry) {
        if (!peer.isActive()) {
            failAll(registry, "engine IPC session is not active");
            return;
        }
        Map<String, String> server = peer.peerCapabilities();
        for (String capabilityId : capabilities) {
            if (server.containsKey(capabilityId)) {
                Map<String, String> facts = new LinkedHashMap<>();
                facts.put("engine_status", server.get(capabilityId));
                facts.put("session_id", peer.sessionId());
                facts.put("generation", Long.toString(peer.generation()));
                registry.recordDiscovered(capabilityId, id,
                        "engine advertised " + capabilityId, facts);
            }
        }
    }

    @Override
    public void resolve(CapabilityRegistry registry) {
        if (!peer.isActive()) {
            return;
        }
        Map<String, String> server = peer.peerCapabilities();
        for (String capabilityId : capabilities) {
            String engineStatus = server.get(capabilityId);
            if (engineStatus == null) {
                registry.recordUnsupported(capabilityId, id,
                        "engine did not advertise this capability", null);
                continue;
            }
            Map<String, String> facts = new LinkedHashMap<>();
            facts.put("engine_status", engineStatus);
            if ("AVAILABLE".equals(engineStatus)) {
                registry.recordResolved(capabilityId, id,
                        "engine declares AVAILABLE; health not yet exercised", facts);
            } else if ("DEGRADED".equals(engineStatus)) {
                registry.recordResolved(capabilityId, id,
                        "engine declares DEGRADED", facts);
            } else {
                registry.recordUnsupported(capabilityId, id,
                        "engine declares " + engineStatus, facts);
            }
        }
    }

    @Override
    public void validate(CapabilityRegistry registry) {
        if (!peer.isActive()) {
            return;
        }
        // One real round trip proves the transport and the engine's own state
        // machine. It is used only for capabilities the engine declared
        // AVAILABLE; a DEGRADED declaration stays degraded.
        boolean healthy;
        String detail;
        try {
            Map<String, Object> health = request(METHOD_HEALTH,
                    new LinkedHashMap<String, Object>());
            healthy = Boolean.TRUE.equals(health.get("ok"))
                    || "READY".equals(health.get("runtime_state"))
                    || "ACTIVE".equals(health.get("runtime_state"));
            detail = "engine.health -> " + health;
        } catch (IpcException e) {
            healthy = false;
            detail = "engine.health failed: " + e.code + ": " + e.getMessage();
        }
        for (String capabilityId : capabilities) {
            CapabilityRegistry.Snapshot snapshot = registry.snapshot(capabilityId);
            if (snapshot == null) {
                continue;
            }
            if (snapshot.status == CapabilityStatus.RESOLVED
                    && "AVAILABLE".equals(peer.peerCapabilities().get(capabilityId))) {
                if (healthy) {
                    Map<String, String> facts = new LinkedHashMap<>();
                    facts.put("session_id", peer.sessionId());
                    registry.recordValidated(capabilityId, id, detail, facts);
                    registry.recordAvailable(capabilityId, id,
                            "engine IPC round trip succeeded", facts);
                } else {
                    registry.recordInvocationFailure(capabilityId, id, detail, null);
                }
            } else if (snapshot.status == CapabilityStatus.RESOLVED
                    && "DEGRADED".equals(peer.peerCapabilities().get(capabilityId))) {
                Map<String, String> facts = new LinkedHashMap<>();
                facts.put("engine_status", "DEGRADED");
                registry.recordDegraded(capabilityId, id,
                        "engine-declared subset", "engine declared DEGRADED", facts);
            }
        }
    }

    @Override
    public Map<String, Object> invoke(CapabilityRequest request) throws ProviderException {
        if (!capabilities.contains(request.capabilityId)) {
            throw new ProviderException(ProviderException.Code.UNSUPPORTED,
                    "not an engine capability: " + request.capabilityId, false);
        }
        if (!peer.isActive()) {
            throw new ProviderException(ProviderException.Code.NOT_AVAILABLE,
                    "engine session is not active", true);
        }
        String method = request.capabilityId;
        try {
            return request(method, new LinkedHashMap<>(request.params));
        } catch (IpcException e) {
            throw new ProviderException(map(e.code), e.getMessage(), e.retryable(), e);
        }
    }

    private Map<String, Object> request(String method, Map<String, Object> params)
            throws IpcException {
        return peer.requestBlocking(method, params, Math.max(timeoutMs, 1000));
    }

    private static ProviderException.Code map(IpcException.Code code) {
        switch (code) {
            case TIMEOUT: return ProviderException.Code.TIMEOUT;
            case CANCELLED: return ProviderException.Code.CANCELLED;
            case BACKPRESSURE:
            case RATE_LIMITED: return ProviderException.Code.BACKPRESSURE;
            case AUTH_DENIED: return ProviderException.Code.AUTH_DENIED;
            case TRANSPORT_FAILURE:
            case PEER_DIED: return ProviderException.Code.TRANSPORT_FAILURE;
            case NOT_AVAILABLE: return ProviderException.Code.NOT_AVAILABLE;
            case INVALID_ARGUMENT: return ProviderException.Code.INVALID_ARGUMENT;
            default: return ProviderException.Code.INTERNAL;
        }
    }

    @Override
    public void invalidate(CapabilityRegistry registry, String reason) {
        // Registry-driven invalidation is performed by the resolver; nothing
        // provider-local to release here.
    }

    @Override
    public void shutdown() {
        peer.close("provider shutdown");
    }

    private void failAll(CapabilityRegistry registry, String reason) {
        for (String capabilityId : capabilities) {
            registry.recordUnsupported(capabilityId, id, reason, null);
        }
    }
}