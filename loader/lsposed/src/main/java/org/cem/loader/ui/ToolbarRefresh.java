// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later
package org.cem.loader.ui;

/** Serializes model reads on the UI thread. Coalesce invalidations, never
 * paint an answer superseded by a preference change during its IPC read. */
public final class ToolbarRefresh {
    private boolean running;
    private boolean dirty;

    public boolean begin() {
        if (running) {
            dirty = true;
            return false;
        }
        running = true;
        dirty = false;
        return true;
    }

    public boolean finish() {
        if (!running) throw new IllegalStateException();
        running = false;
        return !dirty;
    }
}
