// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.capability.provider;

import org.cem.loader.capability.CapabilityDescriptor;
import org.cem.loader.capability.CapabilityIds;
import org.cem.loader.capability.CapabilityProvider;
import org.cem.loader.capability.CapabilityRegistry;
import org.cem.loader.capability.CapabilityRequest;
import org.cem.loader.capability.ProviderException;
import org.cem.loader.capability.ProviderType;
import org.cem.loader.host.HostInterfaceManifest;
import org.cem.loader.host.HostInterfaceResolver;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * T2 provider: reads {@code WebContents} state through the JNI Zero mux entry.
 *
 * <p>Resolution is two facts that must both hold: the installed dex declares
 * the mux method with the expected descriptor, and the caller's bytecode
 * supplies a switch constant immediately before the call. A manifest that
 * only knows the class name is not enough, and an incomplete artifact identity
 * is refused outright — a switch number from a binary that is not this
 * process's binary would dispatch to an unrelated native function.
 *
 * <p>Validation requires a live object. Resolution alone stops at RESOLVED;
 * only {@link LiveProbe} exercising the real JN call can make the capability
 * AVAILABLE. That callback is supplied by the loader, which owns the trusted
 * WebContents handle.
 */
public final class JniZeroProvider implements CapabilityProvider {

    /** Reads one live WebContents; returns null when no live handle exists. */
    public interface LiveProbe {
        Result probe(String capabilityId) throws Exception;
    }

    public static final class Result {
        public final boolean available;
        public final boolean value;
        public final String detail;

        public Result(boolean available, boolean value, String detail) {
            this.available = available;
            this.value = value;
            this.detail = detail == null ? "" : detail;
        }

        public static Result unavailable(String reason) {
            return new Result(false, false, reason);
        }
    }

    private final String id;
    private final HostInterfaceResolver resolver;
    private final LiveProbe probe;
    private HostInterfaceManifest manifest;

    public JniZeroProvider(String id, HostInterfaceResolver resolver, LiveProbe probe) {
        this.id = id;
        this.resolver = resolver;
        this.probe = probe;
    }

    @Override
    public String id() {
        return id;
    }

    @Override
    public ProviderType type() {
        return ProviderType.JNI_ZERO;
    }

    @Override
    public List<CapabilityDescriptor> descriptors() {
        List<CapabilityDescriptor> out = new ArrayList<>();
        out.add(CapabilityDescriptor.builder(CapabilityIds.WEB_CONTENTS_IS_INCOGNITO,
                        "read the live WebContents' off-the-record state")
                .provider(ProviderType.JNI_ZERO)
                .source("JNI Zero mux switch resolved from installed dex")
                .thread("browser UI thread")
                .lifecycle("live WebContents handle")
                .coverage("incognito bit only")
                .condition("host identity complete")
                .build());
        out.add(CapabilityDescriptor.builder(CapabilityIds.WEB_CONTENTS_IS_DESTROYED,
                        "detect a destroyed WebContents before using its handle")
                .provider(ProviderType.JNI_ZERO)
                .source("JNI Zero mux switch resolved from installed dex")
                .thread("browser UI thread")
                .lifecycle("live WebContents handle")
                .coverage("destroyed bit only")
                .condition("host identity complete")
                .build());
        return out;
    }

    @Override
    public List<String> capabilities() {
        return Arrays.asList(CapabilityIds.WEB_CONTENTS_IS_INCOGNITO,
                CapabilityIds.WEB_CONTENTS_IS_DESTROYED);
    }

    @Override
    public void discover(CapabilityRegistry registry) {
        manifest = resolver.resolve();
        if (manifest == null) {
            failAll(registry, "host dex unreadable; no manifest");
            return;
        }
        if (!manifest.identityComplete()) {
            failAll(registry, "host identity incomplete: " + manifest.digestFailures
                    + (manifest.buildId == null ? ", build id missing" : ""));
            return;
        }
        for (String capabilityId : capabilities()) {
            Map<String, String> facts = new LinkedHashMap<>();
            facts.put("abi", manifest.primaryAbi);
            facts.put("build_id", manifest.buildId);
            facts.put("version", manifest.versionName);
            registry.recordDiscovered(capabilityId, id,
                    "mux surface discovered in installed dex", facts);
        }
    }

