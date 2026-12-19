// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

import java.lang.ref.WeakReference;

/** One native LoadCommittedDetails instance, consumed at its observer. */
final class ChildHistory {
    private final int previous;
    private final boolean main, replaced;

    ChildHistory(int previous, boolean main, boolean replaced) {
        this.previous = previous;
        this.main = main;
        this.replaced = replaced;
    }

    boolean matches(int recorded) {
        return !main && !replaced && previous >= 0 && previous == recorded;
    }

    boolean advances(int recorded, int current, int count, WeakReference<Object> primary,
                     Object live) {
        return matches(recorded) && live != null && primary.get() == live
                && current >= 0 && current < count && current != previous;
    }
}
