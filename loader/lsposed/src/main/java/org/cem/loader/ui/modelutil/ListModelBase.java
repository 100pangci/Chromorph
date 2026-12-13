// Copyright 2018 The Chromium Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.
//
// Vendored from Chromium M159
// ui/android/java/src/org/chromium/ui/modelutil/ListModelBase.java,
// reduced to the list mutation API the extensions menu uses.

package org.cem.loader.ui.modelutil;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;

/**
 * Base class for a {@link ListObservable} containing a list of items that support sending partial
 * change notifications.
 *
 * @param <T> The object type that this class manages in a list.
 * @param <P> The payload type for partial change notifications.
 */
public class ListModelBase<T, P> extends ListObservableImpl<P> {
    private final List<T> mItems = new ArrayList<>();

    /** Returns the item at the given position. */
    public T get(int index) {
        return mItems.get(index);
    }

    /** Returns the number of items in the list. */
    public int size() {
        return mItems.size();
    }

    /** Returns an iterator over the items. */
    public Iterator<T> iterator() {
        return mItems.iterator();
    }

    /** Checks if the list model has no items. */
    public boolean isEmpty() {
        return mItems.size() <= 0;
    }

    /** Appends a given {@code item} to the last position of the held list. */
    public void add(T item) {
        mItems.add(item);
        notifyItemInserted(mItems.size() - 1);
    }

    /** Inserts a given {@code item} at position {@code position} of the held list. */
    public void add(int position, T item) {
        mItems.add(position, item);
        notifyItemInserted(position);
    }

    /** Appends all given {@code items} to the last position of the held list. */
    public void addAll(Collection<T> items) {
        addAll(items, mItems.size());
    }

    /** Adds all given {@code items} to the list at a specific position. */
    public void addAll(Collection<? extends T> items, int insertionIndex) {
        mItems.addAll(insertionIndex, items);
        notifyItemRangeInserted(insertionIndex, items.size());
    }

    /** Removes a given item from the held list. */
    public void remove(T item) {
        int position = mItems.indexOf(item);
        removeAt(position);
    }

    /** Removes an item by position from the held list. */
    public T removeAt(int position) {
        T item = mItems.remove(position);
        notifyItemRemoved(position);
        return item;
    }

    /** Removes a range of {@code count} consecutive items starting at {@code startPosition}. */
    public void removeRange(int startPosition, int count) {
        mItems.subList(startPosition, startPosition + count).clear();
        notifyItemRangeRemoved(startPosition, count);
    }

    /** Replaces all held items with the given collection. */
    public void set(Collection<T> newItems) {
        int oldSize = mItems.size();
        int newSize = newItems.size();

        mItems.clear();
        mItems.addAll(newItems);

        int min = Math.min(oldSize, newSize);
        if (min > 0) notifyItemRangeChanged(0, min, null);

        if (newSize > oldSize) {
            notifyItemRangeInserted(min, newSize - oldSize);
        } else if (newSize < oldSize) {
            notifyItemRangeRemoved(min, oldSize - newSize);
        }
    }

    /** Replaces a single {@code item} at the given {@code index}. */
    public void update(int index, T item) {
        mItems.set(index, item);
        notifyItemRangeChanged(index, 1, null);
    }

    /** Returns the position of the given {@code item} in the held list. */
    public int indexOf(Object item) {
        return mItems.indexOf(item);
    }

    /** Moves a single {@code item} from current {@code index} to new {@code index}. */
    public void move(int curIndex, int newIndex) {
        if (curIndex == newIndex) return;

        T item = mItems.remove(curIndex);
        mItems.add(newIndex, item);
        notifyItemMoved(curIndex, newIndex);
    }

    /** Clear all items from the list. */
    public void clear() {
        if (size() > 0) removeRange(0, size());
    }
}
