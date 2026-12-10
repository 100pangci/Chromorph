// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.capability;

import java.util.List;
import java.util.Map;

/**
 * One way of reaching a host capability.
 *
 * <p>Every provider owns its own artifact/interface binding and its own
 * evidence. It must not contain extension business logic: it answers
 * "what can this host do, through me, right now", and the engine decides what
 * to do with the answer.
 *
 * <p>Lifecycle, in order:
 *
 * <ol>
 *   <li>{@link #discover} — find the artifact or interface without calling it;
 *   <li>{@link #resolve} — establish a callable contract (a descriptor, a
 *       switch number, a target id, a session);
 *   <li>{@link #validate} — exercise the contract under real conditions; only
 *       this step may justify AVAILABLE;
 *   <li>{@link #invoke} — perform a production call;
 *   <li>{@link #invalidate} — the binding stopped matching (artifact update,
 *       session death, host downgrade);
 *   <li>{@link #shutdown} — release resources; no further calls are expected.
 * </ol>
 *
 * <p>A provider records evidence through the supplied registry; the registry
 * refuses an over-claim. A provider that cannot act must record UNSUPPORTED or
 * AMBIGUOUS rather than throw silently.
 */
public interface CapabilityProvider {

    /** Stable provider id, used in evidence and in the compatibility report. */
    String id();

    ProviderType type();

    /** Descriptors this provider is able to supply, with its own coverage notes. */
    List<CapabilityDescriptor> descriptors();

    /** Capability ids this provider declares; disjointness is not required. */
    List<String> capabilities();

    void discover(CapabilityRegistry registry) throws Exception;

    void resolve(CapabilityRegistry registry) throws Exception;

    void validate(CapabilityRegistry registry) throws Exception;

    /**
     * Performs one production call.
     *
     * <p>Callers must have checked that the capability is AVAILABLE (or
     * DEGRADED for a declared subset). The provider re-checks its own binding;
     * a call is never attempted on a stale handle.
     */
    Map<String, Object> invoke(CapabilityRequest request) throws ProviderException;

    void invalidate(CapabilityRegistry registry, String reason);

    void shutdown();
}