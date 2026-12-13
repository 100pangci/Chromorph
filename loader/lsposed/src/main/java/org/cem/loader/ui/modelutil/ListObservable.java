// Copyright 2018 The Chromium Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.
//
// Vendored from Chromium M159
// ui/android/java/src/org/chromium/ui/modelutil/ListObservable.java.
// The only change is the package name.

package org.cem.loader.ui.modelutil;

/**
 * An interface for models notifying about changes to a list of items.
 *
 * @param <P> The parameter type for the payload for partial updates. Use {@link Void} for
 *         implementations that don't support partial updates.
 */
public interface ListObservable<P> {
    /** @param observer An observer to be notified of changes to the model. */
    void addObserver(ListObserver<P> observer);

    /** @param observer The observer to remove. */
    void removeObserver(ListObserver<P> observer);

    /** An observer to be notified of changes to a {@link ListObservable}. */
    interface ListObserver<P> {
        default void onItemRangeInserted(ListObservable source, int index, int count) {}

        default void onItemRangeRemoved(ListObservable source, int index, int count) {}

        default void onItemRangeChanged(
                ListObservable<P> source, int index, int count, P payload) {}

        default void onItemMoved(ListObservable source, int curIndex, int newIndex) {}
    }
}
