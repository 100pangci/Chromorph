// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later
package org.cem.loader.host;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** One ordered native file list, scoped to one execution world. */
final class ContentScriptPlan {
    static final int START = 0, END = 1, IDLE = 2;
    final boolean main, user, messaging, programmatic, restored;
    final String csp;
    private final int[] stages;
    private int next;

    ContentScriptPlan(Map<String, Object> plan) throws IOException {
        main = "MAIN".equals(plan.get("world"));
        user = "USER_SCRIPT".equals(plan.get("world"));
        if (user) {
            if (!(plan.get("messaging") instanceof Boolean) ||
                    !(plan.get("csp") instanceof String)) throw new IOException("missing user policy");
            messaging = Boolean.TRUE.equals(plan.get("messaging"));
            csp = (String) plan.get("csp");
            if (csp.length() > 4096 || !csp.matches("[ -~]+") || csp.trim().isEmpty() ||
                    csp.toLowerCase(java.util.Locale.ROOT).contains("'self'")) {
                throw new IOException("unsafe user policy");
            }
        } else {
            if ((!main && !"ISOLATED".equals(plan.get("world"))) ||
                    plan.containsKey("csp") || plan.containsKey("messaging")) {
                throw new IOException("invalid world policy");
            }
            csp = null;
            messaging = !main;
        }
        if (!messaging && plan.containsKey("tabPorts")) throw new IOException("unexpected ports");
        programmatic = Boolean.TRUE.equals(plan.get("programmatic"));
        if (plan.containsKey("programmatic") && (!programmatic || user || main
                || !Boolean.TRUE.equals(plan.get("tabPorts")))) {
            throw new IOException("invalid scripting endpoint");
        }
        Object raw = plan.get("stages");
        if (!(raw instanceof List)) throw new IOException("missing script phases");
        List<?> values = (List<?>) raw;
        restored = Boolean.TRUE.equals(plan.get("restored"));
        if (plan.containsKey("restored") && (!restored || main || user || !values.isEmpty()
                || !Boolean.TRUE.equals(plan.get("tabPorts")))) throw new IOException("invalid activation");
        if ((values.isEmpty() && !programmatic && !restored) || values.size() > 32) {
            throw new IOException("invalid phase count");
        }
        stages = new int[values.size()];
        for (int i = 0; i < stages.length; ++i) {
            Object value = values.get(i);
            if (!(value instanceof Integer || value instanceof Long)) throw new IOException();
            long stage = ((Number) value).longValue();
            if (stage < START || stage > IDLE || (i > 0 && stage < stages[i - 1])) {
                throw new IOException("out of order script phase");
            }
            stages[i] = (int) stage;
        }
    }

    // Unknown optional CDP parameters can be silently ignored. Only a typed
    // deserialization failure for this exact field proves host support.
    static boolean recognizesPolicy(String error) {
        return error != null && error.contains("\"code\":-32602") &&
                error.contains("params.contentSecurityPolicy - BINDINGS: string value expected");
    }

    void checkSize(int count) throws IOException {
        if (count != stages.length) throw new IOException("incomplete script plan");
    }

    int position() { return next; }
    boolean done() { return next == stages.length; }
    int phase() { return done() ? -1 : stages[next]; }

    void claim(int stage, Object acknowledged) throws IOException {
        if (done() || phase() != stage ||
                !(acknowledged instanceof Long || acknowledged instanceof Integer) ||
                ((Number) acknowledged).longValue() != stage) throw new IOException("phase mismatch");
        while (!done() && phase() == stage) ++next;
    }

    /** Transport pacing only. A frame request collected from JS is sent on
     * the next exchange. Do not sleep as an idle document immediately after
     * submitting it, even if the worker has not produced a reply yet. */
    static final class ExchangePacer {
        private boolean expedited;
        private boolean traffic, queued;

        void observe(boolean sent, boolean received, boolean pending) {
            traffic |= sent || received || pending;
            queued |= pending;
        }

        int nextDelayMillis() {
            // At most one immediate follow-up, even for an extension that
            // produces a new batch on every turn. Retain the idle interval.
            expedited = queued && !expedited;
            int delay = expedited ? 0 : traffic ? 45 : 300;
            traffic = queued = false;
            return delay;
        }
    }

    // A shared rolling budget allows a burst of claims at document start
    // and leaves space in the peer's control window for other operations.
    static final class ExchangeBudget {
        private final long[] available = new long[76];
        private int next;

        synchronized long acquire(long now) {
            if (available[next] > now) return available[next] - now;
            available[next] = now + 1000;
            next = (next + 1) % available.length;
            return 0;
        }
    }

    /** One document. An observed element may wake a pending check,
     * but never grant access or transfer a callback to the next document. */
    static final class Element {
        private volatile boolean present;
        private final List<Runnable> waiting = new ArrayList<>();

        boolean present() { return present; }

        synchronized boolean arm(Runnable wake) {
            if (present) return false;
            waiting.add(wake);
            return true;
        }

        synchronized boolean remove(Runnable wake) {
            return waiting.remove(wake);
        }

        void observe() {
            List<Runnable> resume;
            synchronized (this) {
                if (present) return;
                present = true;
                resume = new ArrayList<>(waiting);
                waiting.clear();
            }
            for (Runnable wake : resume) wake.run();
        }
    }

    /** Blink reports completed milestones on enable, then live events.
     * Never infer one event from another, a time interval or a matching URL.
     */
    static final class Lifecycle {
        private final String frame, loader;
        private volatile int ready = -1;

        Lifecycle(String frame, String loader) throws IOException {
            if (frame == null || frame.isEmpty() || loader == null || loader.isEmpty()) {
                throw new IOException("missing document identity");
            }
            this.frame = frame;
            this.loader = loader;
        }

        int ready(Element element) {
            return ready < START && element.present() ? START : ready;
        }

        void observe(Map<String, Object> params) {
            if (!frame.equals(params.get("frameId")) || !loader.equals(params.get("loaderId"))) {
                return;
            }
            if (ready < END && "DOMContentLoaded".equals(params.get("name"))) ready = END;
            // Conservative post-load subset. Chromium's renderer also has
            // an earlier idle callback which cannot be observed here.
            if (ready == END && "load".equals(params.get("name"))) ready = IDLE;
        }
    }
}
