// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.ui;

import android.app.Activity;
import android.util.Log;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageButton;
import android.widget.LinearLayout;

import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;

import org.cem.loader.R;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Grafts the upstream extensions toolbar entry into the official host.
 *
 * <p>Placement follows Chrome M159: the entry is a 48dp toolbar button inside
 * the {@code toolbar_buttons} strip, using the upstream
 * {@code chrome_extension} vector. The visual element and placement are ported;
 * the host classes that would normally own the button
 * ({@code ExtensionsToolbarCoordinatorImpl}, {@code ListMenuButton}) are absent
 * from the official APK (see artifacts/HOST_MATRIX_CHROME_158.md), so the
 * button is constructed at runtime and the menu data comes from the loader's
 * IPC data source instead of a JNI bridge.
 *
 * <p>Injection is idempotent per decor view and soft-fails: an activity whose
 * tree has no toolbar (settings, dialogs) is skipped with one diagnostic line
 * and no host-visible error.
 */
public final class ExtensionToolbarInjector {

    private static final String TAG = "CEM";

    /** Marks the injected button so repeated layout passes do not add a second. */
    private static final Object ENTRY_TAG = new Object();

    private static final ExtensionsDataSource DATA_SOURCE = new IpcExtensionsDataSource();

    /** The process-wide engine-backed data source (menu and page entry share it). */
    static ExtensionsDataSource dataSource() {
        return DATA_SOURCE;
    }

    /** Activities already handled, weakly so a destroyed activity is collectable. */
    private static final Map<Activity, Boolean> sHandled =
            Collections.synchronizedMap(new WeakHashMap<Activity, Boolean>());

    /** Retry cadence and cap: cold-start layouts need up to a few seconds. */
    private static final long RETRY_DELAY_MS = 400;
    private static final int MAX_ATTEMPTS = 10;

    private static final android.os.Handler MAIN =
            new android.os.Handler(android.os.Looper.getMainLooper());

    /** Module package context; created once, used for every module resource. */
    private static volatile android.content.Context sModuleContext;

    /** Latest host activity; used by the tab-page graft when a tab reports no context. */
    private static volatile java.lang.ref.WeakReference<Activity> sActivity =
            new java.lang.ref.WeakReference<>(null);

    private ExtensionToolbarInjector() {}

