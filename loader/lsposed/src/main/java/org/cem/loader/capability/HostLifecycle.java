// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.capability;

import java.util.ArrayList;
import java.util.List;

/**
 * Lifecycle of one host attachment, from identification to teardown.
 *
 * <p>READY means "host identity confirmed, capabilities resolved, IPC session
 * active". It does not mean any extension capability is available; that is
 * what the compatibility report answers. DEGRADED is entered when a required
 * capability disappears at runtime, and is recoverable through RECONNECTING.
 */
public final class HostLifecycle {

    public enum State {
        IDLE,
        IDENTIFYING,
        RESOLVING,
        CONNECTING,
        HANDSHAKING,
        READY,
        DEGRADED,
        RECONNECTING,
        INVALIDATED,
        CLOSED
    }

    public interface Listener {
        void onStateChanged(State from, State to, String reason);
    }

    private State state = State.IDLE;
    private String reason = "";
    private final List<Listener> listeners = new ArrayList<>();

    public synchronized State state() {
        return state;
    }

    public synchronized String reason() {
        return reason;
    }

    public synchronized void addListener(Listener listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    public synchronized boolean transitionTo(State next, String why) {
        if (!allowed(state, next)) {
            throw new IllegalStateException("illegal lifecycle transition "
                    + state + " -> " + next);
        }
        State from = state;
        state = next;
        reason = why == null ? "" : why;
        for (Listener listener : new ArrayList<>(listeners)) {
            listener.onStateChanged(from, next, reason);
        }
        return from != next;
    }

    private static boolean allowed(State from, State to) {
        if (from == to) {
            return true;
        }
        switch (from) {
            case IDLE:
                return to == State.IDENTIFYING || to == State.CLOSED;
            case IDENTIFYING:
                return to == State.RESOLVING || to == State.INVALIDATED
                        || to == State.CLOSED;
            case RESOLVING:
                return to == State.CONNECTING || to == State.DEGRADED
                        || to == State.INVALIDATED || to == State.CLOSED;
            case CONNECTING:
                return to == State.HANDSHAKING || to == State.RECONNECTING
                        || to == State.INVALIDATED || to == State.CLOSED;
            case HANDSHAKING:
                return to == State.READY || to == State.RECONNECTING
                        || to == State.INVALIDATED || to == State.CLOSED
                        || to == State.DEGRADED;
            case READY:
                return to == State.DEGRADED || to == State.RECONNECTING
                        || to == State.INVALIDATED || to == State.CLOSED;
            case DEGRADED:
                return to == State.READY || to == State.RECONNECTING
                        || to == State.INVALIDATED || to == State.CLOSED;
            case RECONNECTING:
                return to == State.HANDSHAKING || to == State.IDENTIFYING
                        || to == State.INVALIDATED || to == State.CLOSED;
            case INVALIDATED:
                return to == State.IDENTIFYING || to == State.CLOSED;
            case CLOSED:
                return false;
            default:
                return false;
        }
    }
}