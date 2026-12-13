// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.ui;

import android.app.Activity;
import android.content.Context;
import android.util.Log;

import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;
import org.cem.loader.host.ExtensionsUrl;
import org.cem.loader.host.HostTabBridge;

import java.lang.ref.WeakReference;

/**
 * Host half of the chrome://extensions management entry.
 *
 * <p>Official Chrome 158 does not compile the extension WebUI, so the page
 * cannot be served by the host's own {@code WebUIConfig} table. The reworked
 * G7 route is the host's real tab lifecycle:
 *
 * <ul>
 *   <li>the management entry creates a normal-mode tab through the host's
 *       {@code TabCreator} with upstream semantics ({@code LoadUrlParams}
 *       with {@code PageTransition.AUTO_TOPLEVEL}, {@code FROM_CHROME_UI},
 *       the current tab as parent, regular profile even from incognito);</li>
 *   <li>{@link ExtensionsTabGraft} installs the runtime's real
 *       chrome://extensions page as that tab's {@code NativePage}, so the
 *       content, address bar, title, history, back stack and thumbnail are all
 *       the host tab's own;</li>
 *   <li>per-extension detail and the web store are upstream deep links opened
 *       the same way, never a second management UI drawn by the loader.</li>
 * </ul>
 */
public final class ChromeExtensionsEntry {

    private static final String TAG = "CEM";
    private static final String PAGE_PREFIX = "chrome://extensions";

    private static WeakReference<Activity> sActivity = new WeakReference<>(null);
    private static Context sUi;
    private static ExtensionsDataSource sSource;

    private ChromeExtensionsEntry() {}

    /** Tracks the live host activity; called from the lifecycle observer. */
    public static void onActivityReady(@NonNull Activity activity) {
        sActivity = new WeakReference<>(activity);
        if (sSource == null) {
            sSource = ExtensionToolbarInjector.dataSource();
        }
        if (sUi == null) {
            sUi = ExtensionToolbarInjector.moduleContext(activity);
        }
    }

    /**
     * Opens the management page in a new normal-mode host tab.
     *
     * @param pageUrl full chrome://extensions URL, optionally with {@code ?id=}
     * @return whether the host tab creator accepted the navigation
     */
    public static boolean open(@NonNull Activity activity, @NonNull Context ui,
                               @NonNull ExtensionsDataSource source, @NonNull String pageUrl) {
        sActivity = new WeakReference<>(activity);
        sUi = ui;
        sSource = source;
        final String url = ExtensionsUrl.isExtensionsUrl(pageUrl)
                ? pageUrl : PAGE_PREFIX + "/";
        boolean opened = HostTabBridge.openNewTab(activity, url);
        if (!opened) {
            Log.w(TAG, "CEM extensions entry: host tab creator unavailable for " + url);
        }
        return opened;
    }

    /** True while the live tab's current URL is the management page. */
    static boolean currentTabOnPage() {
        for (HostTabBridge.TabView tab : HostTabBridge.snapshot()) {
            if (tab.incognito || !tab.active) {
                continue;
            }
            return ExtensionsUrl.isExtensionsUrl(tab.url);
        }
        return false;
    }

    @Nullable
    static Activity activity() {
        Activity activity = sActivity.get();
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return null;
        }
        return activity;
    }
}
