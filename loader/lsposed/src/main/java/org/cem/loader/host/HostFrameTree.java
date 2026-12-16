// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/** Converts a verified Page.getFrameTree result to opaque extension identities.
 * Confined to the serial host-query executor. Raw debugger IDs stay in Chrome.
 */
final class HostFrameTree {
    private static final AtomicInteger NEXT = new AtomicInteger(1);
    private final Map<String, Integer> frames = new HashMap<>();
    private final Map<String, String> documents = new HashMap<>();

    List<Object> children(Map<String, Object> tree, String main, String loader, int count)
            throws IOException {
        Map<?, ?> root = dict(tree.get("frame"));
        if (!main.equals(root.get("id")) || !loader.equals(root.get("loaderId"))
                || root.containsKey("parentId") || root.containsKey("unreachableUrl")
                || count < 2 || count > 32) throw new IOException();
        List<Object> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        seen.add(main);
        append(tree, main, 0, seen, result);
        if (result.size() + 1 != count) throw new IOException();
        return result;
    }

    private void append(Map<?, ?> tree, String parent, int parentId,
                        Set<String> seen, List<Object> output) throws IOException {
        Object nodes = tree.get("childFrames");
        if (nodes == null) return;
        if (!(nodes instanceof List)) throw new IOException();
        for (Object node : (List<?>) nodes) {
            Map<?, ?> branch = dict(node);
            Map<?, ?> frame = dict(branch.get("frame"));
            String id = field(frame, "id");
            String loader = field(frame, "loaderId");
            if (!parent.equals(frame.get("parentId")) || frame.containsKey("unreachableUrl")
                    || !seen.add(id) || seen.size() > 32
                    || frames.size() > 512 || documents.size() > 1024) throw new IOException();
            int logical = frames.computeIfAbsent(id, unused -> NEXT.getAndIncrement());
            if (logical <= 0) throw new IOException();
            String document = documents.computeIfAbsent(id + ":" + loader,
                    unused -> UUID.randomUUID().toString().replace("-", ""));
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", logical);
            row.put("parent", parentId);
            row.put("document", document);
            String url = field(frame, "url");
            if (frame.containsKey("urlFragment")) url += field(frame, "urlFragment");
            row.put("url", url);
            output.add(row);
            append(branch, id, logical, seen, output);
        }
    }

    private static Map<?, ?> dict(Object raw) throws IOException {
        if (!(raw instanceof Map)) throw new IOException();
        return (Map<?, ?>) raw;
    }

    private static String field(Map<?, ?> frame, String key) throws IOException {
        Object value = frame.get(key);
        if (!(value instanceof String) || ((String) value).isEmpty()) throw new IOException();
        return (String) value;
    }
}
