// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

import org.cem.loader.annotations.NonNull;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Structured result of probing the host for CEM-relevant capabilities.
 *
 * <p>Every capability is one of four states, which map directly onto the acceptance vocabulary in
 * the project plan:
 *
 * <ul>
 *   <li>{@link State#PRESENT} — class exists <em>and</em> the probe invoked it
 *       successfully (for factories: {@code create()} returned an instance).
 *   <li>{@link State#EXISTS_UNINITIALIZED} — the class exists but the probe
 *       proved it is not wired up (for factories: {@code create()} is the stub
 *       returning null).
 *   <li>{@link State#ABSENT} — not compiled into this host.
 *   <li>{@link State#UNKNOWN} — could not be determined (usually a security-manager block).
 * </ul>
 *
 * <p>A class-presence-only probe reports PRESENT only with a detail that says
 * so; it must never claim a capability was verified when only the symbol was
 * found. See {@code HostProbe.probeClass} vs {@code HostProbe.probeFactory}.
 *
 * <p>"Present in the APK" is never reported as "working"; that distinction is the point of the
 * report.
 */
public final class HostCapabilityReport {

    public enum State {
        PRESENT,
        EXISTS_UNINITIALIZED,
        ABSENT,
        UNKNOWN
    }

    public static final class Capability {
        @NonNull public final String name;
        @NonNull public State state;
        @NonNull public String detail;

        Capability(@NonNull String name, @NonNull State state, @NonNull String detail) {
            this.name = name;
            this.state = state;
            this.detail = detail;
        }
    }

    private final List<Capability> capabilities = new ArrayList<>();
    private final List<String> gaps = new ArrayList<>();

    public void add(String name, State state, String detail) {
        capabilities.add(new Capability(name, state, detail));
    }

    /**
     * Replaces an existing capability entry, used by the late probe pass.
     *
     * <p>The first probe runs at {@code Application.onCreate}, before Chrome attaches its split
     * APKs; classes that live in {@code split_chrome.apk} are unresolvable then. Appending a
     * second entry for the same name would make {@link #has} answer from whichever entry came
     * first, so the stale "absent" verdict would survive. Replacement keeps one verdict per
     * capability: the latest observation wins.
     */
    public void put(String name, State state, String detail) {
        for (int i = 0; i < capabilities.size(); i++) {
            if (capabilities.get(i).name.equals(name)) {
                capabilities.set(i, new Capability(name, state, detail));
                return;
            }
        }
        capabilities.add(new Capability(name, state, detail));
    }

    /** True once any capability has been observed in this process. */
    public boolean isEmpty() {
        return capabilities.isEmpty();
    }

    public void addGap(String name, String reason) {
        gaps.add(name + ": " + reason);
    }

    @NonNull
    public List<Capability> capabilities() {
        return new ArrayList<>(capabilities);
    }

    @NonNull
    public List<String> gaps() {
        return new ArrayList<>(gaps);
    }

    public boolean has(String name) {
        for (Capability c : capabilities) {
            if (c.name.equals(name) && c.state == State.PRESENT) {
                return true;
            }
        }
        return false;
    }

    @NonNull
    public String summary() {
        int present = 0;
        int absent = 0;
        for (Capability c : capabilities) {
            if (c.state == State.PRESENT) {
                present++;
            } else if (c.state == State.ABSENT) {
                absent++;
            }
        }
        return String.format(
                Locale.US,
                "CEM capability report: %d present, %d absent, %d gaps",
                present,
                absent,
                gaps.size());
    }

    /** Multi-line form for logs and the settings UI. */
    @NonNull
    public String describe() {
        StringBuilder sb = new StringBuilder();
        for (Capability c : capabilities) {
            sb.append(c.state).append(' ').append(c.name).append(" — ").append(c.detail).append('\n');
        }
        for (String gap : gaps) {
            sb.append("GAP ").append(gap).append('\n');
        }
        return sb.toString();
    }
}
