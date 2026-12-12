// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.ui;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.cem.loader.R;
import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Grafts the manifest action buttons into the host toolbar strip.
 *
 * <p>The upstream M159 {@code ExtensionActionListCoordinator} reads pinned
 * actions from {@code ToolbarActionsModel} and paints each icon together with
 * its badge in native {@code IconWithBadgeImageSource}. The official APK has
 * neither the coordinator nor the Chrome UI classes behind it, so this graft
 * keeps the upstream data source (the runtime's real {@code ExtensionAction})
 * and the upstream placement (inside {@code toolbar_buttons}) while the small
 * badge chip is drawn on the Android view that hosts the icon. Badge text and
 * colors come from the runtime; nothing is synthesized locally.
 *
 * <p>Actions with a popup are left inert and logged: the popup surface belongs
 * to G7. Extensions without popup dispatch the real
 * {@code engine.extension.action op=click}, which routes through the runtime's
 * {@code action.onClicked}.
 */
final class ExtensionActionButtons {

    private static final String TAG = "CEM";
    private static final long REFRESH_DELAY_MS = 3_000;
    private static final int MAX_ACTIONS = 4;
    private static final int DEFAULT_BADGE_COLOR = 0xFF0B57D0;
    private static final int BADGE_HEIGHT_DP = 14;
    private static final int BADGE_TEXT_SIZE_SP = 11;

    private static final Map<Activity, ExtensionActionButtons> CONTROLLERS =
            Collections.synchronizedMap(new WeakHashMap<Activity, ExtensionActionButtons>());

    private final Activity activity;
    private final Context ui;
    private final ViewGroup container;
    private final View menuButton;
    private final ExtensionsDataSource source;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final List<View> injected = new ArrayList<>();

    private boolean requestInFlight;

    private final Runnable refreshRunnable = new Runnable() {
        @Override
        public void run() {
            refresh();
            if (!activity.isFinishing() && !activity.isDestroyed()) {
                handler.postDelayed(this, REFRESH_DELAY_MS);
            }
        }
    };

    private ExtensionActionButtons(@NonNull Activity activity, @NonNull Context ui,
                                   @NonNull ViewGroup container, @NonNull View menuButton,
                                   @NonNull ExtensionsDataSource source) {
        this.activity = activity;
        this.ui = ui;
        this.container = container;
        this.menuButton = menuButton;
        this.source = source;
    }

    /**
     * Starts (or refreshes) the action strip for one activity. Idempotent for
     * the activity lifetime; the first call schedules periodic refreshes so
     * badge changes made by the worker become visible without reopening the
     * menu.
     */
    static void attach(@NonNull Activity activity, @NonNull Context ui,
                       @NonNull ViewGroup container, @NonNull View menuButton,
                       @NonNull ExtensionsDataSource source) {
        synchronized (CONTROLLERS) {
            ExtensionActionButtons existing = CONTROLLERS.get(activity);
            if (existing != null) {
                existing.refresh();
                return;
            }
            ExtensionActionButtons controller =
                    new ExtensionActionButtons(activity, ui, container, menuButton, source);
            CONTROLLERS.put(activity, controller);
            controller.refresh();
            controller.handler.postDelayed(controller.refreshRunnable, REFRESH_DELAY_MS);
        }
    }

    private void refresh() {
        if (requestInFlight || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        requestInFlight = true;
        source.actions(new ExtensionsDataSource.ActionCallback() {
            @Override
            public void onResult(@NonNull List<ExtensionsDataSource.Action> actions,
                                 String error) {
                requestInFlight = false;
                if (activity.isFinishing() || activity.isDestroyed()) {
                    return;
                }
                if (error != null) {
                    Log.w(TAG, "CEM toolbar actions unavailable: " + error);
                    return;
                }
                apply(actions);
            }
        });
    }

    private void apply(@NonNull List<ExtensionsDataSource.Action> actions) {
        for (View view : injected) {
            container.removeView(view);
        }
        injected.clear();

        int menuIndex = container.indexOfChild(menuButton);
        if (menuIndex < 0) {
            Log.i(TAG, "CEM toolbar actions: host menu button detached");
            return;
        }
        int count = 0;
        StringBuilder evidence = new StringBuilder();
        for (ExtensionsDataSource.Action action : actions) {
            if (count >= MAX_ACTIONS) {
                break;
            }
            View view = createActionView(action);
            if (view == null) {
                continue;
            }
            container.addView(view, menuIndex + count, layoutParams());
            injected.add(view);
            count++;
            if (evidence.length() > 0) {
                evidence.append(' ');
            }
            evidence.append(action.id)
                    .append(":badge=")
                    .append(action.badgeText.isEmpty() ? "-" : action.badgeText)
                    .append(action.icon == null ? ":icon=pending" : ":icon=ok");
        }
        if (count > 0) {
            Log.i(TAG, "CEM toolbar actions count=" + count + " " + evidence);
        }
    }

    @Nullable
    private View createActionView(@NonNull final ExtensionsDataSource.Action action) {
        if (action.icon == null && !action.badgeText.isEmpty()) {
            // Wait for IconImage instead of pairing a badge with a placeholder.
            return null;
        }
        final FrameLayout frame = new FrameLayout(ui);
        ImageButton button = new ImageButton(ui);
        if (action.icon != null) {
            button.setImageBitmap(action.icon);
        } else {
            button.setImageDrawable(ui.getResources().getDrawable(
                    R.drawable.chrome_extension, ui.getTheme()));
        }
        button.setScaleType(ImageButton.ScaleType.CENTER);
        button.setBackground(selectableItemBackground(ui));
        button.setContentDescription(action.title);
        button.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (action.hasPopup) {
                    // Upstream shows the extension popup here; the popup page
                    // surface is G7. Do not dispatch onClicked for an action
                    // that declares a popup.
                    Log.i(TAG, "CEM toolbar action has popup; popup surface pending id="
                            + action.id);
                    return;
                }
                source.clickAction(action.id, new ExtensionsDataSource.ToggleCallback() {
                    @Override
                    public void onResult(boolean ok, String error) {
                        Log.i(TAG, "CEM toolbar action click id=" + action.id
                                + " ok=" + ok
                                + (error == null ? "" : " error=" + error));
                        refresh();
                    }
                });
            }
        });
        frame.addView(button, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        if (!action.badgeText.isEmpty()) {
            TextView badge = new TextView(ui);
            badge.setText(action.badgeText);
            badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, BADGE_TEXT_SIZE_SP);
            badge.setTextColor(action.hasBadgeTextColor
                    ? action.badgeTextColor : Color.WHITE);
            badge.setGravity(Gravity.CENTER);
            badge.setPadding(dp(2), 0, dp(2), 0);
            GradientDrawable background = new GradientDrawable();
            background.setCornerRadius(dp(4));
            background.setColor(action.hasBadgeBackgroundColor
                    ? action.badgeBackgroundColor : DEFAULT_BADGE_COLOR);
            badge.setBackground(background);
            badge.setContentDescription(action.badgeText);
            FrameLayout.LayoutParams badgeParams = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(BADGE_HEIGHT_DP),
                    Gravity.TOP | Gravity.END);
            badgeParams.topMargin = dp(4);
            badgeParams.rightMargin = dp(2);
            frame.addView(badge, badgeParams);
        }
        return frame;
    }

    private ViewGroup.LayoutParams layoutParams() {
        int width = dimen("toolbar_button_width", dp(48));
        if (container instanceof LinearLayout) {
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    width, ViewGroup.LayoutParams.MATCH_PARENT);
            params.gravity = Gravity.CENTER_VERTICAL;
            return params;
        }
        return new ViewGroup.LayoutParams(width, ViewGroup.LayoutParams.MATCH_PARENT);
    }

    @Nullable
    private static Drawable selectableItemBackground(@NonNull Context context) {
        TypedValue value = new TypedValue();
        boolean resolved = context.getTheme().resolveAttribute(
                android.R.attr.selectableItemBackgroundBorderless, value, true);
        if (!resolved || value.resourceId == 0) {
            return null;
        }
        try {
            return context.getDrawable(value.resourceId);
        } catch (Throwable t) {
            return null;
        }
    }

    private int dimen(@NonNull String name, int fallback) {
        try {
            int id = activity.getResources().getIdentifier(
                    name, "dimen", activity.getPackageName());
            if (id != 0) {
                int px = activity.getResources().getDimensionPixelSize(id);
                if (px > 0) {
                    return px;
                }
            }
        } catch (Throwable t) {
            // Fall through to the dp fallback.
        }
        return fallback;
    }

    private int dp(int value) {
        return Math.round(value * ui.getResources().getDisplayMetrics().density);
    }
}
