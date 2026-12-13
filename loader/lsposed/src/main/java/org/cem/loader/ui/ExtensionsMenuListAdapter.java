// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later
//
// Loader-side stand-in for the upstream RecyclerView pipeline:
//   SimpleRecyclerViewAdapter + LayoutViewBuilder(R.layout.extensions_menu_item)
//   + ExtensionsMenuItemViewBinder::bind
// The module build has no androidx RecyclerView, so the same ModelList drives
// a LinearLayout one-for-one. Each bound row keeps its own
// PropertyModelChangeProcessor, so in-place model updates (onActionUpdated,
// icon refresh) behave exactly like RecyclerView's bound view holders.

package org.cem.loader.ui;

import android.content.Context;
import android.view.View;
import android.widget.LinearLayout;

import org.cem.loader.R;
import org.cem.loader.annotations.NonNull;
import org.cem.loader.ui.modelutil.ListObservable;
import org.cem.loader.ui.modelutil.MVCListAdapter.ListItem;
import org.cem.loader.ui.modelutil.MVCListAdapter.ModelList;
import org.cem.loader.ui.modelutil.PropertyKey;
import org.cem.loader.ui.modelutil.PropertyModel;
import org.cem.loader.ui.modelutil.PropertyModelChangeProcessor;

import java.util.ArrayList;
import java.util.List;

/** Keeps one inflated {@code extensions_menu_item} view per model-list item. */
final class ExtensionsMenuListAdapter implements ListObservable.ListObserver<Void> {
    private static final class BoundItem {
        final View view;
        final PropertyModelChangeProcessor<PropertyModel, View, PropertyKey> processor;

        BoundItem(View view,
                  PropertyModelChangeProcessor<PropertyModel, View, PropertyKey> processor) {
            this.view = view;
            this.processor = processor;
        }
    }

    private final Context mContext;
    private final LinearLayout mContainer;
    private final ModelList mModels;
    private final List<BoundItem> mBound = new ArrayList<>();

    ExtensionsMenuListAdapter(@NonNull Context context, @NonNull LinearLayout container,
                              @NonNull ModelList models) {
        mContext = context;
        mContainer = container;
        mModels = models;
        mModels.addObserver(this);
    }

    @Override
    public void onItemRangeInserted(ListObservable source, int index, int count) {
        for (int i = 0; i < count; i++) {
            insertAt(index + i);
        }
    }

    @Override
    public void onItemRangeRemoved(ListObservable source, int index, int count) {
        for (int i = 0; i < count; i++) {
            removeAt(index);
        }
    }

    // onItemRangeChanged: each row's own PropertyModelChangeProcessor observes
    // the model, so no list-level work is needed — the RecyclerView adapter in
    // upstream also relies on the item binder for these.

    @Override
    public void onItemMoved(ListObservable source, int curIndex, int newIndex) {
        BoundItem item = mBound.remove(curIndex);
        mContainer.removeView(item.view);
        mBound.add(newIndex, item);
        mContainer.addView(item.view, newIndex);
    }

    void destroy() {
        mModels.removeObserver(this);
        for (BoundItem item : mBound) {
            item.processor.destroy();
        }
        mBound.clear();
        mContainer.removeAllViews();
    }

    private void insertAt(int index) {
        ListItem item = mModels.get(index);
        View view = ModuleResourceContext.inflater(mContext)
                .inflate(R.layout.extensions_menu_item, mContainer, false);
        PropertyModelChangeProcessor<PropertyModel, View, PropertyKey> processor =
                PropertyModelChangeProcessor.create(
                        item.model, view, ExtensionsMenuItemViewBinder::bind);
        mBound.add(index, new BoundItem(view, processor));
        mContainer.addView(view, index);
    }

    private void removeAt(int index) {
        BoundItem item = mBound.remove(index);
        mContainer.removeView(item.view);
        item.processor.destroy();
    }
}
