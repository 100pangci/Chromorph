// Copyright 2018 The Chromium Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.
//
// Vendored from Chromium M159
// ui/android/java/src/org/chromium/ui/modelutil/ListObservableImpl.java
// (observer dispatch only), with package changes.

package org.cem.loader.ui.modelutil;

import java.util.ArrayList;
import java.util.List;

/** A basic implementation of {@link ListObservable}. */
public class ListObservableImpl<P> implements ListObservable<P> {
    private final List<ListObserver<P>> mObservers = new ArrayList<>();

    @Override
    public void addObserver(ListObserver<P> observer) {
        mObservers.add(observer);
    }

    @Override
    public void removeObserver(ListObserver<P> observer) {
        mObservers.remove(observer);
    }

    protected final void notifyItemInserted(int index) {
        notifyItemRangeInserted(index, 1);
    }

    protected final void notifyItemRangeInserted(int index, int count) {
        for (ListObserver<P> observer : new ArrayList<>(mObservers)) {
            observer.onItemRangeInserted(this, index, count);
        }
    }

    protected final void notifyItemRemoved(int index) {
        notifyItemRangeRemoved(index, 1);
    }

    protected final void notifyItemRangeRemoved(int index, int count) {
        for (ListObserver<P> observer : new ArrayList<>(mObservers)) {
            observer.onItemRangeRemoved(this, index, count);
        }
    }

    protected final void notifyItemChanged(int index) {
        notifyItemRangeChanged(index, 1, null);
    }

    protected final void notifyItemRangeChanged(int index, int count, P payload) {
        for (ListObserver<P> observer : new ArrayList<>(mObservers)) {
            observer.onItemRangeChanged(this, index, count, payload);
        }
    }

    protected final void notifyItemMoved(int curIndex, int newIndex) {
        for (ListObserver<P> observer : new ArrayList<>(mObservers)) {
            observer.onItemMoved(this, curIndex, newIndex);
        }
    }
}
