// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.capability;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Runs the provider pipeline and turns the resulting evidence into a
 * {@link CompatibilityReport}.
 *
 * <p>Providers run in the order they were added. Each provider walks its own
 * discover -> resolve -> validate pipeline against the registry. A provider
 * exception is recorded as evidence and degrades only capabilities that this
 * provider had not already proven; it never overwrites another provider's
 * validated contract with "unsupported".
 *
 * <p>There is no fixed T1-before-T5 ordering. The pipeline order is the
 * caller's preference (cheapest/most verifiable first), but the final
 * selection is by measured status, so a late JNI provider can legitimately
 * outrank an earlier CDP provider if only the former validated.
 */
public final class CapabilityResolver {

    private final CapabilityRegistry registry;
    private final List<CapabilityProvider> providers = new ArrayList<>();
    private final ProviderSelector selector;
    private final List<String> notes = new ArrayList<>();

    public CapabilityResolver(CapabilityRegistry registry) {
        if (registry == null) {
            throw new IllegalArgumentException("registry is null");
        }
        this.registry = registry;
        this.selector = new ProviderSelector(providers);
    }

    public CapabilityRegistry registry() {
        return registry;
    }

    public synchronized void addProvider(CapabilityProvider provider) {
        if (provider == null) {
            throw new IllegalArgumentException("provider is null");
        }
        for (CapabilityProvider existing : providers) {
            if (existing.id().equals(provider.id())) {
                throw new IllegalStateException("provider already registered: " + provider.id());
            }
        }
        providers.add(provider);
        for (CapabilityDescriptor descriptor : provider.descriptors()) {
            if (registry.descriptor(descriptor.id()) == null) {
                registry.register(descriptor);
            }
        }
    }

    /**
     * Removes a provider by id. Used when a provider is replaced across an
     * engine reconnect: the old provider's session is dead and re-running it
     * would overwrite the replacement's freshly validated contract with stale
     * failures. The capability rows stay registered; the new provider updates
     * them on its own resolve pass.
     */
    public synchronized boolean removeProvider(String id) {
        boolean removed = false;
        for (int i = providers.size() - 1; i >= 0; i--) {
            if (providers.get(i).id().equals(id)) {
                providers.remove(i);
                removed = true;
            }
        }
        if (removed) {
            notes.add("provider removed: " + id);
        }
        return removed;
    }

    /** Registers a capability no provider supplies, so it is reported as such. */
    public synchronized void register(CapabilityDescriptor descriptor) {
        if (registry.descriptor(descriptor.id()) == null) {
            registry.register(descriptor);
        }
    }

    public List<CapabilityProvider> providers() {
        return new ArrayList<>(providers);
    }

    /**
     * Runs every provider pipeline. Safe to call again after a host update;
     * INVALIDATED capabilities are rediscovered by the providers.
     */
    public synchronized void resolveAll() {
        for (CapabilityProvider provider : providers) {
            runProvider(provider);
        }
    }

    private void runProvider(CapabilityProvider provider) {
        try {
            provider.discover(registry);
        } catch (Throwable t) {
            failProvider(provider, "discover", t);
            return;
        }
        try {
            provider.resolve(registry);
        } catch (Throwable t) {
            failProvider(provider, "resolve", t);
            return;
        }
        try {
            provider.validate(registry);
        } catch (Throwable t) {
            failProvider(provider, "validate", t);
        }
    }

    private void failProvider(CapabilityProvider provider, String phase, Throwable t) {
        String reason = phase + " failed: " + t.getClass().getSimpleName()
                + (t.getMessage() == null ? "" : ": " + t.getMessage());
        notes.add("provider " + provider.id() + " " + reason);
        Map<String, String> facts = new LinkedHashMap<>();
        facts.put("phase", phase);
        facts.put("exception", t.getClass().getName());
        for (String capabilityId : provider.capabilities()) {
            CapabilityRegistry.Snapshot snapshot = registry.snapshot(capabilityId);
            if (snapshot == null) {
                continue;
            }
            // Do not clobber a contract another provider already validated.
            if (snapshot.status == CapabilityStatus.UNKNOWN
                    || snapshot.status == CapabilityStatus.DISCOVERED) {
                registry.recordUnsupported(capabilityId, provider.id(), reason, facts);
            }
        }
    }

    /** Builds the report for the given requirements without changing evidence. */
    public synchronized CompatibilityReport report(List<CapabilityRequirement> requirements,
                                                   HostIdentity identity,
                                                   HostSession session,
                                                   String engineBuildId,
                                                   int protocolVersion) {
        List<CompatibilityReport.Row> rows = new ArrayList<>();
        for (CapabilityRequirement requirement : requirements) {
            CapabilityRegistry.Snapshot snapshot = registry.snapshot(requirement.capabilityId);
            CapabilityStatus observed = snapshot == null
                    ? CapabilityStatus.UNKNOWN : snapshot.status;
            boolean satisfied = requirement.satisfiedBy(observed);
            ProviderSelector.Selection selection = selector.select(
                    requirement.capabilityId, registry,
                    requirement.minimumStatus == CapabilityStatus.DEGRADED);
            String provider = "";
            String failure = "";
            String coverage = "";
            if (selection.provider != null) {
                provider = selection.provider.id();
            }
            if (snapshot != null) {
                failure = snapshot.failureReason;
                coverage = snapshot.coverage;
            }
            if (!satisfied && selection.provider == null && failure.isEmpty()) {
                failure = selection.reason;
            }
            rows.add(new CompatibilityReport.Row(requirement.capabilityId,
                    requirement.required, requirement.minimumStatus, observed,
                    provider, failure, coverage, satisfied));
        }
        return new CompatibilityReport(identity, session, engineBuildId, protocolVersion,
                rows, registry.snapshots(), notes);
    }

    /** Invalidates a provider's binding, e.g. after the host identity changed. */
    public synchronized void invalidate(String providerId, String reason) {
        for (CapabilityProvider provider : providers) {
            if (provider.id().equals(providerId)) {
                provider.invalidate(registry, reason);
                return;
            }
        }
        notes.add("cannot invalidate unknown provider " + providerId);
    }

    public synchronized void shutdown() {
        for (CapabilityProvider provider : providers) {
            try {
                provider.shutdown();
            } catch (Throwable t) {
                notes.add("provider " + provider.id() + " shutdown failed: " + t);
            }
        }
        providers.clear();
    }

    public synchronized List<String> notes() {
        return new ArrayList<>(notes);
    }
}