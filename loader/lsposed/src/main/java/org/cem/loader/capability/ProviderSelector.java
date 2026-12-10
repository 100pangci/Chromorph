// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.capability;

import java.util.ArrayList;
import java.util.List;

/**
 * Chooses which provider serves a capability.
 *
 * <p>Selection uses the registry's measured status first: a provider whose
 * contract was validated against the running host beats a nominally
 * higher-tier provider that never got past DISCOVERED. Provider type quality
 * is only a tie-break between providers with the same measured status, and
 * only when both recorded evidence for that capability.
 *
 * <p>A provider that is not production-capable (DWARF/SIGNATURE/TEST) is never
 * selected for a production call, even if a test recorded evidence for it.
 */
public final class ProviderSelector {

    public static final class Selection {
        public final CapabilityProvider provider;
        public final CapabilityRegistry.Snapshot snapshot;
        public final String reason;

        Selection(CapabilityProvider provider, CapabilityRegistry.Snapshot snapshot,
                  String reason) {
            this.provider = provider;
            this.snapshot = snapshot;
            this.reason = reason;
        }

        public boolean usable() {
            return provider != null
                    && snapshot != null
                    && (snapshot.status == CapabilityStatus.AVAILABLE
                    || snapshot.status == CapabilityStatus.DEGRADED);
        }
    }

    private final List<CapabilityProvider> providers = new ArrayList<>();

    public ProviderSelector(List<CapabilityProvider> providers) {
        if (providers != null) {
            this.providers.addAll(providers);
        }
    }

    /**
     * Returns the provider that recorded the current usable status, or null.
     *
     * <p>It is not enough for a provider to declare the capability in
     * {@link CapabilityProvider#capabilities()}; the registry's last evidence
     * must name it, otherwise a provider could be selected for a contract it
     * never validated.
     */
    public Selection select(String capabilityId, CapabilityRegistry registry,
                            boolean allowDegraded) {
        CapabilityRegistry.Snapshot snapshot = registry.snapshot(capabilityId);
        if (snapshot == null) {
            return new Selection(null, null, "capability not registered");
        }
        boolean usable = snapshot.status == CapabilityStatus.AVAILABLE
                || (allowDegraded && snapshot.status == CapabilityStatus.DEGRADED);
        if (!usable) {
            return new Selection(null, snapshot, "status " + snapshot.status
                    + (snapshot.failureReason.isEmpty() ? "" : ": " + snapshot.failureReason));
        }
        CapabilityProvider named = find(snapshot.provider);
        if (named == null) {
            return new Selection(null, snapshot, "evidence names provider '"
                    + snapshot.provider + "', which is not registered");
        }
        if (!named.type().productionCapable()) {
            return new Selection(null, snapshot,
                    "provider " + named.id() + " is not production-capable");
        }
        if (!named.capabilities().contains(capabilityId)) {
            return new Selection(null, snapshot,
                    "provider " + named.id() + " does not declare " + capabilityId);
        }
        return new Selection(named, snapshot, "selected " + named.id() + " ("
                + named.type().tier() + ", " + snapshot.status + ")");
    }

    private CapabilityProvider find(String id) {
        if (id == null || id.isEmpty()) {
            return null;
        }
        for (CapabilityProvider provider : providers) {
            if (id.equals(provider.id())) {
                return provider;
            }
        }
        return null;
    }
}