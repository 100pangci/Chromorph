// Copyright 2025 The Chromium Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.
//
// Ported from Chromium M159
// chrome/browser/ui/android/toolbar/java/src/org/chromium/chrome/browser/toolbar/extensions/ExtensionsMenuItemViewBinder.java.
//
// Binding logic is upstream's. Widget substitutions:
//   MaterialSwitchWithText -> android.widget.Switch
//   androidx ViewCompat.setAccessibilityDelegate -> framework
//   View.AccessibilityDelegate (same force-focusable behaviour)
//   R                      -> org.cem.loader.R

package org.cem.loader.ui;

import android.graphics.Bitmap;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.ImageView;
import android.widget.CompoundButton;
import android.widget.TextView;

import org.cem.loader.R;
import org.cem.loader.ui.ExtensionsMenuTypes.ControlState.Status;
import org.cem.loader.ui.modelutil.PropertyKey;
import org.cem.loader.ui.modelutil.PropertyModel;

/**
 * Class responsible for binding an extension item's (icon and title) properties to its view. This
 * binder is designed for the simplified R.layout.extensions_menu_item layout.
 */
public class ExtensionsMenuItemViewBinder {
    private static final View.AccessibilityDelegate sForceFocusableDelegate =
            new View.AccessibilityDelegate() {
                @Override
                public void onInitializeAccessibilityNodeInfo(
                        View host, AccessibilityNodeInfo info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    info.setFocusable(true);
                }
            };

