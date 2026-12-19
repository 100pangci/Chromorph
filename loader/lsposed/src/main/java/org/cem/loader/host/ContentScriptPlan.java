// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later
package org.cem.loader.host;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/** One ordered native file list, scoped to one execution world. */
final class ContentScriptPlan {
    static final int START = 0, END = 1, IDLE = 2;
    final boolean main, user, messaging;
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
        Object raw = plan.get("stages");
        if (!(raw instanceof List)) throw new IOException("missing script phases");
        List<?> values = (List<?>) raw;
        if (values.isEmpty() || values.size() > 32) throw new IOException("invalid phase count");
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

    /** Blink reports completed milestones on enable, then live events.
     * Never infer one event from another, a time interval or a matching URL.
     */
    static final class Lifecycle {
        private final String frame, loader;
        private volatile int ready = START;

        Lifecycle(String frame, String loader) throws IOException {
            if (frame == null || frame.isEmpty() || loader == null || loader.isEmpty()) {
                throw new IOException("missing document identity");
            }
            this.frame = frame;
            this.loader = loader;
        }

        int ready() { return ready; }

        void observe(Map<String, Object> params) {
            if (!frame.equals(params.get("frameId")) || !loader.equals(params.get("loaderId"))) {
                return;
            }
            if (ready == START && "DOMContentLoaded".equals(params.get("name"))) ready = END;
            // Conservative post-load subset. Chromium's renderer also has
            // an earlier idle callback which cannot be observed here.
            if (ready == END && "load".equals(params.get("name"))) ready = IDLE;
        }
    }
}
