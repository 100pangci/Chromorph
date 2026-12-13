// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.ui;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;
import org.cem.loader.engine.HostAttachment;
import org.cem.loader.host.HostTabBridge;

import java.lang.ref.WeakReference;

/**
 * Host half of the chrome://extensions entry point.
 *
 * <p>Official Chrome 158 has no extensions WebUI: navigating a tab to
 * {@code chrome://extensions/} commits an {@code ERR_INVALID_URL} page, but
 * the omnibox and tab history keep the real URL. That is the graft point.
 * This entry keeps Chrome's own navigation untouched (so the address bar,
 * history and back stack are Chrome's), observes the active tab's URL through
 * the JNI-locked {@code TabImpl.getUrl} surface, and paints the runtime's real
 * upstream management page over the tab's content area, below Chrome's
 * toolbar. There is no second browser, no WebView and no local page copy.
 *
 * <p>Both entry paths converge here: a user typing {@code chrome://extensions}
 * in the omnibox (or tapping a bookmark/history entry) is observed through
 * the tab URL stream; the grafted extensions menu calls
 * {@link #open(Activity, Context, ExtensionsDataSource, String)}, which asks
 * Chrome to load the URL through the real {@code TabImpl.loadUrl} first. The
 * {@code ?id=} deep link is the page's own details route (extensions.js
 * GetCurrentPage); the loader never draws a second management UI.
 */
public final class ChromeExtensionsEntry {

    private static final String TAG = "CEM";
    private static final String PAGE_PREFIX = "chrome://extensions";
    /** How long to wait for Chrome to commit the URL before opening directly. */
    private static final long NAVIGATION_FALLBACK_MS = 700;
    /** The engine session usually attaches ~2 s after Chrome starts. */
    private static final long ENGINE_WAIT_MS = 700;
    private static final int ENGINE_WAIT_ATTEMPTS = 10;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final HostTabBridge.TabUrlListener LISTENER =
            ChromeExtensionsEntry::onTabUrl;

    private static WeakReference<Activity> sActivity = new WeakReference<>(null);
    private static Context sUi;
    private static ExtensionsDataSource sSource;
    private static boolean sListening;

    private ChromeExtensionsEntry() {}

    /** Tracks the live host activity; called from the lifecycle observer. */
    public static void onActivityReady(@NonNull Activity activity) {
        sActivity = new WeakReference<>(activity);
        // The entry must work without going through the extensions menu first:
        // share the process-wide engine-backed source and the module resource
        // context the toolbar injector already built.
        if (sSource == null) {
            sSource = ExtensionToolbarInjector.dataSource();
        }
        if (sUi == null) {
            sUi = ExtensionToolbarInjector.moduleContext(activity);
        }
        listen();
        // A restored/startup tab may already sit at chrome://extensions before
        // any URL transition fires.
        MAIN.postDelayed(ChromeExtensionsEntry::openIfCurrentTabIsPage, 800);
    }

    /**
     * Opens the upstream management page and asks Chrome to show its real URL.
     *
     * @param pageUrl full chrome://extensions URL, optionally with {@code ?id=}
     */
    public static void open(@NonNull Activity activity, @NonNull Context ui,
                            @NonNull ExtensionsDataSource source, @NonNull String pageUrl) {
        sActivity = new WeakReference<>(activity);
        sUi = ui;
        sSource = source;
        listen();
        final String url = pageUrl.startsWith(PAGE_PREFIX)
                ? pageUrl : PAGE_PREFIX + "/";
        if (ExtensionsPageWindow.isShowing()) {
            // The page is already hosted in the tab. A second entry call is a
            // deep link from the extensions menu ("Manage extension"): route
            // the live WebContents through its own ?id= view and keep
            // Chrome's address bar in sync. Never tear the page down.
            if (!ExtensionsPageWindow.samePageUrl(url,
                    ExtensionsPageWindow.shownUrl())) {
                ExtensionsPageWindow.navigateShown(url);
                HostTabBridge.loadUrl(url);
            }
            return;
        }
        if (ExtensionsPageWindow.isOpening()) {
            return;
        }
        // Navigate the active host tab through Chrome's own loadUrl path so the
        // omnibox and history carry chrome://extensions. The loadUrl hook then
        // drives the URL stream and opens the page from the observed URL.
        if (HostTabBridge.loadUrl(url)) {
            MAIN.postDelayed(() -> {
                if (ExtensionsPageWindow.isShowing() || ExtensionsPageWindow.isOpening()) {
                    return;
                }
                Activity alive = activity();
                // Only fall back when Chrome committed the navigation but the
                // URL stream did not deliver it (for example the tab was
                // already at this URL). If the host left the page, opening
                // here would desynchronise the overlay from the address bar.
                if (alive != null && sUi != null && sSource != null
                        && currentTabOnPage()) {
                    Log.i(TAG, "CEM extensions page opens without a host URL transition: " + url);
                    openWhenReady(alive, sUi, sSource, url, 0, true);
                }
            }, NAVIGATION_FALLBACK_MS);
        } else {
            Log.i(TAG, "CEM extensions page opens directly; host navigation unavailable");
            openWhenReady(activity, ui, source, url, 0, false);
        }
    }

