// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later
package org.cem.loader.host;

import java.util.Map;

/** Constraints on a new foreground document. An index never identifies its parent. */
final class ExtensionTabPlacement {
    final int opener, window, position;

    ExtensionTabPlacement(Map<String, Object> request) {
        boolean indexed = request.containsKey("index");
        if (request.size() != (indexed ? 4 : 3) || !request.containsKey("ticket")) {
            throw new IllegalArgumentException("unexpected tab grant fields");
        }
        opener = number(request.get("opener"));
        window = number(request.get("window"));
        position = indexed ? number(request.get("index")) : -1;
        if (opener < -1 || window < -2 || (indexed && (position < 1 || opener < 0))) {
            throw new IllegalArgumentException("invalid placement");
        }
    }

    private static int number(Object value) {
        if (!(value instanceof Integer || value instanceof Long)) {
            throw new IllegalArgumentException("expected integer");
        }
        long parsed = ((Number) value).longValue();
        if (parsed < Integer.MIN_VALUE || parsed > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("out of range");
        }
        return (int) parsed;
    }

    boolean acceptsParent(int task, int active, int current) {
        return task >= 0 && active >= 0 && current >= 0
                && (window < 0 || window == task) && (opener < 0 || opener == active)
                && (position < 0 || position == (long) current + 1);
    }

    boolean acceptsResult(int inserted, int parentAfter) {
        return inserted >= 0 && (position < 0 ||
                (inserted == position && parentAfter == position - 1));
    }
}
