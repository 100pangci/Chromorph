// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.capability;

/** One capability the caller needs, and the weakest status that satisfies it. */
public final class CapabilityRequirement {

    public final String capabilityId;
    public final CapabilityStatus minimumStatus;
    public final boolean required;

    public CapabilityRequirement(String capabilityId, CapabilityStatus minimumStatus,
                                 boolean required) {
        if (capabilityId == null || minimumStatus == null) {
            throw new IllegalArgumentException("requirement needs id and status");
        }
        this.capabilityId = capabilityId;
        this.minimumStatus = minimumStatus;
        this.required = required;
    }

    public static CapabilityRequirement required(String id) {
        return new CapabilityRequirement(id, CapabilityStatus.AVAILABLE, true);
    }

    public static CapabilityRequirement optional(String id, CapabilityStatus minimum) {
        return new CapabilityRequirement(id, minimum, false);
    }

    /**
     * True when the observed status proves at least the requested contract.
     * DEGRADED never satisfies an AVAILABLE requirement; a caller that can
     * accept a subset must ask for DEGRADED explicitly.
     */
    public boolean satisfiedBy(CapabilityStatus observed) {
        if (observed == null) {
            return false;
        }
        if (minimumStatus == CapabilityStatus.AVAILABLE) {
            return observed == CapabilityStatus.AVAILABLE;
        }
        if (minimumStatus == CapabilityStatus.DEGRADED) {
            return observed.usableDegraded();
        }
        return observed.rank() >= minimumStatus.rank()
                && !observed.terminalForAttempt();
    }
}