// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later
package org.cem.loader.dnr;

import java.util.HashMap;
import java.util.Map;

/** Matches asynchronous Fetch work to an explicitly regular page and its session. */
final class DnrTargetSessions {
    static final class Lease {
        final String target;
        private String session;
        private boolean ready;

        private Lease(String id) {
            target = id;
        }
    }

    private final Map<String, Lease> targets = new HashMap<>();
    private final Map<String, Lease> sessions = new HashMap<>();

    synchronized Lease reserve(String regular, Map<String, Object> info) {
        Object id = info.get("targetId");
        if (regular == null || regular.isEmpty() || !regular.equals(info.get("browserContextId"))
                || !"page".equals(info.get("type")) || info.containsKey("subtype")
                || !(id instanceof String) || ((String) id).isEmpty()
                || targets.containsKey(id)) return null;
        Lease lease = new Lease((String) id);
        targets.put(lease.target, lease);
        return lease;
    }

    synchronized boolean bind(Lease lease, String session) {
        if (targets.get(lease.target) != lease || lease.session != null ||
                session == null || session.isEmpty() || sessions.containsKey(session)) return false;
        lease.session = session;
        sessions.put(session, lease);
        return true;
    }

    synchronized Lease find(String session) {
        return sessions.get(session);
    }

    synchronized void release(Lease lease) {
        if (lease != null && targets.remove(lease.target, lease) && lease.session != null) {
            sessions.remove(lease.session, lease);
        }
    }

    synchronized void destroyed(String target) {
        release(targets.get(target));
    }

    synchronized int enabled(Lease lease) {
        if (lease.session == null || sessions.get(lease.session) != lease) return 0;
        lease.ready = true;
        int count = 0;
        for (Lease entry : sessions.values()) if (entry.ready) count++;
        return count;
    }

    static boolean cancelsRequest(String action) {
        return "block".equals(action) || "collapse".equals(action);
    }
}
