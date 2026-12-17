// Copyright 2025 The Chromium Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.
//
// Ported from Thorium's
// chrome/browser/ui/android/toolbar/java/src/org/chromium/chrome/browser/toolbar/extensions/ExtensionsMenuCoordinator.java
// (Chromium M159 + android-extensions-support.patch): the main-page/site-page
// models, every listener wiring, the zero state, the click-to-dismiss
// threshold, the mediator lifecycle and the popup dismissal cleanup are
// upstream's. Carrier seams:
//   ListMenuButton / AnchoredPopupWindow -> a framework PopupWindow anchored to
//     the grafted toolbar button; the same content view, width bounds
//     (320dp min / 480dp max) and dismissal semantics.
//   RecyclerView                        -> ExtensionsMenuListAdapter over the
//     same ModelList and item layout.
//   MenuButtonPinningDelegate           -> omitted; see MENU_BUTTON_PINNING
//     below.
//   FlyoutController resize             -> resizePopup(), the same resize
//     request after a page transition.

package org.cem.loader.ui;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;

import org.cem.loader.R;
import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;
import org.cem.loader.host.ExtensionsUrl;
import org.cem.loader.host.HostTabBridge;
import org.cem.loader.ui.modelutil.MVCListAdapter.ModelList;
import org.cem.loader.ui.modelutil.PropertyKey;
import org.cem.loader.ui.modelutil.PropertyModel;
import org.cem.loader.ui.modelutil.PropertyModelChangeProcessor;

import java.util.ArrayList;

/**
 * Coordinator for the extensions menu, accessed from the puzzle icon in the toolbar. This class is
 * responsible for the button and the menu.
 */
final class ExtensionsMenuCoordinator {
    private static final String TAG = "CEM";

    /**
     * Threshold to ignore click events on the menu button immediately following a popup dismissal.
     * Touch-down on the button dismisses the popup, and the subsequent touch-up generates a click
     * event that should not immediately re-open the menu.
     */
    private static final long CLICK_TO_DISMISS_THRESHOLD_MS = 200;

    /**
     * Upstream hides the pin row only when the extensions menu button is itself hidden,
     * because the Chrome app menu can re-show it. The loader has no app-menu extension
     * entry, so hiding the only entry would permanently lock the menu away. The row is
     * therefore not shown (see docs/COMPATIBILITY.md) instead of binding a fake toggle.
     */
    private static final boolean MENU_BUTTON_PINNING_VISIBLE = false;

    private final Activity mActivity;
    private final Context mContext;
    private final View mExtensionsMenuButton;
    private final ExtensionsDataSource mDataSource;
    private final View mContentView;
    private final PropertyModel mMainPageModel;
    private final PropertyModel mSitePermissionsPageModel;
    private final PropertyModelChangeProcessor<PropertyModel, View, PropertyKey>
            mMainPageChangeProcessor;
    private final PropertyModelChangeProcessor<PropertyModel, View, PropertyKey>
            mSitePermissionsPageChangeProcessor;
    private final ModelList mExtensionModels;
    private final ExtensionsMenuListAdapter mListAdapter;

    @Nullable
    private ExtensionsMenuMediator mMediator;
    @Nullable
    private ExtensionsMenuBridge mMenuBridge;
    @Nullable
    private PopupWindow mPopup;
    @Nullable
    private ScrollView mPopupScroll;
    private int mPopupWidth;
    private boolean mIsMenuOpen;
    private long mLastDismissalTimeMs;

    private final HostTabBridge.TabUrlListener mTabUrlListener =
            new HostTabBridge.TabUrlListener() {
                @Override
                public void onTabUrl(@NonNull HostTabBridge.TabView tab) {
                    // The menu's site access controls belong to the origin that
                    // was current when it opened. A navigation makes them stale,
                    // so the ported menu closes instead of applying a setting to
                    // the wrong origin.
                    if (mIsMenuOpen) {
                        dismissMenu();
                    }
                }
            };