    public static void bind(PropertyModel model, View view, PropertyKey key) {
        if (key == ExtensionsMenuItemProperties.TITLE) {
            TextView titleView = view.findViewById(R.id.extensions_menu_item_title);
            titleView.setText(model.get(ExtensionsMenuItemProperties.TITLE));
        } else if (key == ExtensionsMenuItemProperties.ICON) {
            ImageView iconView = view.findViewById(R.id.extensions_menu_item_icon);
            Bitmap bitmap = model.get(ExtensionsMenuItemProperties.ICON);
            iconView.setImageBitmap(bitmap);
        } else if (key == ExtensionsMenuItemProperties.IS_PINNED) {
            ImageView button = view.findViewById(R.id.extensions_menu_item_context_menu);
            boolean isPinned = model.get(ExtensionsMenuItemProperties.IS_PINNED);
            button.setActivated(isPinned);
        } else if (key == ExtensionsMenuItemProperties.ITEM_CLICK_LISTENER) {
            view.setOnClickListener(model.get(ExtensionsMenuItemProperties.ITEM_CLICK_LISTENER));
        } else if (key == ExtensionsMenuItemProperties.CONTEXT_MENU_BUTTON_ON_CLICK) {
            view.findViewById(R.id.extensions_menu_item_context_menu)
                    .setOnClickListener(
                            model.get(ExtensionsMenuItemProperties.CONTEXT_MENU_BUTTON_ON_CLICK));
        } else if (key == ExtensionsMenuItemProperties.CONTEXT_MENU_BUTTON_ACCESSIBLE_NAME) {
            view.findViewById(R.id.extensions_menu_item_context_menu)
                    .setContentDescription(
                            model.get(
                                    ExtensionsMenuItemProperties
                                            .CONTEXT_MENU_BUTTON_ACCESSIBLE_NAME));
        } else if (key == ExtensionsMenuItemProperties.PRIMARY_ACTION_ON_CLICK) {
            view.findViewById(R.id.extensions_menu_item_primary_action)
                    .setOnClickListener(
                            model.get(ExtensionsMenuItemProperties.PRIMARY_ACTION_ON_CLICK));
        } else if (key == ExtensionsMenuItemProperties.SITE_ACCESS_TOGGLE_CHECKED) {
            CompoundButton toggle = view.findViewById(R.id.extensions_menu_item_toggle);
            // Null out the listener before calling setChecked() to avoid triggering programmatic
            // changes during view binding (e.g. when views are recycled). The listener is restored
            // immediately after to ensure only user-initiated changes trigger the callback.
            toggle.setOnCheckedChangeListener(null);
            toggle.setChecked(model.get(ExtensionsMenuItemProperties.SITE_ACCESS_TOGGLE_CHECKED));
            toggle.setOnCheckedChangeListener(
                    model.get(ExtensionsMenuItemProperties.SITE_ACCESS_TOGGLE_ON_CLICK));
        } else if (key == ExtensionsMenuItemProperties.SITE_ACCESS_TOGGLE_ON_CLICK) {
            CompoundButton toggle = view.findViewById(R.id.extensions_menu_item_toggle);
            toggle.setOnCheckedChangeListener(
                    model.get(ExtensionsMenuItemProperties.SITE_ACCESS_TOGGLE_ON_CLICK));
        } else if (key == ExtensionsMenuItemProperties.SITE_ACCESS_TOGGLE_STATUS) {
            int status = model.get(ExtensionsMenuItemProperties.SITE_ACCESS_TOGGLE_STATUS);
            CompoundButton toggle = view.findViewById(R.id.extensions_menu_item_toggle);
            toggle.setVisibility(status == Status.HIDDEN ? View.GONE : View.VISIBLE);
            toggle.setEnabled(status == Status.ENABLED);
            // Force the view to be focusable for accessibility even when disabled,
            // so screen readers can navigate to it.
            toggle.setAccessibilityDelegate(sForceFocusableDelegate);
        } else if (key == ExtensionsMenuItemProperties.SITE_ACCESS_TOGGLE_TOOLTIP) {
            CompoundButton toggle = view.findViewById(R.id.extensions_menu_item_toggle);
            toggle.setTooltipText(
                    model.get(ExtensionsMenuItemProperties.SITE_ACCESS_TOGGLE_TOOLTIP));
        } else if (key == ExtensionsMenuItemProperties.SITE_PERMISSIONS_BUTTON_ACCESSIBLE_NAME) {
            view.findViewById(R.id.extensions_menu_item_site_permissions_layout)
                    .setContentDescription(
                            model.get(
                                    ExtensionsMenuItemProperties
                                            .SITE_PERMISSIONS_BUTTON_ACCESSIBLE_NAME));
        } else if (key == ExtensionsMenuItemProperties.SITE_PERMISSIONS_BUTTON_ON_CLICK) {
            // Set the listener to handle navigation to the site permissions page.
            view.findViewById(R.id.extensions_menu_item_site_permissions_layout)
                    .setOnClickListener(
                            model.get(
                                    ExtensionsMenuItemProperties.SITE_PERMISSIONS_BUTTON_ON_CLICK));
        } else if (key == ExtensionsMenuItemProperties.SITE_PERMISSIONS_BUTTON_STATUS) {
            int status = model.get(ExtensionsMenuItemProperties.SITE_PERMISSIONS_BUTTON_STATUS);
            View layout = view.findViewById(R.id.extensions_menu_item_site_permissions_layout);
            View icon = view.findViewById(R.id.extensions_menu_item_site_permissions_icon);
            View enterpriseIcon =
                    view.findViewById(R.id.extensions_menu_item_site_permissions_enterprise_icon);

            layout.setVisibility(View.VISIBLE);
            boolean isEnabled = status == Status.ENABLED;
            layout.setEnabled(isEnabled);
            icon.setEnabled(isEnabled);
            enterpriseIcon.setEnabled(isEnabled);

            boolean isEnterprise = model.get(ExtensionsMenuItemProperties.IS_ENTERPRISE);
            boolean shouldHideArrow = (status == Status.HIDDEN) || (status == Status.DISABLED);
            if (shouldHideArrow) {
                icon.setVisibility(View.GONE);
            } else {
                icon.setVisibility(isEnterprise ? View.GONE : View.VISIBLE);
            }
            enterpriseIcon.setVisibility(isEnterprise ? View.VISIBLE : View.GONE);

            // Force the view to be focusable for accessibility even when disabled,
            // so screen readers can navigate to it.
            layout.setAccessibilityDelegate(sForceFocusableDelegate);
        } else if (key == ExtensionsMenuItemProperties.SITE_PERMISSIONS_BUTTON_TEXT) {
            TextView button = view.findViewById(R.id.extensions_menu_item_site_permissions_button);
            button.setText(model.get(ExtensionsMenuItemProperties.SITE_PERMISSIONS_BUTTON_TEXT));
        } else if (key == ExtensionsMenuItemProperties.SITE_PERMISSIONS_BUTTON_TOOLTIP) {
            View layout = view.findViewById(R.id.extensions_menu_item_site_permissions_layout);
            layout.setTooltipText(
                    model.get(ExtensionsMenuItemProperties.SITE_PERMISSIONS_BUTTON_TOOLTIP));
        } else if (key == ExtensionsMenuItemProperties.IS_ENTERPRISE) {
            boolean isEnterprise = model.get(ExtensionsMenuItemProperties.IS_ENTERPRISE);
            int status = model.get(ExtensionsMenuItemProperties.SITE_PERMISSIONS_BUTTON_STATUS);
            View icon = view.findViewById(R.id.extensions_menu_item_site_permissions_icon);
            View enterpriseIcon =
                    view.findViewById(R.id.extensions_menu_item_site_permissions_enterprise_icon);

            boolean shouldHideArrow = (status == Status.HIDDEN) || (status == Status.DISABLED);
            if (shouldHideArrow) {
                icon.setVisibility(View.GONE);
            } else {
                icon.setVisibility(isEnterprise ? View.GONE : View.VISIBLE);
            }
            enterpriseIcon.setVisibility(isEnterprise ? View.VISIBLE : View.GONE);
        }
    }
}
