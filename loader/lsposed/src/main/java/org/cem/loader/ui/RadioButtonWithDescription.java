// Copyright 2016 The Chromium Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.
//
// Ported from Chromium M159
// components/browser_ui/widget/android/java/src/org/chromium/components/browser_ui/widget/RadioButtonWithDescription.java.
// The containment/style plumbing and TextViewWithLeading/ClickableSpans are
// replaced by framework TextViews; the public behaviour (checked state,
// exclusive group membership, description visibility, disabled propagation)
// is upstream's. Custom attributes primaryText/descriptionText are declared in
// res/values/attrs.xml with the upstream names.

package org.cem.loader.ui;

import android.content.Context;
import android.content.res.TypedArray;
import android.util.AttributeSet;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.ImageView;
import android.widget.RadioButton;
import android.widget.RelativeLayout;
import android.widget.TextView;

import org.cem.loader.R;

import java.util.List;

/**
 * A RadioButton with a primary and descriptive text to the right.
 *
 * <p>The radio button is designed to be contained in a group, with
 * {@link RadioButtonWithDescriptionLayout} as the parent view.
 */
public class RadioButtonWithDescription extends RelativeLayout implements View.OnClickListener {
    /** Interface to listen to radio button changes. */
    public interface ButtonCheckedStateChangedListener {
        void onButtonCheckedStateChanged(RadioButtonWithDescription checkedRadioButton);
    }

    private RadioButton mRadioButton;
    private ImageView mIcon;
    private TextView mPrimary;
    private TextView mDescription;

    private ButtonCheckedStateChangedListener mButtonCheckedStateChangedListener;
    private List<RadioButtonWithDescription> mGroup;

    public RadioButtonWithDescription(Context context, AttributeSet attrs) {
        super(context, attrs);
        LayoutInflater.from(context).inflate(getLayoutResource(), this, true);

        mRadioButton = findViewById(R.id.radio_button);
        mIcon = findViewById(R.id.icon);
        mPrimary = findViewById(R.id.primary);
        mDescription = findViewById(R.id.description);

        if (attrs != null) applyAttributes(attrs);

        // We want RadioButtonWithDescription to handle the clicks itself.
        setOnClickListener(this);
        // Make it focusable for navigation via key events (tab/up/down keys)
        // with Bluetooth keyboard. See: crbug.com/936143
        setFocusable(true);
    }

    /** Returns the layout resource used for inflating this view. */
    protected int getLayoutResource() {
        return R.layout.radio_button_with_description;
    }

    /** Applies the customized AttributeSet to the current view. */
    protected void applyAttributes(AttributeSet attrs) {
        TypedArray a =
                getContext()
                        .getTheme()
                        .obtainStyledAttributes(
                                attrs, R.styleable.RadioButtonWithDescription, 0, 0);

        String primaryText = a.getString(R.styleable.RadioButtonWithDescription_primaryText);
        if (primaryText != null) mPrimary.setText(primaryText);

        String descriptionText =
                a.getString(R.styleable.RadioButtonWithDescription_descriptionText);
        if (descriptionText != null) {
            mDescription.setText(descriptionText);
            mDescription.setVisibility(View.VISIBLE);
        } else {
            ((LayoutParams) mPrimary.getLayoutParams()).addRule(RelativeLayout.CENTER_VERTICAL);
        }

        int primaryAppearance =
                a.getResourceId(
                        R.styleable.RadioButtonWithDescription_primaryTextAppearance, 0);
        if (primaryAppearance != 0) mPrimary.setTextAppearance(primaryAppearance);

        int descriptionAppearance =
                a.getResourceId(
                        R.styleable.RadioButtonWithDescription_descriptionTextAppearance, 0);
        if (descriptionAppearance != 0) mDescription.setTextAppearance(descriptionAppearance);

        a.recycle();
    }

    @Override
    public void onClick(View v) {
        setChecked(true);

        if (mButtonCheckedStateChangedListener != null) {
            mButtonCheckedStateChangedListener.onButtonCheckedStateChanged(this);
        }
    }

    /** Sets the text shown in the primary section. */
    public void setPrimaryText(CharSequence text) {
        mPrimary.setText(text);
    }

    /** @return The text shown in the primary section. */
    public CharSequence getPrimaryText() {
        return mPrimary.getText();
    }

    /** Sets the text shown in the description section. */
    public void setDescriptionText(CharSequence text) {
        mDescription.setText(text);
        if (text == null || text.length() == 0) {
            ((LayoutParams) mPrimary.getLayoutParams()).addRule(RelativeLayout.CENTER_VERTICAL);
            mDescription.setVisibility(View.GONE);
        } else {
            ((LayoutParams) mPrimary.getLayoutParams()).removeRule(RelativeLayout.CENTER_VERTICAL);
            mDescription.setVisibility(View.VISIBLE);
        }
    }

    /** @return The text shown in the description section. */
    public CharSequence getDescriptionText() {
        return mDescription.getText();
    }

    /** Returns true if checked. */
    public boolean isChecked() {
        return mRadioButton.isChecked();
    }

    /**
     * Sets the checked status, and retains focus on this view after the radio button is checked.
     *
     * <p>If the radio button is inside a radio button group and going to be checked, the rest of
     * the radio buttons in the group will be set to unchecked.
     */
    public void setChecked(boolean checked) {
        if (mGroup != null && checked) {
            for (RadioButtonWithDescription button : mGroup) {
                if (button != this) button.setCheckedWithoutFocusChange(false);
            }
        }
        mRadioButton.setChecked(checked);
        // Retain focus on RadioButtonWithDescription after radio button is checked.
        // Otherwise focus is lost. This is required for Bluetooth keyboard navigation.
        // See: crbug.com/936143
        if (checked) requestFocus();
    }

    private void setCheckedWithoutFocusChange(boolean checked) {
        mRadioButton.setChecked(checked);
    }

    public void setOnCheckedChangeListener(ButtonCheckedStateChangedListener listener) {
        mButtonCheckedStateChangedListener = listener;
    }

    /**
     * Sets the group of RadioButtonWithDescriptions that should be unchecked when this button is
     * checked.
     */
    public void setRadioButtonGroup(List<RadioButtonWithDescription> group) {
        mGroup = group;
    }

    @Override
    public void setEnabled(boolean enabled) {
        super.setEnabled(enabled);

        mDescription.setEnabled(enabled);
        mPrimary.setEnabled(enabled);
        mRadioButton.setEnabled(enabled);
        if (mIcon != null) {
            mIcon.setAlpha(enabled ? 1.0f : 0.5f);
        }
    }
}
