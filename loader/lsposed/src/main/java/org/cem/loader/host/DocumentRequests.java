// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later
package org.cem.loader.host;

import java.net.URI;
import java.util.HashMap;
import java.util.Map;

/** Joins Network and Fetch on one verified page session. Never retain headers or bodies. */
final class DocumentRequests {
    private final String frame, loader, origin;
    private final Map<String, String> pending = new HashMap<>();
    volatile boolean observedFetch;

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

    // Called only on this session's reader. Redirect hops can reuse the network ID.
    void observe(Map<String, Object> event, String currentUrl) {
        Object id = event.get("requestId");
        if (!(id instanceof String) || ((String) id).isEmpty()) return;
        if (pending.remove(id) != null || pending.size() >= 128 ||
                !frame.equals(event.get("frameId")) || !loader.equals(event.get("loaderId")) ||
                !currentUrl.equals(event.get("documentURL")) ||
                !"Fetch".equals(event.get("type")) || event.containsKey("redirectResponse") ||
                !(event.get("initiator") instanceof Map) ||
                !"script".equals(((Map<?, ?>) event.get("initiator")).get("type"))) return;
        String url = resource(event.get("request"));
        if (url != null) {
            pending.put((String) id, url);
            observedFetch = true;
        }
    }

    void finished(Map<String, Object> event) {
        pending.remove(event.get("requestId"));
    }

    String consume(Map<String, Object> paused) {
        String expected = pending.remove(paused.get("networkId"));
        // FetchHandler also pauses XHR and prefetch for a Fetch pattern.
        // Only the corresponding Network event identifies JS fetch().
        if (expected == null || !frame.equals(paused.get("frameId")) ||
                paused.containsKey("redirectedRequestId") || paused.containsKey("responseStatusCode") ||
                paused.containsKey("responseErrorReason") ||
                !("XHR".equals(paused.get("resourceType")) ||
                  "Fetch".equals(paused.get("resourceType"))) ||
                !expected.equals(resource(paused.get("request")))) return null;
        return expected;
    }
}
