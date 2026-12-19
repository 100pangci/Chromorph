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
import android.view.ViewParent;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.cem.loader.R;
import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;
import org.cem.loader.host.HostTabBridge;
import org.cem.loader.host.HostTabContext;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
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
 * <p>Actions with a popup open the runtime's real popup WebContents through
 * {@link ExtensionPopupWindow}; the page is rendered by the runtime's
 * extension renderer into a host Surface. Actions without a popup dispatch the
 * real {@code engine.extension.action op=click}, which routes through the
 * runtime's {@code action.onClicked}.
 */
final class ExtensionActionButtons {

    private static final String TAG = "CEM";
    /**
     * The poll is the compatibility fallback for the host's missing upstream
     * action observers; every user-visible change (pin/unpin, click, menu
     * mutation) refreshes immediately through {@link #notifyStateChanged()}.
     * Failures back off exponentially up to {@link #MAX_REFRESH_DELAY_MS}, so a
     * detached engine does not turn into an unbounded retry loop, and a
     * successful answer resets the cadence.
     */
    private static final long REFRESH_DELAY_MS = 3_000;
    private static final long MAX_REFRESH_DELAY_MS = 60_000;
    /**
     * Upstream {@code ExtensionActionListMediator} only shows as many pinned
     * actions as fit in the width the toolbar grants it
     * ({@code availableWidth / toolbar_button_width}); the rest stay
     * reachable through the extensions menu. The graft reserves this much of
     * the omnibox before deciding, so original host buttons and the URL bar
     * are never squeezed by extension actions.
     */
    private static final int MIN_URL_WIDTH_DP = 120;
    private static final int DEFAULT_BADGE_COLOR = 0xFF0B57D0;
    private static final int BADGE_HEIGHT_DP = 14;
    private static final int BADGE_TEXT_SIZE_SP = 11;

    /**
     * Controllers by activity. The value is weak as well: the controller holds
     * the activity, its toolbar container and its views, so a strong value
     * would keep the weak key reachable and the activity would never be
     * collected. Explicit release happens in {@link #detach(Activity)} and when
     * the container leaves the window.
     */
    private static final Map<Activity, WeakReference<ExtensionActionButtons>> CONTROLLERS =
            Collections.synchronizedMap(
                    new WeakHashMap<Activity, WeakReference<ExtensionActionButtons>>());

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private final Activity activity;
    private final Context ui;
    private final ViewGroup container;
    private final View menuButton;
    private final ExtensionsDataSource source;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final List<View> injected = new ArrayList<>();
    /** Toolbar button currently showing each action, used as popup anchor. */
    private final Map<String, View> actionViews = new HashMap<>();

    private final ToolbarRefresh pending = new ToolbarRefresh();
    /** Tab/document identity captured when the in-flight request started. */
    private @Nullable HostTabContext requestContext;
    /** Consecutive failed action reads; drives the bounded poll backoff. */
    private int consecutiveFailures;
    /** True while the toolbar container is detached from the window. */
    private boolean paused;
    /** The action's popup currently open in this activity, or null. */
    private @Nullable ExtensionPopupWindow openPopup;
    /**
     * Signature of the last applied action list. The toolbar refreshes every
     * few seconds; rebuilding identical buttons would detach an open popup's
     * anchor and flicker the strip, so an unchanged list is a no-op.
     */
    private String lastSignature;

    /** Runs one scheduled refresh; rescheduling happens from its result. */
    private final Runnable refreshRunnable = new Runnable() {
        @Override
        public void run() {
            refresh();
        }
    };

    /**
     * Stops the poll and closes the popup while the strip is out of the
     * window, and resumes on reattach. Chrome's toolbar can leave the
     * hierarchy (layout swaps, activity teardown) without any lifecycle method
     * running, so the view tree itself is the reliable signal here.
     */
    private final View.OnAttachStateChangeListener attachListener =
            new View.OnAttachStateChangeListener() {
                @Override
                public void onViewAttachedToWindow(View v) {
                    if (!paused) {
                        return;
                    }
                    paused = false;
                    refresh();
                }

                @Override
                public void onViewDetachedFromWindow(View v) {
                    pause();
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
            WeakReference<ExtensionActionButtons> ref = CONTROLLERS.get(activity);
            ExtensionActionButtons existing = ref == null ? null : ref.get();
            if (existing != null && existing.container == container) {
                existing.refresh();
                return;
            }
            ExtensionActionButtons controller =
                    new ExtensionActionButtons(activity, ui, container, menuButton, source);
            CONTROLLERS.put(activity, new WeakReference<>(controller));
            container.addOnAttachStateChangeListener(controller.attachListener);
            controller.paused = !container.isAttachedToWindow();
            if (!controller.paused) {
                controller.refresh();
            }
        }
    }

