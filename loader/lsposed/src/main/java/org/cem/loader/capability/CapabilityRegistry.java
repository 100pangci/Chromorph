// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.capability;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Evidence-backed capability state for one host session.
 *
 * <p>The registry is the single place a status changes. Providers call the
 * {@code record*} methods with the evidence they actually obtained; the
 * registry refuses a transition that the evidence does not justify, so no
 * provider can set AVAILABLE after only seeing a class. In particular:
 *
 * <ul>
 *   <li>{@link #recordAvailable} requires a successful validation in the
 *       current cycle, not just a resolution;
 *   <li>{@link #recordDegraded} must name the covered subset;
 *   <li>an UNSUPPORTED/AMBIGUOUS/INVALIDATED capability cannot jump back to
 *       VERIFIED; it must be rediscovered first.
 * </ul>
 *
 * <p>All methods are synchronized. The number of capabilities is small
 * (tens), and a provider may resolve on a background thread while the UI
 * thread reads a report.
 */
public final class CapabilityRegistry {

    /** Time source, injectable so evidence timestamps are testable. */
    public interface Clock {
        long nowMs();
    }

    /** Immutable view of one capability for reports and IPC negotiation. */
    public static final class Snapshot {
        public final CapabilityDescriptor descriptor;
        public final CapabilityStatus status;
        public final String provider;
        public final String failureReason;
        public final String coverage;
        public final int evidenceCount;
        public final long updatedAtMs;

        Snapshot(CapabilityDescriptor descriptor, CapabilityStatus status, String provider,
                 String failureReason, String coverage, int evidenceCount, long updatedAtMs) {
            this.descriptor = descriptor;
            this.status = status;
            this.provider = provider;
            this.failureReason = failureReason == null ? "" : failureReason;
            this.coverage = coverage == null ? descriptor.coverage() : coverage;
            this.evidenceCount = evidenceCount;
            this.updatedAtMs = updatedAtMs;
        }
    }

    private final Clock clock;
    private final Map<String, CapabilityDescriptor> descriptors = new LinkedHashMap<>();
    private final Map<String, Entry> entries = new LinkedHashMap<>();

    public CapabilityRegistry(Clock clock) {
        this.clock = clock == null ? new Clock() {
            @Override
            public long nowMs() {
                return System.currentTimeMillis();
            }
        } : clock;
    }

    private static final class Entry {
        final String id;
        CapabilityStatus status = CapabilityStatus.UNKNOWN;
        String provider = "";
        String failureReason = "";
        String coverage = "";
        boolean validatedThisCycle;
        final List<CapabilityEvidence> evidence = new ArrayList<>();
        long updatedAtMs;

        Entry(String id) {
            this.id = id;
        }
    }

    /** Registers the contract for one capability. Re-registering the same id is refused. */
    public synchronized void register(CapabilityDescriptor descriptor) {
        if (descriptor == null) {
            throw new IllegalArgumentException("descriptor is null");
        }
        if (descriptors.containsKey(descriptor.id())) {
            throw new IllegalStateException("capability already registered: " + descriptor.id());
        }
        descriptors.put(descriptor.id(), descriptor);
        Entry entry = new Entry(descriptor.id());
        entry.coverage = descriptor.coverage();
        entry.updatedAtMs = clock.nowMs();
        entries.put(descriptor.id(), entry);
    }

    public synchronized CapabilityDescriptor descriptor(String id) {
        return descriptors.get(id);
    }

    public synchronized CapabilityStatus status(String id) {
        Entry e = entries.get(id);
        return e == null ? CapabilityStatus.UNKNOWN : e.status;
    }

    public synchronized Snapshot snapshot(String id) {
        CapabilityDescriptor d = descriptors.get(id);
        if (d == null) {
            return null;
        }
        Entry e = entries.get(id);
        return new Snapshot(d, e.status, e.provider, e.failureReason, e.coverage,
                e.evidence.size(), e.updatedAtMs);
    }

    /** All registered capabilities in registration order. */
    public synchronized List<Snapshot> snapshots() {
        List<Snapshot> out = new ArrayList<>();
        for (String id : descriptors.keySet()) {
            out.add(snapshot(id));
        }
        return out;
    }

    public synchronized List<CapabilityEvidence> evidence(String id) {
        Entry e = entries.get(id);
        if (e == null) {
            return new ArrayList<>();
        }
        return Collections.unmodifiableList(new ArrayList<>(e.evidence));
    }

    // ------------------------------------------------------------------
    // Recorded evidence
    // ------------------------------------------------------------------

    public synchronized void recordDiscovered(String id, String provider, String detail,
                                              Map<String, String> facts) {
        Entry e = require(id);
        if (e.status != CapabilityStatus.UNKNOWN
                && !e.status.canAdvanceTo(CapabilityStatus.DISCOVERED)) {
            // A provider may rediscover an already-resolved capability (for
            // example after an app relaunch). Keep the stronger state rather
            // than regressing it; append the evidence either way.
            if (e.status.rank() >= CapabilityStatus.DISCOVERED.rank()) {
                // Keep the stronger state AND the provider that earned it.
                // A later provider's discovery alone must not become the
                // selected provider for an AVAILABLE contract.
                append(e, CapabilityEvidence.Kind.DISCOVERY, provider, detail, facts);
                e.updatedAtMs = clock.nowMs();
                return;
            }
            throw new IllegalStateException("cannot DISCOVER from " + e.status);
        }
        e.status = CapabilityStatus.DISCOVERED;
        e.provider = provider;
        e.failureReason = "";
        e.validatedThisCycle = false;
        append(e, CapabilityEvidence.Kind.DISCOVERY, provider, detail, facts);
        e.updatedAtMs = clock.nowMs();
    }

    public synchronized void recordResolved(String id, String provider, String detail,
                                            Map<String, String> facts) {
        Entry e = require(id);
        if (e.status.rank() >= CapabilityStatus.VERIFIED.rank()
                && !e.status.terminalForAttempt()) {
            // A second provider resolving a capability that is already
            // verified is evidence, not a downgrade. The provider that
            // validated the usable contract stays selected.
            append(e, CapabilityEvidence.Kind.RESOLUTION, provider, detail, facts);
            e.updatedAtMs = clock.nowMs();
            return;
        }
        transition(e, CapabilityStatus.RESOLVED);
        e.provider = provider;
        e.failureReason = "";
        e.validatedThisCycle = false;
        append(e, CapabilityEvidence.Kind.RESOLUTION, provider, detail, facts);
        e.updatedAtMs = clock.nowMs();
    }

    public synchronized void recordValidated(String id, String provider, String detail,
                                            Map<String, String> facts) {
        Entry e = require(id);
        if (e.status != CapabilityStatus.AVAILABLE) {
            transition(e, CapabilityStatus.VERIFIED);
        }
        e.validatedThisCycle = true;
        e.provider = provider;
        e.failureReason = "";
        append(e, CapabilityEvidence.Kind.VALIDATION, provider, detail, facts);
        e.updatedAtMs = clock.nowMs();
    }

    public synchronized void recordAvailable(String id, String provider, String detail,
                                             Map<String, String> facts) {
        Entry e = require(id);
        if (!e.validatedThisCycle) {
            throw new IllegalStateException("AVAILABLE requires a successful validation; "
                    + id + " is " + e.status);
        }
        transition(e, CapabilityStatus.AVAILABLE);
        e.provider = provider;
        e.failureReason = "";
        e.coverage = descriptors.get(id).coverage();
        append(e, CapabilityEvidence.Kind.VALIDATION, provider, detail, facts);
        e.updatedAtMs = clock.nowMs();
    }

    public synchronized void recordDegraded(String id, String provider, String coveredSubset,
                                            String reason, Map<String, String> facts) {
        Entry e = require(id);
        transition(e, CapabilityStatus.DEGRADED);
        e.provider = provider;
        e.coverage = coveredSubset == null || coveredSubset.isEmpty()
                ? "declared subset" : coveredSubset;
        append(e, CapabilityEvidence.Kind.FAILURE, provider,
                reason == null ? "degraded" : reason, facts);
        e.updatedAtMs = clock.nowMs();
    }

    public synchronized void recordInvocationFailure(String id, String provider, String reason,
                                                     Map<String, String> facts) {
        Entry e = require(id);
        // A failed real invocation proves the capability is not fully usable.
        // Keep the strongest verified evidence in the report, but do not keep
        // claiming AVAILABLE.
        if (e.status == CapabilityStatus.UNKNOWN) {
            transition(e, CapabilityStatus.DISCOVERED);
        }
        if (e.status == CapabilityStatus.DISCOVERED) {
            transition(e, CapabilityStatus.RESOLVED);
        }
        transition(e, CapabilityStatus.DEGRADED);
        e.coverage = "last invocation failed; contract not fully covered";
        e.failureReason = reason == null ? "invocation failed" : reason;
        e.validatedThisCycle = false;
        append(e, CapabilityEvidence.Kind.FAILURE, provider,
                reason == null ? "invocation failed" : reason, facts);
        e.updatedAtMs = clock.nowMs();
    }

    public synchronized void recordUnsupported(String id, String provider, String reason,
                                               Map<String, String> facts) {
        Entry e = require(id);
        transition(e, CapabilityStatus.UNSUPPORTED);
        e.provider = provider;
        e.failureReason = reason == null ? "unsupported" : reason;
        e.validatedThisCycle = false;
        append(e, CapabilityEvidence.Kind.FAILURE, provider,
                reason == null ? "unsupported" : reason, facts);
        e.updatedAtMs = clock.nowMs();
    }

    public synchronized void recordAmbiguous(String id, String provider, String reason,
                                             Map<String, String> facts) {
        Entry e = require(id);
        transition(e, CapabilityStatus.AMBIGUOUS);
        e.provider = provider;
        e.failureReason = reason == null ? "ambiguous" : reason;
        e.validatedThisCycle = false;
        append(e, CapabilityEvidence.Kind.FAILURE, provider,
                reason == null ? "ambiguous" : reason, facts);
        e.updatedAtMs = clock.nowMs();
    }

    /**
     * Invalidates every capability that a provider previously contributed to.
     * Used when the host artifact, the session or the provider's interface
     * source changes; the next cycle must rediscover.
     */
    public synchronized void invalidateProvider(String provider, String reason) {
        for (Entry e : entries.values()) {
            // Only a previously established binding can become invalid. A
            // terminal status (UNSUPPORTED / AMBIGUOUS / INVALIDATED) has no
            // binding to lose, and the state machine refuses the transition;
            // skipping those keeps disconnect handling from throwing inside a
            // death callback, which would take the browser down.
            if (provider.equals(e.provider) && e.status != CapabilityStatus.INVALIDATED
                    && e.status != CapabilityStatus.UNKNOWN
                    && e.status.canAdvanceTo(CapabilityStatus.INVALIDATED)) {
                transition(e, CapabilityStatus.INVALIDATED);
                e.failureReason = reason == null ? "invalidated" : reason;
                e.validatedThisCycle = false;
                append(e, CapabilityEvidence.Kind.INVALIDATION, provider,
                        reason == null ? "invalidated" : reason,
                        Collections.<String, String>emptyMap());
                e.updatedAtMs = clock.nowMs();
            }
        }
    }

    /** Invalidates every non-UNKNOWN capability, e.g. on host identity change. */
    public synchronized void invalidateAll(String reason) {
        for (Entry e : entries.values()) {
            if (e.status != CapabilityStatus.UNKNOWN
                    && e.status != CapabilityStatus.INVALIDATED) {
                transition(e, CapabilityStatus.INVALIDATED);
                e.failureReason = reason == null ? "invalidated" : reason;
                e.validatedThisCycle = false;
                append(e, CapabilityEvidence.Kind.INVALIDATION, e.provider,
                        reason == null ? "invalidated" : reason,
                        Collections.<String, String>emptyMap());
                e.updatedAtMs = clock.nowMs();
            }
        }
    }

    private Entry require(String id) {
        Entry e = entries.get(id);
        if (e == null) {
            throw new IllegalArgumentException("capability not registered: " + id);
        }
        return e;
    }

    private void transition(Entry e, CapabilityStatus next) {
        if (!e.status.canAdvanceTo(next)) {
            throw new IllegalStateException("illegal capability transition "
                    + e.status + " -> " + next + " for " + e.id);
        }
        e.status = next;
    }

    private void append(Entry e, CapabilityEvidence.Kind kind, String provider,
                        String detail, Map<String, String> facts) {
        e.evidence.add(new CapabilityEvidence(kind,
                provider == null ? "" : provider, clock.nowMs(),
                detail == null ? "" : detail,
                facts == null ? Collections.<String, String>emptyMap() : facts));
    }
}