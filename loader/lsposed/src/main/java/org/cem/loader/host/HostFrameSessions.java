// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

import org.cem.loader.cdp.CdpClient;
import org.cem.loader.ipc.Json;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static org.cem.loader.host.HostFrameTree.field;

/** One bounded read below the proven page target. Never pause a target,
 * enumerate unrelated tabs, deliver a binding or execute an extension here. */
final class HostFrameSessions implements CdpClient.EventListener {
    private static final class Part {
        final String session, target, parent, embedding;
        final Map<String, Map<String, Object>> contexts;
        Map<String, Object> tree;

        Part(String session, String target, String parent, String embedding,
             Map<String, Map<String, Object>> contexts) {
            this.session = session;
            this.target = target;
            this.parent = parent;
            this.embedding = embedding;
            this.contexts = contexts;
        }
    }

    private final CdpClient client;
    private final Part root;
    private final String regular;
    private final Map<String, Part> sessions = new LinkedHashMap<>();
    private final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1600);
    private boolean invalid;

    HostFrameSessions(CdpClient client, String session, String main, String regular,
                      Map<String, Map<String, Object>> contexts) {
        this.client = client;
        this.regular = regular;
        root = new Part(session, main, null, null, contexts);
        sessions.put(session, root);
    }

    @Override
    public synchronized void onEvent(String method, Map<String, Object> params, String sid) {
        Part owner = sessions.get(sid);
        if (owner == null || invalid) return;
        try {
            switch (method) {
                case "Target.attachedToTarget":
                    Map<String, Object> info = dict(params.get("targetInfo"));
                    String child = field(params, "sessionId");
                    if (sessions.size() >= 32 || sessions.containsKey(child)
                            || !Boolean.FALSE.equals(params.get("waitingForDebugger"))
                            || !"iframe".equals(info.get("type"))
                            || !regular.equals(info.get("browserContextId"))
                            || !owner.target.equals(info.get("parentId"))) throw new IOException();
                    sessions.put(child, new Part(child, field(info, "targetId"), owner.target,
                            field(info, "parentFrameId"), new ConcurrentHashMap<>()));
                    break;
                case "Runtime.executionContextCreated":
                    if (owner == root) break; // already tracked by ContentScriptHost
                    Map<String, Object> context = dict(params.get("context"));
                    if (owner.contexts.size() >= 256
                            || owner.contexts.put(String.valueOf(context.get("id")), context) != null) {
                        throw new IOException();
                    }
                    break;
                case "Runtime.executionContextDestroyed":
                case "Runtime.executionContextsCleared":
                case "Page.frameAttached":
                case "Page.frameDetached":
                case "Page.frameNavigated":
                case "Target.detachedFromTarget":
                case "Inspector.detached":
                    invalid = true;
                    break;
            }
        } catch (IOException | RuntimeException e) {
            invalid = true;
        }
    }

    private synchronized List<Part> parts() throws IOException {
        if (invalid) throw new IOException("frame change");
        return new ArrayList<>(sessions.values());
    }

    private Map<String, Object> call(Part part, String method, Map<String, Object> params)
            throws IOException {
        int remaining = (int) TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
        if (remaining <= 0) throw new IOException("frame budget");
        return client.callOnSession(part.session, method, params, remaining);
    }

    private Map<String, Object> tree(Part part) throws IOException {
        return dict(call(part, "Page.getFrameTree", Map.of()).get("frameTree"));
    }

    HostFrameTree.Snapshot read(HostFrameQuery.Frames frames, String loader, int primary)
            throws IOException {
        if (regular == null || frames.challenges.size() != frames.size() - 1) throw new IOException();
        client.addListener(this);
        try {
            root.tree = tree(root);
            HostFrameTree.Snapshot snapshot = new HostFrameTree.Snapshot(root.tree, root.target,
                    loader, frames.size(), primary);
            int visited = 0;
            while (visited < parts().size()) {
                Part part = parts().get(visited++);
                if (part != root) {
                    part.tree = tree(part);
                    snapshot.attach(part.target, part.parent, part.embedding, part.tree);
                    call(part, "Runtime.enable", Map.of());
                }
                // Target dispatches existing direct children before it replies.
                // Recurse on the query thread, never on the CDP reader.
                call(part, "Target.setAutoAttach", Map.of("autoAttach", true,
                        "flatten", true, "waitForDebuggerOnStart", false,
                        "filter", List.of(Map.of("type", "iframe"), Map.of("exclude", true))));
            }
            Map<String, Integer> pending = new HashMap<>(frames.challenges);
            String name = Json.write(frames.key);
            for (Part part : parts()) {
                for (Map<String, Object> context : new ArrayList<>(part.contexts.values())) {
                    Map<String, Object> aux = dict(context.get("auxData"));
                    if (!Boolean.FALSE.equals(aux.get("isDefault"))
                            || !"isolated".equals(aux.get("type"))) continue;
                    String id = field(aux, "frameId");
                    if (!snapshot.ownsChild(part.target, id)) continue;
                    Map<String, Object> reply = call(part, "Runtime.evaluate", Map.of(
                            "uniqueContextId", field(context, "uniqueId"),
                            "expression", "globalThis[" + name + "]", "silent", true,
                            "returnByValue", true, "allowUnsafeEvalBlockedByCSP", false));
                    if (reply.containsKey("exceptionDetails")) throw new IOException();
                    Map<String, Object> result = dict(reply.get("result"));
                    if ("undefined".equals(result.get("type"))) continue;
                    String value = field(result, "value");
                    snapshot.prove(part.target, id, pending.remove(value));
                    if (frames.forScripts) snapshot.challenge(id, value);
                }
            }
            if (!pending.isEmpty() || (visited < 2 && !frames.forScripts)) {
                throw new IOException("missing RFH proof");
            }
            for (Part part : parts()) {
                if (part.tree == null || !part.tree.equals(tree(part))) throw new IOException("frame swap");
            }
            if (visited != parts().size()) throw new IOException("late attachment");
            return snapshot;
        } finally {
            client.removeListener(this);
            // Detaching the direct children also disposes all nested sessions.
            client.callOnSession(root.session, "Target.setAutoAttach", Map.of(
                    "autoAttach", false, "flatten", true, "waitForDebuggerOnStart", false), 300);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> dict(Object value) throws IOException {
        if (!(value instanceof Map)) throw new IOException();
        return (Map<String, Object>) value;
    }
}
