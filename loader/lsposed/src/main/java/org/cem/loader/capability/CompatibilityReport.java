// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.capability;

import org.cem.loader.ipc.Json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Machine-readable answer to "what works on this host, through which provider,
 * and what does not".
 *
 * <p>The report is built from registry snapshots, never from provider
 * declarations. It is the artifact the build/CI side diffs between Chrome
 * releases: a capability that moves from AVAILABLE to UNSUPPORTED is a real
 * regression, while one that stays DISCOVERED was never a working contract to
 * begin with.
 */
public final class CompatibilityReport {

    public static final class Row {
        public final String capabilityId;
        public final boolean required;
        public final CapabilityStatus requiredStatus;
        public final CapabilityStatus observedStatus;
        public final String provider;
        public final String failureReason;
        public final String coverage;
        public final boolean satisfied;

        Row(String capabilityId, boolean required, CapabilityStatus requiredStatus,
            CapabilityStatus observedStatus, String provider, String failureReason,
            String coverage, boolean satisfied) {
            this.capabilityId = capabilityId;
            this.required = required;
            this.requiredStatus = requiredStatus;
            this.observedStatus = observedStatus;
            this.provider = provider == null ? "" : provider;
            this.failureReason = failureReason == null ? "" : failureReason;
            this.coverage = coverage == null ? "" : coverage;
            this.satisfied = satisfied;
        }
    }

    private final HostIdentity identity;
    private final HostSession session;
    private final String engineBuildId;
    private final int protocolVersion;
    private final List<Row> rows;
    private final List<CapabilityRegistry.Snapshot> capabilities;
    private final List<String> notes;

    CompatibilityReport(HostIdentity identity, HostSession session, String engineBuildId,
                        int protocolVersion, List<Row> rows,
                        List<CapabilityRegistry.Snapshot> capabilities, List<String> notes) {
        this.identity = identity;
        this.session = session;
        this.engineBuildId = engineBuildId;
        this.protocolVersion = protocolVersion;
        this.rows = new ArrayList<>(rows);
        this.capabilities = new ArrayList<>(capabilities);
        this.notes = new ArrayList<>(notes);
    }

    public HostIdentity identity() { return identity; }
    public HostSession session() { return session; }
    public String engineBuildId() { return engineBuildId; }
    public int protocolVersion() { return protocolVersion; }
    public List<Row> rows() { return new ArrayList<>(rows); }
    public List<CapabilityRegistry.Snapshot> capabilities() { return new ArrayList<>(capabilities); }
    public List<String> notes() { return new ArrayList<>(notes); }

    /** True when every required row is satisfied. */
    public boolean ok() {
        for (Row row : rows) {
            if (row.required && !row.satisfied) {
                return false;
            }
        }
        return true;
    }

    public List<Row> unsatisfiedRequired() {
        List<Row> out = new ArrayList<>();
        for (Row row : rows) {
            if (row.required && !row.satisfied) {
                out.add(row);
            }
        }
        return out;
    }

    public List<Row> unsatisfiedOptional() {
        List<Row> out = new ArrayList<>();
        for (Row row : rows) {
            if (!row.required && !row.satisfied) {
                out.add(row);
            }
        }
        return out;
    }

    /** JSON form for IPC capability negotiation and CI diffs. */
    public String toJson() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("schema", 1);
        root.put("protocol_version", protocolVersion);
        root.put("engine_build_id", engineBuildId);
        root.put("host", identity == null ? null : identity.toJson());
        root.put("session", session == null ? null : session.toJson());
        root.put("ok", Boolean.valueOf(ok()));

        List<Object> rowList = new ArrayList<>();
        for (Row row : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("capability", row.capabilityId);
            m.put("required", Boolean.valueOf(row.required));
            m.put("minimum_status", row.requiredStatus.name());
            m.put("observed_status", row.observedStatus.name());
            m.put("provider", row.provider);
            m.put("satisfied", Boolean.valueOf(row.satisfied));
            m.put("coverage", row.coverage);
            m.put("failure", row.failureReason);
            rowList.add(m);
        }
        root.put("requirements", rowList);

        List<Object> caps = new ArrayList<>();
        for (CapabilityRegistry.Snapshot snapshot : capabilities) {
            caps.add(capabilityJson(snapshot));
        }
        root.put("capabilities", caps);
        root.put("notes", new ArrayList<Object>(notes));
        return Json.write(root);
    }

    static Map<String, Object> capabilityJson(CapabilityRegistry.Snapshot s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", s.descriptor.id());
        m.put("contract", s.descriptor.contract());
        m.put("status", s.status.name());
        m.put("provider", s.provider);
        m.put("provider_type", s.descriptor.primaryProviderType().name());
        m.put("tier", s.descriptor.primaryProviderType().tier());
        m.put("source", s.descriptor.interfaceSource());
        m.put("thread", s.descriptor.threadRequirement());
        m.put("permission", s.descriptor.permissionRequirement());
        m.put("lifecycle", s.descriptor.lifecycleRequirement());
        m.put("coverage", s.coverage);
        m.put("failure", s.failureReason);
        m.put("evidence_count", Long.valueOf(s.evidenceCount));
        m.put("updated_at_ms", Long.valueOf(s.updatedAtMs));
        return m;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        sb.append("compatibility: ").append(ok() ? "OK" : "INCOMPLETE")
                .append(" (").append(rows.size()).append(" requirements, ")
                .append(unsatisfiedRequired().size()).append(" unsatisfied required)\n");
        for (Row row : rows) {
            sb.append(row.satisfied ? "  OK   " : "  GAP  ")
                    .append(row.capabilityId).append(" -> ").append(row.observedStatus)
                    .append(" via ").append(row.provider.isEmpty() ? "(none)" : row.provider);
            if (!row.failureReason.isEmpty()) {
                sb.append(" — ").append(row.failureReason);
            }
            sb.append('\n');
        }
        return sb.toString();
    }
}