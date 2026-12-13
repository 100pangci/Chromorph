// Copyright 2019 The Chromium Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.
//
// Vendored from Chromium M159
// ui/android/java/src/org/chromium/ui/modelutil/MVCListAdapter.java.
// AndroidX View references were replaced by framework View/ViewGroup; the
// ListItem/ModelList contract is unchanged.

package org.cem.loader.ui.modelutil;

import android.view.View;
import android.view.ViewGroup;

import org.cem.loader.ui.modelutil.PropertyModelChangeProcessor.ViewBinder;

/** An interface that defines a simple API for list adapters in MVC. */
public interface MVCListAdapter {
    /** A basic container for {@link PropertyModel}s with a type. */
    class ListItem {
        /** The type of view that the {@code model} is associated with. */
        public final int type;

        /** The model to be managed by a list. */
        public final PropertyModel model;

        public ListItem(int type, PropertyModel model) {
            this.type = type;
            this.model = model;
        }
    }

    /** A basic observable list for this adapter to use. */
    class ModelList extends ListModelBase<ListItem, Void> {}

    /** An interface to provide a means to build specific view types. */
    interface ViewBuilder<T extends View> {
        T buildView(ViewGroup parent);
    }

    /** Register a new view type that this adapter knows how to show. */
    <T extends View> void registerType(
            int typeId, ViewBuilder<T> builder, ViewBinder<PropertyModel, T, PropertyKey> binder);
}
