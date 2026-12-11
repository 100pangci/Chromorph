// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.capability.provider;

import android.util.Log;

import org.cem.loader.capability.CapabilityDescriptor;
import org.cem.loader.capability.CapabilityIds;
import org.cem.loader.capability.CapabilityProvider;
import org.cem.loader.capability.CapabilityRegistry;
import org.cem.loader.capability.CapabilityRequest;
import org.cem.loader.capability.CapabilityStatus;
import org.cem.loader.capability.ProviderException;
import org.cem.loader.capability.ProviderType;
import org.cem.loader.cdp.CdpClient;
import org.cem.loader.ipc.Json;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * T1 provider: the official Chrome browser's own DevTools server.
 *
 * <p>Official Chrome exposes a DevTools server on the abstract Unix socket
 * {@code chrome_devtools_remote} when remote debugging is allowed. The module
 * lives in the same process and uid, so it can speak HTTP and WebSocket to that
 * socket without adb, a port forward, or a second browser. The provider treats
 * that as a structured host protocol: discovery is only a declared candidate,
 * resolution requires the real {@code /json/version} handshake, and AVAILABLE
 * requires an answered CDP command.
 *
 * <p>This is an execution seam, not an extension seam. {@code Fetch} can apply
 * decisions the engine made; it cannot make the engine's extension system
 * appear in the host.
 */
public final class CdpProvider implements CapabilityProvider {

    private static final String TAG = "CEM";

    private final String id;
    private CdpClient client;

    public CdpProvider(String id) {
        this.id = id;
    }

    @Override
    public String id() {
        return id;
    }

    @Override
    public ProviderType type() {
        return ProviderType.CDP;
    }

    @Override
    public List<CapabilityDescriptor> descriptors() {
        List<CapabilityDescriptor> out = new ArrayList<>();
        out.add(CapabilityDescriptor.builder(CapabilityIds.CDP_BROWSER,
                        "read browser identity over the host's own DevTools session")
                .provider(ProviderType.CDP)
                .source("abstract socket @chrome_devtools_remote")
                .thread("any non-UI thread; calls block on the CDP reader")
                .permission("same uid as the official browser")
                .lifecycle("browser process alive")
                .coverage("Browser domain")
                .build());
        out.add(CapabilityDescriptor.builder(CapabilityIds.CDP_TARGET,
                        "enumerate the host's live DevTools targets")
                .provider(ProviderType.CDP)
                .source("abstract socket @chrome_devtools_remote")
                .thread("any non-UI thread; calls block on the CDP reader")
                .permission("same uid as the official browser")
                .lifecycle("browser process alive")
                .coverage("Target domain")
                .build());
        return out;
    }

    @Override
    public List<String> capabilities() {
        return Arrays.asList(CapabilityIds.CDP_BROWSER, CapabilityIds.CDP_TARGET);
    }

    @Override
    public void discover(CapabilityRegistry registry) {
        for (String capabilityId : capabilities()) {
            Map<String, String> facts = new LinkedHashMap<>();
            facts.put("socket", "@chrome_devtools_remote");
            registry.recordDiscovered(capabilityId, id,
                    "official Chrome DevTools abstract socket is the declared T1 surface",
                    facts);
        }
    }

    @Override
    public void resolve(CapabilityRegistry registry) {
        CdpClient connected = connect();
        if (connected == null) {
            // Leave the capabilities DISCOVERED: the server may start later in
            // this process, and the refresh path must be able to promote them.
            return;
        }
        Map<String, String> facts = versionFacts(connected);
        for (String capabilityId : capabilities()) {
            registry.recordResolved(capabilityId, id,
                    "DevTools /json/version answered: " + facts.get("browser"), facts);
        }
    }

    @Override
    public void validate(CapabilityRegistry registry) {
        CdpClient connected = connect();
        if (connected == null) {
            return; // resolve already named the failure
        }
        for (String capabilityId : capabilities()) {
            CapabilityRegistry.Snapshot snapshot = registry.snapshot(capabilityId);
            if (snapshot == null || (snapshot.status != CapabilityStatus.RESOLVED
                    && snapshot.status != CapabilityStatus.DISCOVERED)) {
                continue;
            }
            try {
                if (CapabilityIds.CDP_BROWSER.equals(capabilityId)) {
                    Map<String, Object> result = connected.call("Browser.getVersion", null);
                    Map<String, String> facts = new LinkedHashMap<>();
                    facts.put("product", String.valueOf(result.get("product")));
                    facts.put("protocol", String.valueOf(result.get("protocolVersion")));
                    facts.put("revision", String.valueOf(result.get("revision")));
                    registry.recordValidated(capabilityId, id,
                            "Browser.getVersion answered over the in-process CDP socket",
                            facts);
                    registry.recordAvailable(capabilityId, id,
                            "real CDP call on @chrome_devtools_remote", facts);
                } else {
                    Map<String, Object> result = connected.call("Target.getTargets", null);
                    Object infos = result.get("targetInfos");
                    int count = infos instanceof List ? ((List<?>) infos).size() : -1;
                    Map<String, String> facts = new LinkedHashMap<>();
                    facts.put("targets", Integer.toString(count));
                    registry.recordValidated(capabilityId, id,
                            "Target.getTargets returned " + count + " targets", facts);
                    registry.recordAvailable(capabilityId, id,
                            "real CDP target enumeration", facts);
                }
            } catch (Throwable t) {
                Log.w(TAG, "CEM CDP validation failed for " + capabilityId, t);
                close();
                return;
            }
        }
    }

    @Override
    public Map<String, Object> invoke(CapabilityRequest request) throws ProviderException {
        CdpClient connected = connect();
        if (connected == null) {
            throw new ProviderException(ProviderException.Code.NOT_AVAILABLE,
                    "no in-process DevTools session", true);
        }
        try {
            if (CapabilityIds.CDP_BROWSER.equals(request.capabilityId)) {
                return connected.call("Browser.getVersion", null);
            }
            if (CapabilityIds.CDP_TARGET.equals(request.capabilityId)) {
                return connected.call("Target.getTargets", null);
            }
        } catch (Throwable t) {
            close();
            throw new ProviderException(ProviderException.Code.TRANSPORT_FAILURE,
                    "CDP call failed: " + t, true);
        }
        throw new ProviderException(ProviderException.Code.UNSUPPORTED,
                "no CDP mapping for " + request.capabilityId, false);
    }

    @Override
    public void invalidate(CapabilityRegistry registry, String reason) {
        close();
    }

    @Override
    public void shutdown() {
        close();
    }

    private synchronized CdpClient connect() {
        if (client != null) {
            return client;
        }
        try {
            client = CdpClient.connect();
            return client;
        } catch (Throwable t) {
            Log.w(TAG, "CEM CDP connect failed: " + t);
            client = null;
            return null;
        }
    }

    private synchronized void close() {
        if (client != null) {
            client.close();
            client = null;
        }
    }

    private Map<String, String> versionFacts(CdpClient connected) {
        Map<String, String> facts = new LinkedHashMap<>();
        try {
            Map<String, Object> version =
                    Json.parseObject(connected.versionJson());
            facts.put("browser", String.valueOf(version.get("Browser")));
            facts.put("protocol", String.valueOf(version.get("Protocol-Version")));
            facts.put("package", String.valueOf(version.get("Android-Package")));
        } catch (Throwable t) {
            facts.put("browser", "unparseable /json/version");
        }
        return facts;
    }
}