    @Override
    public void resolve(CapabilityRegistry registry) {
        if (manifest == null || !manifest.identityComplete()) {
            return; // discover already recorded the named failure
        }
        for (String capabilityId : capabilities()) {
            String interfaceId = interfaceId(capabilityId);
            HostInterfaceResolver.Resolved resolved = null;
            for (HostInterfaceResolver.Resolved entry : manifest.entries()) {
                if (entry.id.equals(interfaceId)) {
                    resolved = entry;
                    break;
                }
            }
            if (resolved == null) {
                registry.recordUnsupported(capabilityId, id, "interface not declared", null);
                continue;
            }
            if (resolved.ambiguous) {
                registry.recordAmbiguous(capabilityId, id, resolved.evidence, null);
                continue;
            }
            if (!resolved.resolved) {
                registry.recordUnsupported(capabilityId, id, resolved.evidence, null);
                continue;
            }
            Map<String, String> facts = new LinkedHashMap<>();
            facts.put("mux", resolved.mux);
            facts.put("switch", Integer.toString(resolved.switchNumber));
            facts.put("descriptor", resolved.descriptor);
            registry.recordResolved(capabilityId, id, resolved.evidence, facts);
        }
    }

    @Override
    public void validate(CapabilityRegistry registry) {
        if (probe == null) {
            return; // resolved but not exercised
        }
        for (String capabilityId : capabilities()) {
            CapabilityRegistry.Snapshot snapshot = registry.snapshot(capabilityId);
            if (snapshot == null || snapshot.status != org.cem.loader.capability
                    .CapabilityStatus.RESOLVED) {
                continue;
            }
            try {
                Result result = probe.probe(capabilityId);
                if (result == null || !result.available) {
                    registry.recordUnsupported(capabilityId, id,
                            result == null ? "no live WebContents" : result.detail, null);
                    continue;
                }
                Map<String, String> facts = new LinkedHashMap<>();
                facts.put("value", result.value ? "true" : "false");
                registry.recordValidated(capabilityId, id,
                        "live JNI call returned " + result.value + "; " + result.detail,
                        facts);
                registry.recordAvailable(capabilityId, id, result.detail, facts);
            } catch (Exception e) {
                registry.recordInvocationFailure(capabilityId, id,
                        "live probe failed: " + e, null);
            }
        }
    }

    @Override
    public Map<String, Object> invoke(CapabilityRequest request) throws ProviderException {
        if (!CapabilityIds.WEB_CONTENTS_IS_INCOGNITO.equals(request.capabilityId)
                && !CapabilityIds.WEB_CONTENTS_IS_DESTROYED.equals(request.capabilityId)) {
            throw new ProviderException(ProviderException.Code.UNSUPPORTED,
                    "not a JNI capability: " + request.capabilityId, false);
        }
        if (probe == null) {
            throw new ProviderException(ProviderException.Code.NOT_AVAILABLE,
                    "no live probe bound", true);
        }
        try {
            Result result = probe.probe(request.capabilityId);
            if (result == null || !result.available) {
                throw new ProviderException(ProviderException.Code.NOT_AVAILABLE,
                        result == null ? "no live WebContents" : result.detail, true);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("value", Boolean.valueOf(result.value));
            out.put("detail", result.detail);
            return out;
        } catch (ProviderException e) {
            throw e;
        } catch (Exception e) {
            throw new ProviderException(ProviderException.Code.INTERNAL,
                    "live probe failed: " + e, true, e);
        }
    }

    @Override
    public void invalidate(CapabilityRegistry registry, String reason) {
        // The registry invalidates the capabilities this provider owns; the
        // resolver calls this when the host artifact changed. The cached
        // manifest is dropped on the next discover().
        manifest = null;
    }

    @Override
    public void shutdown() {
        manifest = null;
    }

    private void failAll(CapabilityRegistry registry, String reason) {
        for (String capabilityId : capabilities()) {
            registry.recordUnsupported(capabilityId, id, reason, null);
        }
    }

    private static String interfaceId(String capabilityId) {
        return CapabilityIds.WEB_CONTENTS_IS_INCOGNITO.equals(capabilityId)
                ? "webcontents.isIncognito" : "webcontents.isDestroyed";
    }
}