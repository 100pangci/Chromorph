// Copyright 2022 The Android Open Source Project
// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: Apache-2.0 AND GPL-3.0-or-later
//
// Ported from Material Components for Android 1.14.0
// (com.google.android.material.materialswitch.MaterialSwitch), which Chromium
// uses through Widget.BrowserUI.Switch, scaled to 80% like Chrome does
// (@fraction/material_switch_scale_fraction = 0.8).
//
// Why a port: the module is built with only android.jar + the Xposed API on
// its classpath, so com.google.android.material is not available inside the
// injected process. Geometry, color tokens and state selection below are the
// library's M3 defaults (m3_comp_switch_*), including the disabled alphas:
//   track 52x32dp, thumb viewport 32dp, thumb radius 8/12/14dp (unchecked/
//   checked/pressed), thumb center travel 16dp -> 36dp.
// The MaterialSwitch API this menu binds to (CompoundButton checked state,
// setOnCheckedChangeListener, toggle, setEnabled, jumpDrawablesToCurrentState)
// is preserved.

package org.cem.loader.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.animation.PathInterpolator;
import android.widget.CompoundButton;

import org.cem.loader.R;

/** Material 3 switch, scaled to 80% like {@code Widget.BrowserUI.Switch}. */
public final class MaterialSwitch extends CompoundButton {

    private static final float SCALE = 0.8f;
    private static final float TRACK_WIDTH_DP = 52f;
    private static final float TRACK_HEIGHT_DP = 32f;
    private static final float TRACK_CORNER_RADIUS_DP = 16f;
    private static final float OUTLINE_STROKE_DP = 2f;
    private static final float OUTLINE_INSET_DP = 1f;
    private static final float THUMB_CENTER_UNCHECKED_DP = 16f;
    private static final float THUMB_CENTER_CHECKED_DP = 36f;
    private static final float THUMB_RADIUS_UNCHECKED_DP = 8f;
    private static final float THUMB_RADIUS_CHECKED_DP = 12f;
    private static final float THUMB_RADIUS_PRESSED_DP = 14f;
    /** m3_sys_motion_duration_medium1 in MaterialSwitch is 300ms; the spring
     *  path makes the visible travel complete earlier. */
    private static final long ANIMATION_DURATION_MS = 220;

    private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF mTrack = new RectF();
    private final float mDensity;

    private final int mColorPrimary;
    private final int mColorOnPrimary;
    private final int mColorPrimaryContainer;
    private final int mColorSurface;
    private final int mColorSurfaceContainerHighest;
    private final int mColorOnSurface;
    private final int mColorOnSurfaceVariant;
    private final int mColorOutline;

    private float mFraction;
    private boolean mPressedState;
    private ValueAnimator mAnimator;

    public MaterialSwitch(Context context) {
        this(context, null);
    }

    public MaterialSwitch(Context context, AttributeSet attrs) {
        super(context, attrs);
        mDensity = getResources().getDisplayMetrics().density;
        mColorPrimary = context.getColor(R.color.extensions_menu_color_primary);
        mColorOnPrimary = context.getColor(R.color.extensions_menu_color_on_primary);
        mColorPrimaryContainer =
                context.getColor(R.color.extensions_menu_color_primary_container);
        mColorSurface = context.getColor(R.color.extensions_menu_color_surface);
        mColorSurfaceContainerHighest =
                context.getColor(R.color.extensions_menu_color_surface_container_highest);
        mColorOnSurface = context.getColor(R.color.extensions_menu_color_on_surface);
        mColorOnSurfaceVariant =
                context.getColor(R.color.extensions_menu_color_on_surface_variant);
        mColorOutline = context.getColor(R.color.extensions_menu_color_outline);
        mFraction = isChecked() ? 1f : 0f;
        // The framework CompoundButton style would otherwise install a button
        // background; MaterialSwitch draws its own track and has no background
        // (Chrome's preference_switch.xml also sets @null).
        setBackground(null);
    }

    @Override
    public void setChecked(boolean checked) {
        boolean changed = isChecked() != checked;
        super.setChecked(checked);
        if (changed || mFraction != (checked ? 1f : 0f)) {
            animateTo(checked ? 1f : 0f);
        }
    }

    @Override
    public void jumpDrawablesToCurrentState() {
        super.jumpDrawablesToCurrentState();
        if (mAnimator != null) {
            mAnimator.cancel();
            mAnimator = null;
        }
        mFraction = isChecked() ? 1f : 0f;
        invalidate();
    }

