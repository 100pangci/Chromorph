// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.capability;

/**
 * Evidence-graded state of one host capability.
 *
 * <p>The ladder exists to keep "the class exists" from being reported as "the
 * capability works". Each rung is reached only by a provider that supplies the
 * matching evidence kind, and {@link CapabilityRegistry} enforces the legal
 * transitions instead of trusting a provider's claim:
 *
 * <pre>
 *   UNKNOWN -> DISCOVERED -> RESOLVED -> VERIFIED -> AVAILABLE
 *                  |            |          |           |
 *                  +------------+----------+-----------+-> UNSUPPORTED
 *                  +------------+----------+-----------+-> AMBIGUOUS
 *   any verified rung -------------------------------------> INVALIDATED
 *   AVAILABLE -> DEGRADED (partial coverage at call time)
 *   DEGRADED  -> AVAILABLE (a later validation exercised the full contract)
 * </pre>
 *
 * <p>UNSUPPORTED and AMBIGUOUS are terminal for one resolution attempt; a new
 * observation cycle starts again at DISCOVERED. INVALIDATED is the same: it
 * records that the artifact/interface binding stopped matching, and the next
 * cycle must rediscover rather than reuse the stale verdict.
 */
public enum CapabilityStatus {
    UNKNOWN(0, "no observation yet"),
    DISCOVERED(1, "artifact or interface was seen, contract not established"),
    RESOLVED(2, "a callable contract was resolved, not yet exercised"),
    VERIFIED(3, "the contract was exercised under real runtime conditions"),
    AVAILABLE(4, "the capability is usable and last validation succeeded"),
    DEGRADED(5, "usable only for a declared subset of the contract"),
    UNSUPPORTED(6, "the host does not provide this capability"),
    AMBIGUOUS(7, "candidate evidence is insufficient to choose a binding"),
    INVALIDATED(8, "the previous binding no longer matches the host artifact");

    private final int rank;
    private final String description;

    CapabilityStatus(int rank, String description) {
        this.rank = rank;
        this.description = description;
    }

    /** Monotonic evidence rank; DEGRADED sorts below AVAILABLE on purpose. */
    public int rank() {
        return rank;
    }

    public String description() {
        return description;
    }

    /** True when a caller may invoke the capability without a fallback. */
    public boolean usable() {
        return this == AVAILABLE;
    }

    /** True when a caller may invoke with a declared reduced contract. */
    public boolean usableDegraded() {
        return this == AVAILABLE || this == DEGRADED;
    }

    /** True when the capability was observed but cannot be used. */
    public boolean terminalForAttempt() {
        return this == UNSUPPORTED || this == AMBIGUOUS || this == INVALIDATED;
    }

    /**
     * Legal evidence transition. The registry rejects others so a provider
     * cannot jump from DISCOVERED to AVAILABLE.
     */
    public boolean canAdvanceTo(CapabilityStatus next) {
        if (next == this) {
            return true;
        }
        switch (this) {
            case UNKNOWN:
                return next == DISCOVERED || next == UNSUPPORTED
                        || next == AMBIGUOUS || next == INVALIDATED;
            case DISCOVERED:
                return next == RESOLVED || next == UNSUPPORTED
                        || next == AMBIGUOUS || next == INVALIDATED;
            case RESOLVED:
                return next == VERIFIED || next == DEGRADED
                        || next == UNSUPPORTED || next == AMBIGUOUS
                        || next == INVALIDATED;
            case VERIFIED:
                return next == AVAILABLE || next == DEGRADED
                        || next == UNSUPPORTED || next == AMBIGUOUS
                        || next == INVALIDATED;
            case AVAILABLE:
                return next == DEGRADED || next == AVAILABLE
                        || next == UNSUPPORTED || next == AMBIGUOUS
                        || next == INVALIDATED;
            case DEGRADED:
                // A full re-validation may promote a partial contract.
                return next == VERIFIED || next == DEGRADED || next == AVAILABLE
                        || next == UNSUPPORTED || next == AMBIGUOUS
                        || next == INVALIDATED;
            case UNSUPPORTED:
            case AMBIGUOUS:
            case INVALIDATED:
                // A new observation cycle, after the artifact or the
                // interface changed, may rediscover the capability.
                return next == DISCOVERED;
            default:
                return false;
        }
    }
}