// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.capability;

/**
 * How a capability reaches the host.
 *
 * <p>The enum is the T1-T5 vocabulary from the plan, but it is only a
 * provenance label. Selection is decided by measured availability and
 * coverage, not by the number: a T3 provider that was validated against the
 * running host outranks a T1 provider whose session cannot be established.
 */
public enum ProviderType {
    /** Structured host protocol, primarily CDP over an authorized local session. */
    CDP("T1", 90),
    /** JNI Zero multiplex surface resolved from the installed bytecode. */
    JNI_ZERO("T2", 95),
    /** DEX/Java metadata and real call chains through the VM. */
    DEX_JAVA("T3", 80),
    /** Build-ID-matched debug data; offline analysis only. */
    DWARF("T4", 20),
    /** Structural/signature candidate discovery; offline analysis only. */
    SIGNATURE("T5", 10),
    /** Capability implemented inside the extension engine itself. */
    ENGINE("engine", 100),
    /** Test-only provider; never selected for production invocation. */
    TEST("test", 0);

    private final String tier;
    private final int qualityScore;

    ProviderType(String tier, int qualityScore) {
        this.tier = tier;
        this.qualityScore = qualityScore;
    }

    public String tier() {
        return tier;
    }

    /**
     * Prior quality score used only as a tie-break between two providers whose
     * measured status is equal. It is never used to promote an unvalidated
     * provider over a validated one.
     */
    public int qualityScore() {
        return qualityScore;
    }

    /** True when the provider may be used to make a production call. */
    public boolean productionCapable() {
        return this != SIGNATURE && this != DWARF && this != TEST;
    }
}