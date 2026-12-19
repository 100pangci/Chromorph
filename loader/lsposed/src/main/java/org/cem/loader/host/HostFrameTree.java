// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/** Maps Chrome frame and loader tokens to opaque extension identities. */
final class HostFrameTree {
    private static final AtomicInteger NEXT = new AtomicInteger(1);
    private final Map<String, Integer> frames = new HashMap<>();
    private final Map<String, String> documents = new HashMap<>();

    /** Local trees must be added from the verified root outwards. A remote
     * edge needs both the parent target and the actual embedding frame. */
    static final class Snapshot {
        private final Map<String, Map<?, ?>> nodes = new LinkedHashMap<>();
        private final Map<String, String> owners = new HashMap<>();
        private final Map<String, Integer> processes = new HashMap<>();
        private final int count;
        private final String main;

        Snapshot(Map<String, Object> tree, String main, String loader, int count, int process)
                throws IOException {
            this.count = count;
            this.main = main;
            Map<?, ?> root = dict(tree.get("frame"));
            if (!main.equals(field(root, "id")) || !loader.equals(field(root, "loaderId"))
                    || root.containsKey("parentId") || root.containsKey("unreachableUrl")
                    || count < 2 || count > 32 || process <= 0) throw new IOException();
            processes.put(main, process);
            add(tree, main, null);
        }

        void attach(String target, String parentTarget, String parentFrame,
                    Map<String, Object> tree) throws IOException {
            if (!parentTarget.equals(owners.get(parentFrame))
                    || !target.equals(field(dict(tree.get("frame")), "id"))) throw new IOException();
            add(tree, target, parentFrame);
        }

        private void add(Map<?, ?> tree, String owner, String parent) throws IOException {
            Map<?, ?> frame = dict(tree.get("frame"));
            String id = field(frame, "id");
            if (nodes.size() >= count || nodes.containsKey(id) || frame.containsKey("unreachableUrl")
                    || (parent != null && !parent.equals(field(frame, "parentId")))) {
                throw new IOException();
            }
            field(frame, "loaderId");
            nodes.put(id, frame);
            owners.put(id, owner);
            Object children = tree.get("childFrames");
            if (children == null) return;
            if (!(children instanceof List)) throw new IOException();
            for (Object child : (List<?>) children) add(dict(child), owner, id);
        }

        boolean ownsChild(String target, String id) {
            return !main.equals(id) && target.equals(owners.get(id));
        }

        void prove(String target, String id, Integer process) throws IOException {
            if (!ownsChild(target, id) || process == null || process <= 0
                    || processes.put(id, process) != null) throw new IOException();
        }

        // Chrome's primary RFH and every descendant were in one renderer.
        void singleProcess() throws IOException {
            for (String id : nodes.keySet()) {
                if (!main.equals(id)) prove(main, id, processes.get(main));
            }
        }

        private void validate() throws IOException {
            if (nodes.size() != count || processes.size() != count) throw new IOException();
            for (String id : nodes.keySet()) {
                if (main.equals(id)) continue;
                String parent = field(nodes.get(id), "parentId");
                boolean local = owners.get(id).equals(owners.get(parent));
                if (local != processes.get(id).equals(processes.get(parent))) throw new IOException();
            }
        }
    }

    List<Object> children(Snapshot tree) throws IOException {
        tree.validate();
        List<Object> result = new ArrayList<>();
        for (Map.Entry<String, Map<?, ?>> item : tree.nodes.entrySet()) {
            String id = item.getKey();
            if (tree.main.equals(id)) continue;
            Map<?, ?> frame = item.getValue();
            String parent = field(frame, "parentId");
            String loader = field(frame, "loaderId");
            String url = field(frame, "url");
            if (frame.containsKey("urlFragment")) url += field(frame, "urlFragment");
            if (frames.size() > 512 || documents.size() > 1024) throw new IOException();
            int logical = frames.computeIfAbsent(id, unused -> NEXT.getAndIncrement());
            if (logical <= 0) throw new IOException();
            String document = documents.computeIfAbsent(id.length() + ":" + id + loader,
                    unused -> UUID.randomUUID().toString().replace("-", ""));
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", logical);
            row.put("parent", tree.main.equals(parent) ? 0 : frames.get(parent));
            row.put("document", document);
            row.put("url", url);
            row.put("processId", tree.processes.get(id));
            result.add(row);
        }
        return result;
    }

    List<Object> children(Map<String, Object> tree, String main, String loader, int count, int process)
            throws IOException {
        Snapshot snapshot = new Snapshot(tree, main, loader, count, process);
        snapshot.singleProcess();
        return children(snapshot);
    }

    private static Map<?, ?> dict(Object raw) throws IOException {
        if (!(raw instanceof Map)) throw new IOException();
        return (Map<?, ?>) raw;
    }

    static String field(Map<?, ?> frame, String key) throws IOException {
        Object value = frame.get(key);
        if (!(value instanceof String) || ((String) value).isEmpty()) throw new IOException();
        return (String) value;
    }
}