    /**
     * Stops one activity's controller explicitly (activity destruction). The
     * weak map would eventually release it, but the poll and an open popup are
     * freed here without waiting for GC.
     */
    static void detach(@NonNull Activity activity) {
        ExtensionActionButtons controller = null;
        synchronized (CONTROLLERS) {
            WeakReference<ExtensionActionButtons> ref = CONTROLLERS.remove(activity);
            if (ref != null) {
                controller = ref.get();
            }
        }
        if (controller == null) {
            return;
        }
        controller.paused = true;
        controller.handler.removeCallbacksAndMessages(null);
        controller.container.removeOnAttachStateChangeListener(controller.attachListener);
        if (controller.openPopup != null) {
            controller.openPopup.close();
            controller.openPopup = null;
        }
    }

    /**
     * Refreshes every live toolbar immediately. Called after an observed
     * extension-state change (pin/unpin, action click, menu mutation) so the
     * strip does not wait for the compatibility poll.
     */
    static void notifyStateChanged() {
        Runnable task = new Runnable() {
            @Override
            public void run() {
                List<ExtensionActionButtons> live = new ArrayList<>();
                synchronized (CONTROLLERS) {
                    for (WeakReference<ExtensionActionButtons> ref
                            : CONTROLLERS.values()) {
                        ExtensionActionButtons controller = ref.get();
                        if (controller != null) {
                            live.add(controller);
                        }
                    }
                }
                for (ExtensionActionButtons controller : live) {
                    controller.refresh();
                }
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run();
        } else {
            MAIN.post(task);
        }
    }

    private void pause() {
        paused = true;
        handler.removeCallbacks(refreshRunnable);
        if (openPopup != null) {
            openPopup.close();
            openPopup = null;
        }
    }

    private void refresh() {
        if (paused || activity.isFinishing() || activity.isDestroyed() || !pending.begin()) {
            return;
        }
        handler.removeCallbacks(refreshRunnable);
        requestContext = HostTabBridge.activeTabContext();
        source.actions(new ExtensionsDataSource.ActionCallback() {
            @Override
            public void onResult(@NonNull List<ExtensionsDataSource.Action> actions,
                                 String error) {
                boolean currentRead = pending.finish();
                HostTabContext captured = requestContext;
                requestContext = null;
                if (paused || activity.isFinishing() || activity.isDestroyed()) {
                    return;
                }
                if (!currentRead) {
                    refresh();
                    return;
                }
                if (error != null) {
                    consecutiveFailures++;
                    Log.w(TAG, "CEM toolbar actions unavailable: " + error);
                    scheduleNextRefresh();
                    return;
                }
                // The answer was computed for one tab document. If Chrome
                // committed a new document while it was in flight, painting it
                // would show the previous document's state; ask again for the
                // current one instead.
                HostTabContext current = HostTabBridge.activeTabContext();
                if (captured == null || current == null) {
                    // No document identity: the answer cannot be tied to the
                    // tab it was requested for, so it is not painted.
                    Log.w(TAG, "CEM toolbar actions dropped: no tab identity");
                    scheduleNextRefresh();
                    return;
                }
                if (captured.documentIdentity(current)
                        == HostTabContext.Identity.DIFFERENT) {
                    refresh();
                    return;
                }
                consecutiveFailures = 0;
                apply(actions);
                scheduleNextRefresh();
            }
        });
    }

    private void scheduleNextRefresh() {
        handler.removeCallbacks(refreshRunnable);
        if (paused || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        long delay = REFRESH_DELAY_MS << Math.min(consecutiveFailures, 4);
        handler.postDelayed(refreshRunnable, Math.min(delay, MAX_REFRESH_DELAY_MS));
    }

    private void apply(@NonNull List<ExtensionsDataSource.Action> actions) {
        if (openPopup != null) {
            // Rebuilding the strip would remove the open (or still loading)
            // popup's anchor and dismiss it. Defer badge/icon updates until
            // the popup closes, unless its own action disappeared
            // (uninstall/disable).
            String openAction = openPopup.actionId();
            boolean stillPresent = false;
            for (ExtensionsDataSource.Action action : actions) {
                if (action.id.equals(openAction)) {
                    stillPresent = true;
                    break;
                }
            }
            if (stillPresent) {
                return;
            }
            openPopup.close();
        }
        // The same ordered preference can have a different visible prefix
        // after a layout change. Do not count our existing views twice.
        int capacity = inlineCapacity(actions.size());
        String signature = capacity + "/" + signature(actions);
        if (signature.equals(lastSignature) && !injected.isEmpty()) {
            return;
        }
        lastSignature = signature;
        for (View view : injected) {
            container.removeView(view);
        }
        injected.clear();
        actionViews.clear();

        int menuIndex = container.indexOfChild(menuButton);
        if (menuIndex < 0) {
            Log.i(TAG, "CEM toolbar actions: host menu button detached");
            return;
        }
        // Upstream's ActionListWidthConsumer gives the action list the width
        // left over after the URL bar and the higher-priority toolbar buttons.
        // The graft has no ToolbarLayout width consumer chain, so it derives
        // the same bound from the strip's real measured children.
        int count = 0;
        int skippedForIcon = 0;
        StringBuilder evidence = new StringBuilder();
        for (ExtensionsDataSource.Action action : actions) {
            if (count >= capacity) {
                break;
            }
            View view = createActionView(action);
            if (view == null) {
                skippedForIcon++;
                continue;
            }
            // The extensions entry must stay directly to the right of the
            // host's "+" new-tab button, so actions are appended after the
            // entry (matching upstream's entry-then-actions order), not
            // between "+" and the entry.
            container.addView(view, menuIndex + 1 + count, layoutParams());
            injected.add(view);
            actionViews.put(action.id, view);
            count++;
            if (evidence.length() > 0) {
                evidence.append(' ');
            }
            evidence.append(action.id)
                    .append(":badge=")
                    .append(action.badgeText.isEmpty() ? "-" : action.badgeText)
                    .append(action.icon == null ? ":icon=pending" : ":icon=ok");
        }
        int hidden = actions.size() - count - skippedForIcon;
        if (count > 0 || hidden > 0) {
            Log.i(TAG, "CEM toolbar actions count=" + count
                    + " capacity=" + capacity
                    + " hidden=" + hidden
                    + (evidence.length() == 0 ? "" : " " + evidence));
        }
    }

    /**
     * Number of action buttons that still leave the omnibox at least
     * {@link #MIN_URL_WIDTH_DP} and the host's own left button room. Reads the
     * strip's current children after this controller's views were detached, so
     * the result follows the real host layout instead of a fixed count.
     */
    private int inlineCapacity(int actionCount) {
        int buttonWidth = dimen("toolbar_button_width", dp(48));
        if (buttonWidth <= 0) {
            return 0;
        }
        int screenWidth = activity.getResources().getDisplayMetrics().widthPixels;
        int used = 0;
        StringBuilder children = new StringBuilder();
        for (int i = 0; i < container.getChildCount(); i++) {
            View child = container.getChildAt(i);
            if (injected.contains(child)) {
                continue;
            }
            int width = outerWidth(child, buttonWidth);
            used += width;
            String name = "?";
            try {
                int id = child.getId();
                if (id != View.NO_ID) {
                    name = child.getResources().getResourceEntryName(id);
                }
            } catch (Throwable ignored) {
                // Keep the placeholder for an unnamed child.
            }
            children.append(name).append('=').append(width).append(' ');
        }
        Log.i(TAG, "CEM toolbar action children: " + children);
        int leftReserve = siblingWidth(container, "home_button");
        if (leftReserve <= 0) {
            leftReserve = buttonWidth;
        }
        int minUrl = dp(MIN_URL_WIDTH_DP);
        int budget = screenWidth - leftReserve - used - minUrl;
        Log.i(TAG, "CEM toolbar action capacity: screen=" + screenWidth
                + " left=" + leftReserve + " used=" + used
                + " minUrl=" + minUrl + " button=" + buttonWidth
                + " budget=" + budget);
        if (budget < buttonWidth) {
            return 0;
        }
        return Math.min(actionCount, budget / buttonWidth);
    }

    /** Width including horizontal margins, or a stable estimate while unmeasured. */
    private static int outerWidth(@NonNull View view, int fallback) {
        if (view.getVisibility() != View.VISIBLE) {
            // Host stubs (e.g. signin_button_stub) stay in the strip as GONE
            // children; they must not consume the action-list budget.
            return 0;
        }
        int width = view.getWidth();
        if (width <= 0) {
            width = fallback;
        }
        ViewGroup.LayoutParams params = view.getLayoutParams();
        if (params instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams margins = (ViewGroup.MarginLayoutParams) params;
            width += Math.max(0, margins.leftMargin) + Math.max(0, margins.rightMargin);
        }
        return width;
    }

    /** Width of a direct sibling identified by its host resource entry name. */
    private static int siblingWidth(@NonNull View view, @NonNull String entryName) {
        ViewParent parent = view.getParent();
        if (!(parent instanceof ViewGroup)) {
            return 0;
        }
        ViewGroup group = (ViewGroup) parent;
        for (int i = 0; i < group.getChildCount(); i++) {
            View sibling = group.getChildAt(i);
            try {
                int id = sibling.getId();
                if (id != View.NO_ID && entryName.equals(
                        sibling.getResources().getResourceEntryName(id))) {
                    return outerWidth(sibling, 0);
                }
            } catch (Throwable ignored) {
                // A sibling without a host resource id cannot match.
            }
        }
        return 0;
    }

    /**
     * Opens (or toggles) the popup of {@code actionId} from outside the strip,
     * e.g. from an extensions-menu row that represents a hidden action. The
     * inline button is used as anchor when the action still fits; otherwise
     * the caller's fallback anchor (the extensions entry) is.
     */
    static void openActionPopup(@NonNull Activity activity, @NonNull View fallbackAnchor,
                                @NonNull String actionId) {
        ExtensionActionButtons controller = null;
        synchronized (CONTROLLERS) {
            WeakReference<ExtensionActionButtons> ref = CONTROLLERS.get(activity);
            if (ref != null) {
                controller = ref.get();
            }
        }
        if (controller == null) {
            Log.i(TAG, "CEM action popup: no toolbar controller for " + actionId);
            return;
        }
        View anchor = controller.actionViews.get(actionId);
        controller.togglePopup(actionId, anchor != null ? anchor : fallbackAnchor);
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
            Drawable fallback = ui.getResources().getDrawable(
                    R.drawable.chrome_extension, ui.getTheme());
            ExtensionToolbarInjector.applyHostIconTint(activity, fallback);
            button.setImageDrawable(fallback);
        }
        button.setScaleType(ImageButton.ScaleType.CENTER);
        button.setBackground(ExtensionToolbarInjector.selectableItemBackground(
                activity, ui));
        button.setContentDescription(action.title);
        button.setTooltipText(action.title);
        button.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (action.hasPopup) {
                    // Upstream behavior: a click opens the manifest popup and
                    // does not dispatch action.onClicked. Clicking the same
                    // action while its popup is open closes it.
                    togglePopup(action.id, v);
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

    private void togglePopup(@NonNull String actionId, @NonNull View anchor) {
        ExtensionPopupWindow existing = openPopup;
        if (existing != null) {
            boolean sameAction = actionId.equals(existing.actionId());
            existing.close();
            openPopup = null;
            if (sameAction) {
                return;
            }
        }
        openPopup = ExtensionPopupWindow.open(activity, ui, anchor, source, actionId,
                new ExtensionPopupWindow.Listener() {
                    @Override
                    public void onClosed(@NonNull ExtensionPopupWindow window) {
                        if (openPopup == window) {
                            openPopup = null;
                        }
                    }
                });
    }

    private static String signature(@NonNull List<ExtensionsDataSource.Action> actions) {
        StringBuilder builder = new StringBuilder();
        for (ExtensionsDataSource.Action action : actions) {
            builder.append(action.id).append('|')
                    .append(action.title).append('|')
                    .append(action.badgeText).append('|')
                    .append(action.hasPopup ? '1' : '0')
                    .append(action.icon == null ? '0' : '1')
                    .append(action.badgeBackgroundColor).append('|')
                    .append(action.badgeTextColor).append('|')
                    .append(action.hasBadgeBackgroundColor ? '1' : '0')
                    .append(action.hasBadgeTextColor ? '1' : '0')
                    .append(';');
        }
        return builder.toString();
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