    /**
     * Called from the activity lifecycle hook on whatever thread the host uses.
     * Posts to the main thread and retries until the toolbar exists or the
     * activity is gone.
     */
    public static void onActivityReady(@NonNull Activity activity) {
        final Activity target = activity;
        sActivity = new java.lang.ref.WeakReference<>(activity);
        try {
            ChromeExtensionsEntry.onActivityReady(activity);
        } catch (Throwable t) {
            Log.w(TAG, "CEM chrome://extensions entry wiring failed: " + t);
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            schedule(target, 0);
            return;
        }
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                schedule(target, 0);
            }
        });
    }

    private static void schedule(@NonNull final Activity activity, final int attempt) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        if (Boolean.TRUE.equals(sHandled.get(activity))) {
            return;
        }
        View decor = activity.getWindow() == null
                ? null : activity.getWindow().peekDecorView();
        if (decor != null && findExistingEntry(decor) != null) {
            sHandled.put(activity, Boolean.TRUE);
            return;
        }
        HostToolbarAnchor.Anchor anchor = decor == null
                ? null : HostToolbarAnchor.find(activity);
        if (anchor == null) {
            if (attempt < MAX_ATTEMPTS) {
                MAIN.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        schedule(activity, attempt + 1);
                    }
                }, RETRY_DELAY_MS);
            } else {
                sHandled.put(activity, Boolean.TRUE);
                Log.i(TAG, "CEM toolbar entry: no toolbar_buttons strip in "
                        + activity.getClass().getName() + " after "
                        + MAX_ATTEMPTS + " attempts; entry not injected");
            }
            return;
        }
        // The injector runs inside the host's main looper; any resource or view
        // failure must stay local to the graft instead of crashing Chrome.
        try {
            inject(activity, anchor);
        } catch (Throwable t) {
            // Log the full chain: toString() alone drops the Caused by frames
            // and leaves an InflateException impossible to diagnose.
            Log.w(TAG, "CEM toolbar entry injection failed: " + t
                    + "\n" + Log.getStackTraceString(t));
        }
        sHandled.put(activity, Boolean.TRUE);
    }

    private static void inject(@NonNull Activity activity,
                               @NonNull HostToolbarAnchor.Anchor anchor) {
        // Module resources (icon, labels, menu layouts) live in the module APK,
        // not in the host's resource table. A view or inflater built from the
        // activity would resolve R.* against the host and throw
        // Resources$NotFoundException, so everything that reads a module
        // resource goes through the module's own package context.
        android.content.Context ui = moduleContext(activity);
        if (ui == null) {
            Log.w(TAG, "CEM toolbar entry: module resources unavailable; entry not injected");
            return;
        }
        ImageButton button = new ImageButton(ui);
        android.graphics.drawable.Drawable icon = ui.getResources().getDrawable(
                R.drawable.chrome_extension, ui.getTheme());
        applyHostIconTint(activity, icon);
        button.setImageDrawable(icon);
        button.setScaleType(ImageButton.ScaleType.CENTER);
        button.setContentDescription(ui.getString(R.string.cem_extensions_button_description));
        button.setTooltipText(ui.getString(R.string.cem_extensions_button_description));
        button.setBackground(selectableItemBackground(activity, ui));
        button.setTag(ENTRY_TAG);

        int width = dimen(activity, "toolbar_button_width", dp(activity, 48));
        View newTab = HostToolbarAnchor.findNewTabButton(anchor.container);
        // Match the height the host chose for its own "+" button instead of
        // forcing MATCH_PARENT inside a wrap_content strip: a LinearLayout
        // measuring wrap_content gives MATCH_PARENT children an unspecified
        // pass, which can collapse the button.
        int height = ViewGroup.LayoutParams.MATCH_PARENT;
        int gravity = android.view.Gravity.CENTER_VERTICAL;
        if (newTab != null && newTab.getLayoutParams() != null) {
            height = newTab.getLayoutParams().height > 0
                    ? newTab.getLayoutParams().height
                    : ViewGroup.LayoutParams.MATCH_PARENT;
        }
        ViewGroup.LayoutParams params;
        if (anchor.container instanceof LinearLayout) {
            params = new LinearLayout.LayoutParams(width, height);
            ((LinearLayout.LayoutParams) params).gravity = gravity;
        } else {
            params = new ViewGroup.LayoutParams(width, height);
        }
        // Upstream places the extensions container immediately after the
        // URL bar and before the tab switcher/menu buttons. On the official
        // phone toolbar the equivalent requirement is "directly to the right
        // of the + new-tab button", discovered from the host view tree; a
        // fixed child index would break on the next layout revision.
        int index;
        if (newTab != null) {
            index = anchor.container.indexOfChild(newTab) + 1;
        } else {
            int tabSwitcher = indexOfEntryName(anchor.container, "tab_switcher_button");
            index = tabSwitcher >= 0 ? tabSwitcher : anchor.container.getChildCount();
            Log.i(TAG, "CEM toolbar entry: new-tab button not found; using "
                    + (tabSwitcher >= 0 ? "before tab_switcher" : "strip end"));
        }
        anchor.container.addView(button, Math.max(0, Math.min(index,
                anchor.container.getChildCount())), params);
        // The upstream (Thorium) ExtensionsMenuCoordinator owns the button's
        // click listener: it creates the mediator lazily, shows the ported
        // menu when the runtime model is ready, and applies the upstream
        // click-to-dismiss threshold.
        new ExtensionsMenuCoordinator(activity, ui, button, DATA_SOURCE);
        ExtensionActionButtons.attach(activity, ui, anchor.container, button,
                DATA_SOURCE);
        Log.i(TAG, "CEM toolbar entry injected: container=" + anchor.evidence
                + " index=" + index + " button=" + width + "px");
    }

    /** Index of the direct child whose id entry name matches, or -1. */
    private static int indexOfEntryName(@NonNull ViewGroup group, @NonNull String name) {
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            try {
                int id = child.getId();
                if (id != View.NO_ID && name.equals(
                        child.getResources().getResourceEntryName(id))) {
                    return i;
                }
            } catch (Throwable ignored) {
                // A child without a host resource id cannot match.
            }
        }
        return -1;
    }

    /**
     * The module's own package context inside the host process (also the
     * module resource context for the page entry), or null when the package
     * cannot be resolved. Cached for the process lifetime.
     */
    @Nullable
    static android.content.Context moduleContext(@NonNull Activity activity) {
        android.content.Context cached = sModuleContext;
        if (cached != null) {
            return cached;
        }
        return moduleContextFrom(activity);
    }

    /**
     * Module resource context created from any host context (Activity or
     * application). Cached for the process lifetime.
     */
    @Nullable
    static android.content.Context moduleContextFrom(@NonNull android.content.Context base) {
        android.content.Context cached = sModuleContext;
        if (cached != null) {
            return cached;
        }
        try {
            android.content.Context created = base.createPackageContext(
                    "org.cem.loader",
                    android.content.Context.CONTEXT_IGNORE_SECURITY);
            // createPackageContext() does not apply the package's
            // android:theme, so the raw context resolves textColorPrimary et
            // al. against the platform default theme. Apply the module's own
            // Theme.Chromorph overlay so the ported menu views get the same
            // day/night palette Chrome's Theme.BrowserUI supplies upstream.
            sModuleContext = new android.view.ContextThemeWrapper(
                    created, R.style.Theme_Chromorph);
            return sModuleContext;
        } catch (Throwable t) {
            Log.w(TAG, "CEM cannot create module context: " + t);
            return null;
        }
    }

    /** The latest live host activity, or null. */
    @Nullable
    static Activity currentActivity() {
        Activity activity = sActivity.get();
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return null;
        }
        return activity;
    }

    @Nullable
    private static View findExistingEntry(@NonNull View root) {
        if (root.getTag() == ENTRY_TAG) {
            return root;
        }
        if (!(root instanceof ViewGroup)) {
            return null;
        }
        ViewGroup group = (ViewGroup) root;
        for (int i = 0; i < group.getChildCount(); i++) {
            View found = findExistingEntry(group.getChildAt(i));
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /**
     * Resolves the ripple from the host activity's theme. The module context
     * carries the module's own theme, which would paint a different ripple;
     * the host theme is the one the surrounding buttons use.
     */
    @Nullable
    static android.graphics.drawable.Drawable selectableItemBackground(
            @NonNull Activity activity, @NonNull android.content.Context ui) {
        TypedValue value = new TypedValue();
        boolean resolved = activity.getTheme().resolveAttribute(
                android.R.attr.selectableItemBackgroundBorderless, value, true);
        if (!resolved || value.resourceId == 0) {
            resolved = ui.getTheme().resolveAttribute(
                    android.R.attr.selectableItemBackgroundBorderless, value, true);
        }
        if (!resolved || value.resourceId == 0) {
            return null;
        }
        try {
            return activity.getResources().getDrawable(value.resourceId, activity.getTheme());
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Applies Chrome's own icon tint state list (white in dark theme, dark
     * gray in light theme) to a module vector. The vector's fill is white, so
     * without the host tint the entry would disappear on a light toolbar.
     */
    static void applyHostIconTint(@NonNull Activity activity,
                                  @Nullable android.graphics.drawable.Drawable icon) {
        if (icon == null) {
            return;
        }
        try {
            int id = activity.getResources().getIdentifier(
                    "default_icon_color_tint_list", "color", activity.getPackageName());
            if (id != 0) {
                android.content.res.ColorStateList tint =
                        activity.getResources().getColorStateList(id, activity.getTheme());
                icon.setTintList(tint);
            }
        } catch (Throwable t) {
            Log.w(TAG, "CEM toolbar icon tint unavailable: " + t);
        }
    }

    private static int dp(@NonNull Activity activity, int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }

    /**
     * Reads a host dimension by resource-entry name. Chrome keeps toolbar
     * dimensions referenced by its own layouts, so the name survives
     * obfuscation; the fallback keeps the button usable if it ever does not.
     */
    private static int dimen(@NonNull Activity activity, @NonNull String name, int fallback) {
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
}