    private void animateTo(float target) {
        if (mAnimator != null) {
            mAnimator.cancel();
            mAnimator = null;
        }
        if (!isShown() || !isLaidOut()) {
            // First binding happens before the popup is attached; MaterialSwitch
            // also settles without a visible transition there.
            mFraction = target;
            invalidate();
            return;
        }
        ValueAnimator animator = ValueAnimator.ofFloat(mFraction, target);
        animator.setDuration(ANIMATION_DURATION_MS);
        animator.setInterpolator(new PathInterpolator(0.2f, 0f, 0f, 1f));
        animator.addUpdateListener(animation -> {
            mFraction = (float) animation.getAnimatedValue();
            invalidate();
        });
        animator.start();
        mAnimator = animator;
    }

    @Override
    protected void drawableStateChanged() {
        super.drawableStateChanged();
        boolean pressed = isPressed();
        if (pressed != mPressedState) {
            mPressedState = pressed;
            invalidate();
        }
    }

    @Override
    protected synchronized void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = resolveSize(Math.round(TRACK_WIDTH_DP * mDensity), widthMeasureSpec);
        int height = resolveSize(Math.round(48f * mDensity), heightMeasureSpec);
        setMeasuredDimension(width, height);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float scale = SCALE * mDensity;
        float trackWidth = TRACK_WIDTH_DP * scale;
        float trackHeight = TRACK_HEIGHT_DP * scale;
        float radius = TRACK_CORNER_RADIUS_DP * scale;
        float cx = getWidth() / 2f;
        float cy = getHeight() / 2f;
        mTrack.set(cx - trackWidth / 2f, cy - trackHeight / 2f,
                cx + trackWidth / 2f, cy + trackHeight / 2f);

        boolean enabled = isEnabled();
        boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;

        // Track: M3 crossfades the unselected and selected tint lists; blending
        // the two resolved colors by the thumb fraction matches the end states.
        int trackColor;
        if (!enabled) {
            // mtrl_switch_track_tint: colorOnSurface 12% when checked,
            // colorSurfaceContainerHighest 12% when unchecked.
            trackColor = withAlpha(
                    isChecked() ? mColorOnSurface : mColorSurfaceContainerHighest, 0.12f);
        } else {
            trackColor = blend(mColorSurfaceContainerHighest, mColorPrimary, mFraction);
        }
        mPaint.setStyle(Paint.Style.FILL);
        mPaint.setColor(trackColor);
        canvas.drawRoundRect(mTrack, radius, radius, mPaint);

        // Track outline (mtrl_switch_track_decoration): invisible when checked.
        float outlineAlpha = (1f - mFraction);
        if (!enabled) {
            outlineAlpha = 0.12f * (1f - mFraction);
        }
        if (outlineAlpha > 0f) {
            float inset = OUTLINE_INSET_DP * scale;
            mPaint.setStyle(Paint.Style.STROKE);
            mPaint.setStrokeWidth(OUTLINE_STROKE_DP * scale);
            mPaint.setColor(withAlpha(enabled ? mColorOutline : mColorOnSurface, outlineAlpha));
            RectF outline = new RectF(mTrack);
            outline.inset(inset, inset);
            canvas.drawRoundRect(outline, radius - inset, radius - inset, mPaint);
        }

        // Thumb: 8dp -> 12dp radius on check, 14dp while pressed.
        float thumbRadius = THUMB_RADIUS_UNCHECKED_DP
                + (THUMB_RADIUS_CHECKED_DP - THUMB_RADIUS_UNCHECKED_DP) * mFraction;
        if (mPressedState && enabled) {
            thumbRadius = THUMB_RADIUS_PRESSED_DP;
        }
        thumbRadius *= scale;
        float center = THUMB_CENTER_UNCHECKED_DP
                + (THUMB_CENTER_CHECKED_DP - THUMB_CENTER_UNCHECKED_DP) * mFraction;
        center *= scale;
        float thumbX = rtl ? mTrack.right - center : mTrack.left + center;
        int thumbColor;
        if (!enabled) {
            thumbColor = isChecked()
                    ? mColorSurface
                    : withAlpha(mColorOnSurface, 0.38f);
        } else if (mPressedState) {
            thumbColor = isChecked() ? mColorPrimaryContainer : mColorOnSurfaceVariant;
        } else {
            thumbColor = blend(mColorOutline, mColorOnPrimary, mFraction);
        }
        mPaint.setStyle(Paint.Style.FILL);
        mPaint.setColor(thumbColor);
        canvas.drawCircle(thumbX, cy, thumbRadius, mPaint);
    }

    private static int blend(int from, int to, float fraction) {
        float inverse = 1f - fraction;
        return Color.argb(
                Math.round(Color.alpha(from) * inverse + Color.alpha(to) * fraction),
                Math.round(Color.red(from) * inverse + Color.red(to) * fraction),
                Math.round(Color.green(from) * inverse + Color.green(to) * fraction),
                Math.round(Color.blue(from) * inverse + Color.blue(to) * fraction));
    }

    private static int withAlpha(int color, float alpha) {
        return (color & 0x00FFFFFF) | (Math.round(255f * alpha) << 24);
    }
}
