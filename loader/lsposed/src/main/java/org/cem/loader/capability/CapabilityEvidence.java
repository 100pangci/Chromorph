// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.capability;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One observation recorded against a capability.
 *
 * <p>Evidence is append-only. The newest evidence decides the current status;
 * older evidence stays in the report so a degraded or invalidated capability
 * can be explained after the fact instead of merely asserted.
 *
 * <p>Facts are deliberately string-valued: they cross the IPC/report boundary
 * as machine-readable JSON, and a provider that wants to publish a version,
 * digest, switch number or latency puts it here rather than in prose.
 */
public final class CapabilityEvidence {

    public enum Kind {
        DISCOVERY,
        RESOLUTION,
        VALIDATION,
        INVOCATION,
        FAILURE,
        INVALIDATION
    }

    public final Kind kind;
    public final String provider;
    public final long timestampMs;
    public final String detail;
    public final Map<String, String> facts;

    public CapabilityEvidence(Kind kind, String provider, long timestampMs,
                              String detail, Map<String, String> facts) {
        this.kind = kind;
        this.provider = provider;
        this.timestampMs = timestampMs;
        this.detail = detail == null ? "" : detail;
        this.facts = Collections.unmodifiableMap(new LinkedHashMap<>(facts));
    }

    public String fact(String key) {
        return facts.get(key);
    }

    /** Multi-line human-readable form for logcat and the compatibility report. */
    public String describe() {
        StringBuilder sb = new StringBuilder();
        sb.append(kind).append(" by ").append(provider)
                .append(": ").append(detail);
        for (Map.Entry<String, String> e : facts.entrySet()) {
            sb.append(" [").append(e.getKey()).append('=').append(e.getValue()).append(']');
        }
        return sb.toString();
    }

    @Override
    public String toString() {
        return describe();
    }
}