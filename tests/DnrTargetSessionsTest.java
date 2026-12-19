// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later
package org.cem.loader.dnr;

import java.util.Map;

public final class DnrTargetSessionsTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("DNR target session invariant");
    }

    public static void run() {
        var registry = new DnrTargetSessions();
        var page = Map.<String, Object>of("type", "page", "targetId", "a",
                "browserContextId", "regular");
        check(registry.reserve(null, page) == null);
        check(registry.reserve("", page) == null);
        check(registry.reserve("other", page) == null);
        check(registry.reserve("regular", Map.of("type", "page", "targetId", "a")) == null);
        check(registry.reserve("regular", Map.of("type", "page", "targetId", "a",
                "browserContextId", "regular", "subtype", "prerender")) == null);
        var first = registry.reserve("regular", page);
        check(first != null && registry.reserve("regular", page) == null);
        check(registry.bind(first, "one"));
        var second = registry.reserve("regular", Map.of("type", "page", "targetId", "b",
                "browserContextId", "regular"));
        check(!registry.bind(second, "one"));
        check(registry.bind(second, "two"));
        check(registry.enabled(second) == 1);
        registry.destroyed("a");
        check(registry.enabled(first) == 0 && registry.find("one") == null);
        var next = registry.reserve("regular", page);
        check(!registry.bind(first, "stale"));
        check(registry.bind(next, "three"));
        registry.release(first);
        check(registry.enabled(next) == 2);
        check(registry.find("three") == next && registry.find("two") == second);
        registry.release(next);
        check(registry.find("three") == null);
        check(DnrTargetSessions.cancelsRequest("block"));
        check(DnrTargetSessions.cancelsRequest("collapse"));
        check(!DnrTargetSessions.cancelsRequest("allow"));
        check(!DnrTargetSessions.cancelsRequest("redirect"));
        System.out.println("[ok] DNR default context, late enable, disconnect and cancellation");
    }
}
