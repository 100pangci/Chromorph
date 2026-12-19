// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later
package org.cem.loader.host;

import java.net.URI;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Joins Network and Fetch on one verified page session. Never retain headers or bodies. */
final class DocumentRequests {
    private final String frame, loader, origin;
    private final Map<String, Match> pending = new HashMap<>();

    // Only the reader writes these fields. The policy worker waits off the
    // reader and checks for invalidation again after the IPC round trip.
    static final class Match {
        private final CountDownLatch observed = new CountDownLatch(1);
        private String expected;
        private String paused;
        private String type;
        private volatile boolean invalid;

        private void reject() {
            invalid = true;
            observed.countDown();
        }

        String await(long milliseconds) throws InterruptedException {
            if (!observed.await(milliseconds, TimeUnit.MILLISECONDS) || !valid()) return null;
            return expected;
        }

        boolean valid() {
            return !invalid && type != null && expected != null && expected.equals(paused);
        }

        String resourceType() {
            return valid() ? type : null;
        }
    }

    DocumentRequests(String frame, String loader, String origin) {
        this.frame = frame;
        this.loader = loader;
        this.origin = origin;
    }

    private String resource(Object raw) {
        if (!(raw instanceof Map)) return null;
        Map<?, ?> request = (Map<?, ?>) raw;
        if (!"GET".equals(request.get("method")) || !(request.get("url") instanceof String)
                || request.containsKey("urlFragment") || request.containsKey("postData")
                || Boolean.TRUE.equals(request.get("hasPostData"))) return null;
        String url = (String) request.get("url");
        if (url.length() > 8192 || !url.startsWith("https://")) return null;
        try {
            URI uri = URI.create(url);
            if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getFragment() != null) {
                return null;
            }
        } catch (IllegalArgumentException malformed) {
            return null;
        }
        if (!(request.get("headers") instanceof Map)) return null;
        for (Map.Entry<?, ?> field : ((Map<?, ?>) request.get("headers")).entrySet()) {
            if ("Origin".equalsIgnoreCase(String.valueOf(field.getKey())) &&
                    !origin.equals(field.getValue())) return null;
        }
        return url;
    }

    private Match entry(Object key) {
        if (!(key instanceof String) || ((String) key).isEmpty() || ((String) key).length() > 256) {
            return null;
        }
        Match match = pending.get(key);
        if (match == null && pending.size() < 128) {
            match = new Match();
            pending.put((String) key, match);
        }
        return match;
    }

    // Both events can arrive first. Keep a tombstone until the terminal event
    // so duplicate events and redirects cannot authorize another decision.
    void observe(Map<String, Object> event, String currentUrl) {
        Object id = event.get("requestId");
        if (!pending.containsKey(id) && !"Fetch".equals(event.get("type")) &&
                !"XHR".equals(event.get("type"))) return;
        Match match = entry(id);
        if (match == null) return;
        if (match.observed.getCount() == 0 ||
                !frame.equals(event.get("frameId")) || !loader.equals(event.get("loaderId")) ||
                !currentUrl.equals(event.get("documentURL")) ||
                (!"Fetch".equals(event.get("type")) && !"XHR".equals(event.get("type"))) ||
                event.containsKey("redirectResponse") ||
                !(event.get("initiator") instanceof Map) ||
                !"script".equals(((Map<?, ?>) event.get("initiator")).get("type"))) {
            match.reject();
            return;
        }
        match.type = (String) event.get("type");
        match.expected = resource(event.get("request"));
        if (match.expected == null) match.reject();
        else match.observed.countDown();
    }

    void finished(Map<String, Object> event) {
        Match match = pending.remove(event.get("requestId"));
        if (match != null) match.reject();
    }

    Match pause(Map<String, Object> paused) {
        Match match = entry(paused.get("networkId"));
        if (match == null) return null;
        // Chromium's FetchHandler maps Fetch, XHR and EventSource to kXhr.
        // Only Network identifies the actual allowed script API.
        if (match.invalid || match.paused != null || !frame.equals(paused.get("frameId")) ||
                paused.containsKey("redirectedRequestId") || paused.containsKey("responseStatusCode") ||
                paused.containsKey("responseErrorReason") ||
                !("XHR".equals(paused.get("resourceType")) ||
                  "Fetch".equals(paused.get("resourceType")))) {
            match.reject();
            return null;
        }
        match.paused = resource(paused.get("request"));
        if (match.paused == null) {
            match.reject();
            return null;
        }
        return match;
    }
}
