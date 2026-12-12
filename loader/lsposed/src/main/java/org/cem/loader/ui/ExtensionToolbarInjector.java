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

    private ExtensionToolbarInjector() {}

    /**
     * Called from the activity lifecycle hook on whatever thread the host uses.
     * Posts to the main thread and retries until the toolbar exists or the
     * activity is gone.
     */
    public static void onActivityReady(@NonNull Activity activity) {
        final Activity target = activity;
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
            Log.w(TAG, "CEM toolbar entry injection failed: " + t);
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
        button.setImageDrawable(ui.getResources().getDrawable(
                R.drawable.chrome_extension, ui.getTheme()));
        button.setScaleType(ImageButton.ScaleType.CENTER);
        button.setContentDescription(ui.getString(R.string.cem_extensions_button_description));
        button.setBackground(selectableItemBackground(ui));
        button.setTag(ENTRY_TAG);

        int width = dimen(activity, "toolbar_button_width", dp(activity, 48));
        ViewGroup.LayoutParams params;
        if (anchor.container instanceof LinearLayout) {
            params = new LinearLayout.LayoutParams(width,
                    ViewGroup.LayoutParams.MATCH_PARENT);
            ((LinearLayout.LayoutParams) params).gravity =
                    android.view.Gravity.CENTER_VERTICAL;
        } else {
            params = new ViewGroup.LayoutParams(width, ViewGroup.LayoutParams.MATCH_PARENT);
        }
        anchor.container.addView(button, params);
        button.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                ExtensionsMenuPopup.show(activity, ui, v, DATA_SOURCE);
            }
        });
        ExtensionActionButtons.attach(activity, ui, anchor.container, button,
                DATA_SOURCE);
        Log.i(TAG, "CEM toolbar entry injected: container=" + anchor.evidence
                + " button=" + width + "px");
    }

    /**
     * The module's own package context inside the host process, or null when
     * the package cannot be resolved. Cached for the process lifetime.
     */
    @Nullable
    private static android.content.Context moduleContext(@NonNull Activity activity) {
        android.content.Context cached = sModuleContext;
        if (cached != null) {
            return cached;
        }
        try {
            android.content.Context created = activity.createPackageContext(
                    "org.cem.loader",
                    android.content.Context.CONTEXT_IGNORE_SECURITY);
            sModuleContext = created;
            return created;
        } catch (Throwable t) {
            Log.w(TAG, "CEM cannot create module context: " + t);
            return null;
        }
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

    @Nullable
    private static android.graphics.drawable.Drawable selectableItemBackground(
            @NonNull android.content.Context context) {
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
