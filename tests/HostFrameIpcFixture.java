// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/** Feed the real frame projection through the JVM peer pair. */
public final class HostFrameIpcFixture {
    public static Map<String, Object> snapshot() throws IOException {
        return project(false);
    }

    public static Map<String, Object> scriptUpdate() throws IOException {
        return project(true);
    }

    private static Map<String, Object> project(boolean scripts) throws IOException {
        var tree = new HostFrameTree.Snapshot(
                Map.of("frame", Map.of("id", "private-main", "loaderId", "private-top-loader")),
                "private-main", "private-top-loader", 3, 8);
        tree.attach("private-child", "private-main", "private-main", Map.of(
                "frame", Map.of("id", "private-child", "loaderId", "private-loader",
                        "parentId", "private-main", "url", "https://child.test/",
                        "securityOrigin", "https://child.test"),
                "childFrames", List.of(Map.of("frame", Map.of(
                        "id", "private-local", "loaderId", "private-inner",
                        "parentId", "private-child", "url", "about:srcdoc")))));
        tree.prove("private-child", "private-child", 27);
        tree.prove("private-child", "private-local", 27);
        if (scripts) {
            tree.challenge("private-child", "private-challenge");
            tree.challenge("private-local", "private-local-challenge");
            var targets = new HostFrameTree().targets(tree);
            return Map.of("op", "frames", "action", "replace", "tabId", 46,
                    "documentId", "1234567890abcdef1234567890abcdef", "scope", "scope-token",
                    "children", List.of(targets.get(0).row, targets.get(1).row));
        }
        return Map.of("tabs", List.of(Map.of("id", 46, "processId", 8, "frameCount", 3,
                "documentId", "1234567890abcdef1234567890abcdef", "url", "https://top.test/",
                "children", new HostFrameTree().children(tree))));
    }
}
