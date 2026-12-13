// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.ui;

/**
 * One-argument callback matching the shape of {@code org.chromium.base.Callback}, which the
 * upstream extensions menu sources use but which is not part of the loader's compile classpath.
 *
 * @param <T> the result type
 */
public interface Callback<T> {
    void onResult(T result);
}
