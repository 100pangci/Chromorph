// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later
package org.cem.loader.host;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;

/** One regular tab's observed primary Page peers. A URL, a history slot and
 * a reused RenderFrameHost on their own cannot identify a cached document. */
final class PageHistory<T> {
    private static final class Entry<T> {
        final WeakReference<Object> page, contents, frame;
        final T value;

        Entry(Object page, Object contents, Object frame, T value) {
            this.page = new WeakReference<>(page);
            this.contents = new WeakReference<>(contents);
            this.frame = new WeakReference<>(frame);
            this.value = value;
        }
    }

    private final List<Entry<T>> entries = new ArrayList<>();

    void remember(Object page, Object contents, Object frame, T value) {
        entries.removeIf(e -> e.page.get() == null || e.page.get() == page ||
                e.contents.get() != contents || e.frame.get() == null);
        if (page == null || contents == null || frame == null || value == null) return;
        if (entries.size() >= 32) entries.remove(0);
        entries.add(new Entry<>(page, contents, frame, value));
    }

    T activate(boolean activation, Object page, Object contents, Object frame) {
        if (!activation || page == null || contents == null || frame == null) return null;
        for (Entry<T> entry : entries) {
            if (entry.page.get() == page && entry.contents.get() == contents &&
                    entry.frame.get() == frame) return entry.value;
        }
        return null;
    }

    void clear() { entries.clear(); }
}