    private static void listen() {
        if (!sListening) {
            sListening = true;
            HostTabBridge.addTabUrlListener(LISTENER);
        }
    }

    /**
     * Active-tab URL transitions. A transition *into* the page opens it. A
     * host navigation to another chrome://extensions route (?id= /
     * ?activity= / ?options=) while the page is live is a deep link from
     * Chrome (menu, omnibox, history) and is routed through the page's own
     * WebContents; the page's internal replaceState router never changes the
     * host URL, so it cannot trigger this path.
     */
    private static void onTabUrl(@NonNull HostTabBridge.TabView tab) {
        if (tab.incognito) {
            return;
        }
        String url = tab.url;
        boolean onPage = url != null && url.startsWith(PAGE_PREFIX);
        if (onPage) {
            if (ExtensionsPageWindow.isShowing()) {
                if (!ExtensionsPageWindow.samePageUrl(url,
                        ExtensionsPageWindow.shownUrl())) {
                    ExtensionsPageWindow.navigateShown(url);
                }
                return;
            }
            if (ExtensionsPageWindow.isOpening()) {
                return;
            }
            Activity activity = activity();
            if (activity == null || sUi == null || sSource == null) {
                Log.i(TAG, "CEM extensions page requested before the host UI exists: " + url);
                return;
            }
            openWhenReady(activity, sUi, sSource, url, 0, true);
        } else if (ExtensionsPageWindow.isShowing() || ExtensionsPageWindow.isOpening()) {
            Log.i(TAG, "CEM extensions page closes: host tab navigated to " + url);
            ExtensionsPageWindow.dismissCurrent();
        }
    }

    private static void openIfCurrentTabIsPage() {
        if (ExtensionsPageWindow.isShowing() || ExtensionsPageWindow.isOpening()
                || sUi == null || sSource == null) {
            return;
        }
        Activity activity = activity();
        if (activity == null) {
            return;
        }
        for (HostTabBridge.TabView tab : HostTabBridge.snapshot()) {
            if (tab.incognito || !tab.active) {
                continue;
            }
            if (tab.url != null && tab.url.startsWith(PAGE_PREFIX)) {
                openWhenReady(activity, sUi, sSource, tab.url, 0, true);
            }
            return;
        }
    }

    /**
     * Opens the runtime page once the engine session is up.
     *
     * <p>The active tab may already sit at chrome://extensions when Chrome
     * restores a session, before the engine's Binder session attaches. Each
     * failed open would otherwise be final; retry while the tab is still on
     * the page, and abort as soon as it navigates away.
     */
    private static void openWhenReady(@NonNull final Activity activity,
                                      @NonNull final Context ui,
                                      @NonNull final ExtensionsDataSource source,
                                      @NonNull final String url, final int attempt,
                                      final boolean requireHostUrl) {
        if (ExtensionsPageWindow.isShowing() || ExtensionsPageWindow.isOpening()) {
            return;
        }
        if (HostAttachment.peer() == null) {
            if (attempt < ENGINE_WAIT_ATTEMPTS && currentTabOnPage()) {
                MAIN.postDelayed(() -> openWhenReady(activity, ui, source, url,
                        attempt + 1, requireHostUrl), ENGINE_WAIT_MS);
            } else {
                Log.i(TAG, "CEM extensions page not opened: engine session unavailable");
            }
            return;
        }
        ExtensionsPageWindow.open(activity, ui, source, url, requireHostUrl);
    }

    /** The active regular tab's chrome://extensions URL, or null. */
    @Nullable
    private static String currentPageUrl() {
        for (HostTabBridge.TabView tab : HostTabBridge.snapshot()) {
            if (tab.incognito || !tab.active) {
                continue;
            }
            return tab.url != null && tab.url.startsWith(PAGE_PREFIX) ? tab.url : null;
        }
        return null;
    }

    /** True when the active regular tab still shows the management page URL. */
    static boolean currentTabOnPage() {
        return currentPageUrl() != null;
    }

    @Nullable
    private static Activity activity() {
        Activity activity = sActivity.get();
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return null;
        }
        return activity;
    }
}