    ExtensionsMenuCoordinator(@NonNull Activity activity, @NonNull Context moduleContext,
                              @NonNull View extensionsMenuButton,
                              @NonNull ExtensionsDataSource dataSource) {
        mActivity = activity;
        mContext = moduleContext;
        mExtensionsMenuButton = extensionsMenuButton;
        mDataSource = dataSource;

        mContentView = ModuleResourceContext.inflater(mContext)
                .inflate(R.layout.extensions_menu, null, false);
        logThemeDiagnostics(mActivity, mContext, mContentView);
        mContentView.findViewById(R.id.extensions_menu_install_package)
                .setOnClickListener(view -> {
                    dismissMenu();
                    ExtensionPackageInstaller.choose(mActivity, mContext);
                });

        // Upstream: mExtensionsMenuButton.setOnClickListener(... createMediator()).
        mExtensionsMenuButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                // Ignore clicks triggered by the touch-up of the gesture that
                // just dismissed the menu.
                if (mLastDismissalTimeMs != 0
                        && SystemClock.elapsedRealtime() - mLastDismissalTimeMs
                                < CLICK_TO_DISMISS_THRESHOLD_MS) {
                    return;
                }
                if (mIsMenuOpen) {
                    dismissMenu();
                    return;
                }
                createMediator();
            }
        });

        // Create the main page property model and bind it to its view.
        mMainPageModel = new PropertyModel.Builder(ExtensionsMenuProperties.ALL_KEYS).build();
        setupMainPageModel();
        mMainPageChangeProcessor = PropertyModelChangeProcessor.create(
                mMainPageModel, mContentView, ExtensionsMenuViewBinder::bind);

        // Create the site permissions page property model and bind it to its view.
        mSitePermissionsPageModel =
                new PropertyModel.Builder(SitePermissionsPageProperties.ALL_KEYS).build();
        setupSitePermissionsPageModel();
        View sitePermissionsView =
                mContentView.findViewById(R.id.extensions_menu_site_permissions_page);
        mSitePermissionsPageChangeProcessor = PropertyModelChangeProcessor.create(
                mSitePermissionsPageModel, sitePermissionsView,
                SitePermissionsPageViewBinder::bind);

        mExtensionModels = new ModelList();
        LinearLayout items = mContentView.findViewById(R.id.extensions_menu_items);
        mListAdapter = new ExtensionsMenuListAdapter(mContext, items, mExtensionModels);

        // AnchorPopupWindow in upstream tracks the content's intrinsic height;
        // a fixed PopupWindow must be resized when a section appears or a page
        // transition changes the content height.
        mContentView.addOnLayoutChangeListener(
                (v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
                    if (bottom - top != oldBottom - oldTop) {
                        resizePopup();
                    }
                });
    }

    /** One-shot diagnostics for the menu theme (colors resolved by the host vs module). */
    private static void logThemeDiagnostics(Activity activity, Context moduleContext, View content) {
        try {
            android.util.TypedValue tv = new android.util.TypedValue();
            android.widget.TextView title =
                    content.findViewById(R.id.extensions_menu_title);
            int night = moduleContext.getResources().getConfiguration().uiMode
                    & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
            Log.i(TAG, "CEM menu theme: uiModeNight=" + night
                    + " modulePrimary=" + resolveHex(moduleContext, android.R.attr.textColorPrimary, tv)
                    + " hostPrimary=" + resolveHex(activity, android.R.attr.textColorPrimary, tv)
                    + " hostBackgroundFloating="
                    + resolveHex(activity, android.R.attr.colorBackgroundFloating, tv)
                    + " titleColor=" + (title == null ? "null"
                            : Integer.toHexString(title.getCurrentTextColor()))
                    + " titleAlpha=" + (title == null ? -1 : title.getAlpha())
                    + " contentAlpha=" + content.getAlpha());
            logHostColor(activity, "colorSurfaceBright", tv);
            logHostColor(activity, "colorSurface", tv);
            logHostColor(activity, "colorSurfaceContainer", tv);
            logHostColor(activity, "colorOnSurface", tv);
            logHostColor(activity, "colorOnSurfaceVariant", tv);
            logHostColor(activity, "colorPrimary", tv);
        } catch (Throwable t) {
            Log.w(TAG, "CEM menu theme diagnostics failed: " + t);
        }
    }

    private static void logHostColor(Activity activity, String name, android.util.TypedValue tv) {
        try {
            int id = activity.getResources().getIdentifier(name, "attr",
                    activity.getPackageName());
            String value = id == 0 ? "no-attr-id" : resolveHex(activity, id, tv);
            Log.i(TAG, "CEM host attr " + name + "=" + value);
        } catch (Throwable t) {
            Log.w(TAG, "CEM host attr " + name + " failed: " + t);
        }
    }

    private static String resolveHex(Context context, int attr, android.util.TypedValue tv) {
        if (!context.getTheme().resolveAttribute(attr, tv, true)) {
            return "unresolved";
        }
        if (tv.type >= android.util.TypedValue.TYPE_FIRST_COLOR_INT
                && tv.type <= android.util.TypedValue.TYPE_LAST_COLOR_INT) {
            return "#" + Integer.toHexString(tv.data);
        }
        return "type=" + tv.type + "/data=" + Integer.toHexString(tv.data)
                + "/res=" + Integer.toHexString(tv.resourceId);
    }

    /**
     * Creates the extensions menu mediator and the associated bridge, passing a runnable to
     * show the menu once the mediator has initialized the action.
     *
     * <p>This should only be called when the menu is about to be shown.
     */
    private void createMediator() {
        if (mMediator != null) {
            return;
        }

        // Ensure we start on the main page.
        mMainPageModel.set(
                ExtensionsMenuProperties.CURRENT_PAGE, ExtensionsMenuProperties.Page.MAIN);

        // Instantiate the mediator, which will initialize the bridge to the runtime.
        mMediator = new ExtensionsMenuMediator(
                mContext,
                mActivity,
                mExtensionModels,
                mMainPageModel,
                mSitePermissionsPageModel,
                observer -> {
                    ExtensionsMenuBridge bridge = new ExtensionsMenuBridge(
                            mDataSource,
                            ExtensionsMenuCoordinator.this::currentUrl,
                            ExtensionsMenuCoordinator.this::executeUserAction,
                            ExtensionsMenuCoordinator.this::reloadActiveTab,
                            observer);
                    mMenuBridge = bridge;
                    return bridge;
                },
                /* onDismissMenu= */ this::dismissMenu,
                /* onReady= */ this::showMenu,
                /* actionInvoker= */ this::executeUserAction,
                /* contextMenuPresenter= */ (anchorView, extensionId) -> {
                    ExtensionsMenuBridge bridge = mMenuBridge;
                    if (bridge == null) {
                        return;
                    }
                    ExtensionsMenuContextMenu.show(mActivity, anchorView, extensionId,
                            bridge.isPinned(extensionId), bridge, this::dismissMenu);
                });
    }

    /**
     * Destroys the extensions menu mediator.
     *
     * <p>This should be called when the menu is closed.
     */
    private void destroyMediator() {
        if (mMediator != null) {
            mMediator.destroy();
            mMediator = null;
        }
        mMenuBridge = null;
    }

    /** Shows the anchored menu; called by the mediator once its first model is ready. */
    private void showMenu() {
        if (mIsMenuOpen || mActivity.isFinishing() || mActivity.isDestroyed()) {
            return;
        }

        mPopupWidth = computePopupWidth();
        // The menu content view is reused across openings, exactly like the
        // upstream ListMenuButton's content view. A dismissed PopupWindow
        // detaches its window but the content stays parented to the old
        // ScrollView, so adding it to the new one would throw
        // "specified child already has a parent" and kill the host process.
        detachContentView();
        ScrollView scroll = new ScrollView(mContext);
        scroll.setFillViewport(false);
        scroll.addView(mContentView, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        int contentHeight = measureContentHeight(scroll, mPopupWidth);
        int height = Math.min(contentHeight, maxPopupHeight());

        PopupWindow popup = new PopupWindow(scroll, mPopupWidth, height, true);
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        popup.setOutsideTouchable(true);
        popup.setFocusable(true);
        popup.setElevation(dp(8));
        popup.setOnDismissListener(new PopupWindow.OnDismissListener() {
            @Override
            public void onDismiss() {
                mIsMenuOpen = false;
                mLastDismissalTimeMs = SystemClock.elapsedRealtime();
                HostTabBridge.removeTabUrlListener(mTabUrlListener);
                destroyMediator();
                mExtensionModels.clear();
                detachContentView();
                mPopup = null;
                mPopupScroll = null;
            }
        });

        mPopup = popup;
        mPopupScroll = scroll;
        mIsMenuOpen = true;
        HostTabBridge.addTabUrlListener(mTabUrlListener);
        try {
            popup.showAsDropDown(mExtensionsMenuButton, 0, dp(4));
        } catch (Throwable t) {
            Log.w(TAG, "CEM extensions menu popup failed to show: " + t);
            mIsMenuOpen = false;
            HostTabBridge.removeTabUrlListener(mTabUrlListener);
            destroyMediator();
            detachContentView();
            mPopup = null;
            mPopupScroll = null;
        }
    }

    /** Frees the shared menu content view for the next PopupWindow mount. */
    private void detachContentView() {
        android.view.ViewParent parent = mContentView.getParent();
        if (parent instanceof ViewGroup) {
            ((ViewGroup) parent).removeView(mContentView);
        }
    }

    /** Dismisses the menu; the dismissal listener performs the upstream cleanup. */
    private void dismissMenu() {
        PopupWindow popup = mPopup;
        if (popup != null) {
            popup.dismiss();
            return;
        }
        // Dismissal requested before the popup was attached (e.g. a site
        // access toggle during first show).
        if (mMediator != null) {
            destroyMediator();
        }
        mIsMenuOpen = false;
    }

    /** Upstream POPUP_RESIZE_CALLBACK: re-measures after a page transition. */
    private void resizePopup() {
        PopupWindow popup = mPopup;
        ScrollView scroll = mPopupScroll;
        if (popup == null || scroll == null || !popup.isShowing()) {
            return;
        }
        int contentHeight = measureContentHeight(scroll, mPopupWidth);
        int height = Math.min(contentHeight, maxPopupHeight());
        try {
            popup.update(mPopupWidth, height);
        } catch (Throwable t) {
            Log.w(TAG, "CEM extensions menu resize failed: " + t);
        }
    }

    private int measureContentHeight(@NonNull ScrollView scroll, int width) {
        int widthSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY);
        int heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
        scroll.measure(widthSpec, heightSpec);
        int measured = scroll.getMeasuredHeight();
        // The ScrollView measures its child at the child's natural height;
        // fall back to the content view if the scroll view reports zero.
        if (measured <= 0) {
            mContentView.measure(widthSpec, heightSpec);
            measured = mContentView.getMeasuredHeight();
        }
        return Math.max(measured, dp(48));
    }

    private int computePopupWidth() {
        int screenWidth = mActivity.getResources().getDisplayMetrics().widthPixels;
        int maxWidth = mContext.getResources().getDimensionPixelSize(
                R.dimen.extension_menu_max_width);
        return Math.min(maxWidth, screenWidth - dp(16));
    }

    private int maxPopupHeight() {
        int screenHeight;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            screenHeight = mActivity.getWindowManager().getCurrentWindowMetrics()
                    .getBounds().height();
        } else {
            screenHeight = mActivity.getResources().getDisplayMetrics().heightPixels;
        }
        return screenHeight - dp(96);
    }

    /**
     * Upstream ExtensionsMenuCoordinator.setupMainPageModel() with the seams described in the
     * file header.
     */
    private void setupMainPageModel() {
        mMainPageModel.set(
                ExtensionsMenuProperties.CLOSE_CLICK_LISTENER,
                (view) -> dismissMenu());
        mMainPageModel.set(
                ExtensionsMenuProperties.DISCOVER_EXTENSIONS_CLICK_LISTENER,
                (view) -> {
                    if (mMediator != null) {
                        mMediator.onDiscoverExtensionsClicked();
                    }
                });
        mMainPageModel.set(
                ExtensionsMenuProperties.MANAGE_EXTENSIONS_CLICK_LISTENER,
                (view) -> {
                    if (mMediator != null) {
                        mMediator.onManageExtensionsClicked();
                    }
                });
        // MENU_BUTTON_PINNING_CLICK_LISTENER has no target: the loader does not
        // graft Chrome's app menu, so the extensions entry cannot be restored
        // from it. See MENU_BUTTON_PINNING_VISIBLE.
        mMainPageModel.set(
                ExtensionsMenuProperties.MENU_BUTTON_PINNED, true);
        mMainPageModel.set(
                ExtensionsMenuProperties.MENU_BUTTON_PINNING_VISIBLE,
                MENU_BUTTON_PINNING_VISIBLE);
        mMainPageModel.set(ExtensionsMenuProperties.SITE_SETTINGS_CONTAINER_VISIBLE, true);
        mMainPageModel.set(ExtensionsMenuProperties.SITE_SETTINGS_TOGGLE_VISIBLE, true);
        mMainPageModel.set(ExtensionsMenuProperties.SITE_SETTINGS_TOGGLE_CHECKED, true);
        mMainPageModel.set(
                ExtensionsMenuProperties.SITE_SETTINGS_TOGGLE_CLICK_LISTENER,
                (buttonView, isChecked) -> {
                    if (mMediator != null) {
                        mMediator.onSiteSettingsToggleChanged(isChecked);
                    }
                });
        mMainPageModel.set(ExtensionsMenuProperties.SITE_SETTINGS_LABEL, "");
        mMainPageModel.set(ExtensionsMenuProperties.HOST_ACCESS_REQUESTS, new ArrayList<>());
        mMainPageModel.set(
                ExtensionsMenuProperties.ALLOW_EXTENSION_CLICK_LISTENER,
                (extensionId) -> {
                    if (mMediator != null) {
                        mMediator.onAllowExtensionClicked(extensionId);
                    }
                });
        mMainPageModel.set(
                ExtensionsMenuProperties.DISMISS_EXTENSION_CLICK_LISTENER,
                (extensionId) -> {
                    if (mMediator != null) {
                        mMediator.onDismissExtensionClicked(extensionId);
                    }
                });
        mMainPageModel.set(
                ExtensionsMenuProperties.RELOAD_CLICK_LISTENER,
                (view) -> {
                    if (mMediator != null) {
                        mMediator.onReloadPageButtonClicked();
                    }
                });
        mMainPageModel.set(
                ExtensionsMenuProperties.POPUP_RESIZE_CALLBACK,
                this::resizePopup);
    }

    private void setupSitePermissionsPageModel() {
        mSitePermissionsPageModel.set(
                SitePermissionsPageProperties.BACK_CLICK_LISTENER,
                (view) -> {
                    if (mMediator != null) {
                        mMediator.onBackButtonClicked();
                    }
                });
        mSitePermissionsPageModel.set(
                SitePermissionsPageProperties.CLOSE_CLICK_LISTENER,
                (view) -> dismissMenu());
        mSitePermissionsPageModel.set(
                SitePermissionsPageProperties.MANAGE_EXTENSION_CLICK_LISTENER,
                (view) -> {
                    if (mMediator != null) {
                        mMediator.onManageThisExtensionClicked();
                    }
                });
    }

    // ------------------------------------------------------------------
    // Loader seams
    // ------------------------------------------------------------------

    /** The current host tab URL, read from the real TabImpl objects. */
    @NonNull
    private String currentUrl() {
        for (HostTabBridge.TabView tab : HostTabBridge.snapshot()) {
            if (tab.incognito || !tab.active) {
                continue;
            }
            // The management tab's host URL is the registered chrome-native
            // spelling, but upstream's menu logic (site access, restricted
            // classification and the formatted site name) must see the same
            // chrome://extensions URL that desktop Thorium sees for this page.
            // Ordinary pages are passed through untouched.
            String url = tab.url == null ? "" : tab.url;
            return ExtensionsUrl.isExtensionsUrl(url) ? ExtensionsUrl.toRuntimeUrl(url) : url;
        }
        return "";
    }

    /**
     * Upstream ExtensionActionListCoordinator.executeUserAction(id,
     * InvocationSource.MENU_ENTRY): popup actions open the manifest popup
     * anchored to the extensions menu button; actions without a popup dispatch
     * the real click to the runtime.
     */
    private void executeUserAction(@NonNull String actionId, @Nullable View anchorView) {
        ExtensionsMenuBridge bridge = mMenuBridge;
        if (bridge != null && bridge.hasPopup(actionId)) {
            // The manifest popup is anchored to the same toolbar button; the
            // extensions menu must yield that anchor (upstream closes the menu
            // as part of the action execution).
            dismissMenu();
            ExtensionActionButtons.openActionPopup(mActivity, mExtensionsMenuButton, actionId);
            return;
        }
        mDataSource.clickAction(actionId, new ExtensionsDataSource.ToggleCallback() {
            @Override
            public void onResult(boolean ok, String error) {
                Log.i(TAG, "CEM extensions menu action click id=" + actionId
                        + " ok=" + ok + (error == null ? "" : " error=" + error));
                // action.onClicked usually mutates badge/title state; refresh
                // the toolbar button now rather than on the fallback poll.
                ExtensionActionButtons.notifyStateChanged();
            }
        });
    }

    /** Upstream ExtensionsMenuBridge::ReloadWebContents through the host tab. */
    private void reloadActiveTab() {
        if (!HostTabBridge.reloadActiveTab()) {
            Log.w(TAG, "CEM extensions menu: host tab reload unavailable");
        }
    }

    private int dp(int value) {
        return Math.round(value * mContext.getResources().getDisplayMetrics().density);
    }
}
