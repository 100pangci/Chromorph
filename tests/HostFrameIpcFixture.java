// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/** Feed the real frame projection through the JVM peer pair. */
public final class HostFrameIpcFixture {
    public static Map<String, Object> snapshot() throws IOException {
        var tree = new HostFrameTree.Snapshot(
                Map.of("frame", Map.of("id", "private-main", "loaderId", "private-top-loader")),
                "private-main", "private-top-loader", 3, 8);
        tree.attach("private-child", "private-main", "private-main", Map.of(
                "frame", Map.of("id", "private-child", "loaderId", "private-loader",
                        "parentId", "private-main", "url", "https://child.test/"),
                "childFrames", List.of(Map.of("frame", Map.of(
                        "id", "private-local", "loaderId", "private-inner",
                        "parentId", "private-child", "url", "about:srcdoc")))));
        tree.prove("private-child", "private-child", 27);
        tree.prove("private-child", "private-local", 27);
        return Map.of("tabs", List.of(Map.of("id", 46, "processId", 8, "frameCount", 3,
                "documentId", "1234567890abcdef1234567890abcdef", "url", "https://top.test/",
                "children", new HostFrameTree().children(tree))));
    }
}
