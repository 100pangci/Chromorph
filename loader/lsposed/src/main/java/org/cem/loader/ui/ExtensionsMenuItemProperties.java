// Copyright 2025 The Chromium Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.
//
// Vendored from Chromium M159
// chrome/browser/ui/android/toolbar/java/src/org/chromium/chrome/browser/toolbar/extensions/ExtensionsMenuItemProperties.java.
// Package renamed and build-time nullness annotations dropped.

package org.cem.loader.ui;

import android.graphics.Bitmap;
import android.view.View;
import android.widget.CompoundButton;

import org.cem.loader.ui.ExtensionsMenuTypes.ControlState;
import org.cem.loader.ui.modelutil.PropertyKey;
import org.cem.loader.ui.modelutil.PropertyModel.WritableBooleanPropertyKey;
import org.cem.loader.ui.modelutil.PropertyModel.WritableIntDefPropertyKey;
import org.cem.loader.ui.modelutil.PropertyModel.WritableObjectPropertyKey;

public class ExtensionsMenuItemProperties {
    public static final WritableObjectPropertyKey<String> EXTENSION_ID =
            new WritableObjectPropertyKey<>();

    public static final WritableObjectPropertyKey<Bitmap> ICON = new WritableObjectPropertyKey<>();

    public static final WritableBooleanPropertyKey IS_PINNED = new WritableBooleanPropertyKey();

    public static final WritableObjectPropertyKey<String> TITLE =
            new WritableObjectPropertyKey<>();

    public static final WritableObjectPropertyKey<String> CONTEXT_MENU_BUTTON_ACCESSIBLE_NAME =
            new WritableObjectPropertyKey<>();

    public static final WritableObjectPropertyKey<View.OnClickListener> ITEM_CLICK_LISTENER =
            new WritableObjectPropertyKey<>();

    public static final WritableObjectPropertyKey<View.OnClickListener>
            CONTEXT_MENU_BUTTON_ON_CLICK = new WritableObjectPropertyKey<>();

    public static final WritableObjectPropertyKey<View.OnClickListener> PRIMARY_ACTION_ON_CLICK =
            new WritableObjectPropertyKey<>();

    public static final WritableBooleanPropertyKey SITE_ACCESS_TOGGLE_CHECKED =
            new WritableBooleanPropertyKey();

    public static final WritableObjectPropertyKey<CompoundButton.OnCheckedChangeListener>
            SITE_ACCESS_TOGGLE_ON_CLICK = new WritableObjectPropertyKey<>();

    public static final WritableIntDefPropertyKey<ControlState.Status> SITE_ACCESS_TOGGLE_STATUS =
            new WritableIntDefPropertyKey<>(ControlState.Status.HIDDEN);

    public static final WritableObjectPropertyKey<String> SITE_ACCESS_TOGGLE_TOOLTIP =
            new WritableObjectPropertyKey<>();

    public static final WritableObjectPropertyKey<View.OnClickListener>
            SITE_PERMISSIONS_BUTTON_ON_CLICK = new WritableObjectPropertyKey<>();

    public static final WritableIntDefPropertyKey<ControlState.Status>
            SITE_PERMISSIONS_BUTTON_STATUS =
                    new WritableIntDefPropertyKey<>(ControlState.Status.HIDDEN);

    public static final WritableObjectPropertyKey<String> SITE_PERMISSIONS_BUTTON_TEXT =
            new WritableObjectPropertyKey<>();

    public static final WritableObjectPropertyKey<String> SITE_PERMISSIONS_BUTTON_TOOLTIP =
            new WritableObjectPropertyKey<>();

    public static final WritableObjectPropertyKey<String> SITE_PERMISSIONS_BUTTON_ACCESSIBLE_NAME =
            new WritableObjectPropertyKey<>();

    public static final WritableBooleanPropertyKey IS_ENTERPRISE =
            new WritableBooleanPropertyKey();

    public static final PropertyKey[] ALL_KEYS =
            new PropertyKey[] {
                ITEM_CLICK_LISTENER,
                EXTENSION_ID,
                ICON,
                IS_PINNED,
                TITLE,
                CONTEXT_MENU_BUTTON_ACCESSIBLE_NAME,
                CONTEXT_MENU_BUTTON_ON_CLICK,
                PRIMARY_ACTION_ON_CLICK,
                SITE_ACCESS_TOGGLE_CHECKED,
                SITE_ACCESS_TOGGLE_ON_CLICK,
                SITE_ACCESS_TOGGLE_STATUS,
                SITE_ACCESS_TOGGLE_TOOLTIP,
                SITE_PERMISSIONS_BUTTON_ACCESSIBLE_NAME,
                SITE_PERMISSIONS_BUTTON_ON_CLICK,
                SITE_PERMISSIONS_BUTTON_STATUS,
                SITE_PERMISSIONS_BUTTON_TEXT,
                SITE_PERMISSIONS_BUTTON_TOOLTIP,
                IS_ENTERPRISE
            };
}
