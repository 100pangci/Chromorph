// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.capability;

import org.cem.loader.ipc.Json;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One attachment of the official Chrome host to the independent engine.
 *
 * <p>A session is valid only for the exact host identity and engine build it
 * was negotiated with. Chrome updating, the engine restarting, a split APK
 * changing or the process being replaced all invalidate it; the next session
 * starts at generation 0 and the engine must resynchronise full host state.
 *
 * <p>The generation is attached to every host object id and event. A late
 * event from a previous generation must be rejected by the receiver rather
 * than mapped onto a reused numeric tab id.
 */
public final class HostSession {

    public enum State {
        CREATED,
        HANDSHAKING,
        ACTIVE,
        DEGRADED,
        INVALIDATED,
        CLOSED
    }

    private final String sessionId;
    private final HostIdentity identity;
    private final String engineBuildId;
    private final int protocolVersion;
    private final long createdAtMs;
    private final AtomicLong generation = new AtomicLong();
    private volatile State state = State.CREATED;
    private volatile String reason = "";

    public HostSession(HostIdentity identity, String engineBuildId, int protocolVersion) {
        if (identity == null || engineBuildId == null || engineBuildId.isEmpty()) {
            throw new IllegalArgumentException("session needs identity and engine build id");
        }
        this.sessionId = UUID.randomUUID().toString();
        this.identity = identity;
        this.engineBuildId = engineBuildId;
        this.protocolVersion = protocolVersion;
        this.createdAtMs = System.currentTimeMillis();
    }

    /** Restores a session after a transport reconnect, preserving its id. */
    public HostSession(String sessionId, HostIdentity identity, String engineBuildId,
                       int protocolVersion, long generationValue) {
        if (sessionId == null || sessionId.isEmpty()) {
            throw new IllegalArgumentException("session id is empty");
        }
        this.sessionId = sessionId;
        this.identity = identity;
        this.engineBuildId = engineBuildId;
        this.protocolVersion = protocolVersion;
        this.createdAtMs = System.currentTimeMillis();
        this.generation.set(generationValue);
    }

    public String sessionId() { return sessionId; }
    public HostIdentity identity() { return identity; }
    public String engineBuildId() { return engineBuildId; }
    public int protocolVersion() { return protocolVersion; }
    public long createdAtMs() { return createdAtMs; }
    public long generation() { return generation.get(); }
    public State state() { return state; }
    public String reason() { return reason; }

    /** A fresh engine may reuse a generation value after process death. */
    public synchronized boolean owns(String id, long peerGeneration, HostIdentity host) {
        return state == State.ACTIVE && sessionId.equals(id)
                && generation.get() == peerGeneration && identity.matches(host);
    }

    /** True when the engine/host pair still describes this same artifact + build. */
    public boolean compatibleWith(HostIdentity otherIdentity, String otherEngineBuildId,
                                  int otherProtocolVersion) {
        return state != State.INVALIDATED && state != State.CLOSED
                && identity.matches(otherIdentity)
                && engineBuildId.equals(otherEngineBuildId)
                && protocolVersion == otherProtocolVersion;
    }

    public synchronized void beginHandshake() {
        requireState(State.CREATED);
        state = State.HANDSHAKING;
    }

    public synchronized void activate() {
        requireState(State.HANDSHAKING);
        state = State.ACTIVE;
    }

    public synchronized void degrade(String why) {
        if (state == State.INVALIDATED || state == State.CLOSED) {
            return;
        }
        state = State.DEGRADED;
        reason = why == null ? "degraded" : why;
    }

    /** Invalidates the session and returns the next generation for resync. */
    public synchronized long invalidate(String why) {
        if (state != State.CLOSED) {
            state = State.INVALIDATED;
            reason = why == null ? "invalidated" : why;
        }
        return generation.incrementAndGet();
    }

    public synchronized void close(String why) {
        state = State.CLOSED;
        reason = why == null ? "" : why;
    }

    private void requireState(State expected) {
        if (state != expected) {
            throw new IllegalStateException("session is " + state + ", expected " + expected);
        }
    }

    public Map<String, Object> toJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("session_id", sessionId);
        m.put("state", state.name());
        m.put("generation", Long.valueOf(generation.get()));
        m.put("engine_build_id", engineBuildId);
        m.put("protocol_version", Long.valueOf(protocolVersion));
        if (!reason.isEmpty()) {
            m.put("reason", reason);
        }
        return m;
    }

    public String toJsonString() {
        return Json.write(toJson());
    }

    @Override
    public String toString() {
        return "HostSession{" + sessionId + " " + state + " gen=" + generation.get()
                + " engine=" + engineBuildId + "}";
    }
}
