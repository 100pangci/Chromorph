// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.ui;

import android.app.Activity;
import android.content.Context;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;
import android.widget.Toast;

import org.cem.loader.R;
import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;
import org.cem.loader.engine.HostAttachment;
import org.cem.loader.ipc.binder.BinderIpcTransport;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * Official Chrome half of the upstream chrome://extensions management page.
 *
 * <p>The page itself is a real WebContents in the independent extension
 * runtime, served at chrome://extensions by the runtime's port of the upstream
 * Thorium ExtensionsUI data source. This class hosts its pixels in the host
 * tab's content area: a {@link SurfaceView} is attached as a child of the
 * Activity's own content view, directly below Chrome's toolbar. It is not a
 * {@code PopupWindow} and not a second window, so opening the omnibox, a Chrome
 * menu, or any other focus-taking surface no longer dismisses the management
 * page. The address bar, history and back stack remain Chrome's.
 *
 * <p>Touch and key events are forwarded over the authenticated Binder session
 * into the runtime's real {@code EventForwarder}, exactly like the action
 * popup. There is no WebView, no local page copy and no reimplemented
 * management UI.
 */
final class ExtensionsPageWindow implements SurfaceHolder.Callback,
        View.OnKeyListener {

    private static final String TAG = "CEM";

    private static final int INPUT_TOUCH = 1;
    private static final int INPUT_KEY = 2;
    private static final int INPUT_GENERIC_MOTION = 3;

    /** Surface and input transfers are serialised, as in ExtensionPopupWindow. */
    private static final ExecutorService TRANSFER =
            Executors.newSingleThreadExecutor(new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "cem-extensions-page");
                    t.setDaemon(true);
                    return t;
                }
            });

    private final Activity mActivity;
    private final Context mUi;
    private final ExtensionsDataSource mSource;
    private final String mPageUrl;

    /** The page currently hosted in the activity, if any. Main thread only. */
    private static volatile ExtensionsPageWindow sCurrent;
    /** The window with a runtime open request in flight, if any. Main thread only. */
    private static volatile ExtensionsPageWindow sOpening;

    private final boolean mRequireHostUrl;
    private ExtensionsDataSource.Page mPage;
    /** Route requested from the live WebContents, pending its reply. */
    @Nullable
    private String mPendingNavigateUrl;
    private FrameLayout mRoot;
    private SurfaceView mSurfaceView;
    private ViewGroup mHostContent;
    private ViewTreeObserver mObserver;
    private ViewTreeObserver.OnGlobalLayoutListener mLayoutListener;
    private boolean mClosed;
    /** True while this class removes its own view, so detach does not recurse. */
    private boolean mRemoving;

    private ExtensionsPageWindow(@NonNull Activity activity, @NonNull Context ui,
                                 @NonNull ExtensionsDataSource source,
                                 @NonNull String pageUrl, boolean requireHostUrl) {
        mActivity = activity;
        mUi = ui;
        mSource = source;
        mPageUrl = pageUrl;
        mRequireHostUrl = requireHostUrl;
    }

    /**
     * Opens the page; the surface appears only after the runtime has a live
     * page. {@code pageUrl} is the full chrome://extensions URL, optionally
     * carrying the page router's {@code ?id=} details deep link.
     *
     * <p>{@code requireHostUrl} is true when Chrome itself navigated the tab
     * (omnibox, menu entry): the page is discarded if the host tab left that
     * URL while the runtime request was in flight. The direct fallback used
     * when host navigation is unavailable passes false.
     */
    static void open(@NonNull Activity activity, @NonNull Context ui,
                     @NonNull ExtensionsDataSource source, @NonNull String pageUrl,
                     boolean requireHostUrl) {
        if (isShowing() || sOpening != null) {
            return;
        }
        ExtensionsPageWindow window = new ExtensionsPageWindow(
                activity, ui, source, pageUrl, requireHostUrl);
        sOpening = window;
        window.requestOpen();
    }

    /** True while a page is live; main thread only. */
    static boolean isShowing() {
        ExtensionsPageWindow window = sCurrent;
        return window != null && !window.mClosed && window.mRoot != null
                && window.mRoot.isAttachedToWindow();
    }

    /** True while a runtime open request has not resolved yet; main thread only. */
    static boolean isOpening() {
        return sOpening != null;
    }

    /** URL the live page was opened with, or null. Main thread only. */
    @Nullable
    static String shownUrl() {
        ExtensionsPageWindow window = sCurrent;
        if (window == null || window.mPage == null) {
            return null;
        }
        return window.mPage.url;
    }

    /**
     * True when both URLs address the same page route. chrome://extensions and
     * chrome://extensions/ are the same route; any query (?id=, ?activity=,
     * ?options=) belongs to the page's own router and is compared exactly.
     */
    static boolean samePageUrl(@Nullable String a, @Nullable String b) {
        if (a == null || b == null) {
            return false;
        }
        if (a.equals(b)) {
            return true;
        }
        if (a.indexOf('?') >= 0 || b.indexOf('?') >= 0) {
            return false;
        }
        return trimTrailingSlash(a).equals(trimTrailingSlash(b));
    }

    @NonNull
    private static String trimTrailingSlash(@NonNull String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    /**
     * Routes the live page to another chrome://extensions URL without tearing
     * down its WebContents or Surface. Returns false when no page is showing.
     * Main thread only.
     */
    static boolean navigateShown(@NonNull String pageUrl) {
        final ExtensionsPageWindow window = sCurrent;
        if (window == null || window.mClosed || window.mPage == null) {
            return false;
        }
        if (samePageUrl(pageUrl, window.mPage.url)
                || samePageUrl(pageUrl, window.mPendingNavigateUrl)) {
            return true;
        }
        final String pageId = window.mPage.pageId;
        final String target = pageUrl;
        window.mPendingNavigateUrl = target;
        window.mSource.navigatePage(pageId, target,
                new ExtensionsDataSource.PageCallback() {
                    @Override
                    public void onResult(ExtensionsDataSource.Page page, String error) {
                        if (samePageUrl(target, window.mPendingNavigateUrl)) {
                            window.mPendingNavigateUrl = null;
                        }
                        if (window.mClosed) {
                            return;
                        }
                        if (error != null || page == null) {
                            Log.w(TAG, "CEM extensions page navigate rejected: " + error);
                            return;
                        }
                        window.mPage = page;
                        Log.i(TAG, "CEM extensions page navigated to " + page.url);
                    }
                });
        return true;
    }

    /**
     * Closes the live page or cancels an in-flight open. Main thread only.
     * Cancelling matters when the host tab navigates away while the runtime
     * page is still being created: the late result is then closed instead of
     * being shown over the new page.
     */
    static void dismissCurrent() {
        ExtensionsPageWindow opening = sOpening;
        if (opening != null) {
            opening.close();
        }
        ExtensionsPageWindow window = sCurrent;
        if (window != null) {
            window.close();
        }
    }

    private void requestOpen() {
        mSource.openExtensionsPage(mPageUrl, new ExtensionsDataSource.PageCallback() {
            @Override
            public void onResult(ExtensionsDataSource.Page page, String error) {
                if (sOpening == ExtensionsPageWindow.this) {
                    sOpening = null;
                }
                if (mClosed) {
                    // The host left the page (or the view was dismissed)
                    // while the runtime was still opening it.
                    if (page != null) {
                        mSource.closePage(page.pageId);
                    }
                    return;
                }
                if (error != null || page == null) {
                    Log.w(TAG, "CEM extensions page unavailable: " + error);
                    Toast.makeText(mUi, mUi.getString(
                            R.string.cem_extensions_page_failed, String.valueOf(error)),
                            Toast.LENGTH_LONG).show();
                    close();
                    return;
                }
                if (mRequireHostUrl && !ChromeExtensionsEntry.currentTabOnPage()) {
                    Log.i(TAG, "CEM extensions page discarded: host tab left "
                            + "chrome://extensions");
                    mPage = page;
                    close();
                    return;
                }
                mPage = page;
                buildHostView();
                attachToHost();
            }
        });
    }

    private void buildHostView() {
        mRoot = new FrameLayout(mUi);
        // Deliberately transparent. The root spans the whole content view and
        // the inset is implemented as padding, so an opaque background would
        // paint over Chrome's toolbar as well. The page surface itself paints
        // the chrome://theme background once the first frame arrives.
        mRoot.setFocusable(true);
        mRoot.setFocusableInTouchMode(true);
        mRoot.setOnKeyListener(this);
        mRoot.setContentDescription("Chromorph extensions page");

        mSurfaceView = new SurfaceView(mUi);
        // The host tab content is drawn by Chrome's own SurfaceView. A media
        // overlay surface is composited above it while staying inside this
        // window's view hierarchy; the page therefore covers the invalid
        // chrome://extensions error page without becoming a separate window.
        mSurfaceView.setZOrderMediaOverlay(true);
        mSurfaceView.getHolder().addCallback(this);
        mSurfaceView.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                forwardMotion(event);
                return true;
            }
        });
        mRoot.addView(mSurfaceView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        mRoot.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
                updateInset();
            }

            @Override
            public void onViewDetachedFromWindow(View v) {
                if (!mRemoving) {
                    // Chrome replaced its content view (activity recreation)
                    // or removed the host hierarchy. Close the runtime page;
                    // ChromeExtensionsEntry reopens it on the new activity.
                    Log.i(TAG, "CEM extensions page host detached");
                    close();
                }
            }
        });
    }

    private void attachToHost() {
        if (mClosed || mRoot == null) {
            return;
        }
        if (mActivity.isFinishing() || mActivity.isDestroyed()) {
            close();
            return;
        }
        View content = mActivity.findViewById(android.R.id.content);
        if (!(content instanceof ViewGroup)) {
            Log.w(TAG, "CEM extensions page host content unavailable");
            close();
            return;
        }
        mHostContent = (ViewGroup) content;
        if (mRoot.getParent() != null) {
            ((ViewGroup) mRoot.getParent()).removeView(mRoot);
        }
        mHostContent.addView(mRoot, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        mObserver = mRoot.getViewTreeObserver();
        mLayoutListener = this::updateInset;
        mObserver.addOnGlobalLayoutListener(mLayoutListener);
        updateInset();
        mRoot.requestFocus();
        sCurrent = this;
        Log.i(TAG, "CEM extensions page hosted in tab content area");
    }

    /**
     * Keeps the page below Chrome's toolbar as the toolbar moves (the omnibox
     * grows when focused). The content view fills the window; the toolbar's
     * bottom edge is measured in screen coordinates because the two may live
     * in different parents.
     */
    private void updateInset() {
        if (mClosed || mRoot == null || mHostContent == null) {
            return;
        }
        int toolbarBottom = HostToolbarAnchor.toolbarBottomOnScreen(mActivity);
        int[] contentLocation = new int[2];
        mHostContent.getLocationOnScreen(contentLocation);
        int inset = 0;
        if (toolbarBottom > contentLocation[1]) {
            inset = toolbarBottom - contentLocation[1];
        }
        if (inset != mRoot.getPaddingTop()) {
            mRoot.setPadding(0, inset, 0, 0);
        }
    }

    // ------------------------------------------------------------------
    // SurfaceHolder.Callback
    // ------------------------------------------------------------------

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        attachSurface(holder);
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        attachSurface(holder);
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        final ExtensionsDataSource.Page page = mPage;
        if (page == null) {
            return;
        }
        TRANSFER.execute(new Runnable() {
            @Override
            public void run() {
                BinderIpcTransport transport = HostAttachment.binderTransport();
                if (transport != null) {
                    transport.attachPopupSurface(page.pageId, null, 0, 0);
                }
            }
        });
    }

    private void attachSurface(@NonNull SurfaceHolder holder) {
        final ExtensionsDataSource.Page page = mPage;
        final Surface surface = holder.getSurface();
        final android.graphics.Rect frame = holder.getSurfaceFrame();
        final int width = frame != null ? frame.width() : 0;
        final int height = frame != null ? frame.height() : 0;
        if (page == null || surface == null || !surface.isValid()
                || width <= 0 || height <= 0) {
            return;
        }
        TRANSFER.execute(new Runnable() {
            @Override
            public void run() {
                BinderIpcTransport transport = HostAttachment.binderTransport();
                if (transport == null) {
                    return;
                }
                if (!transport.attachPopupSurface(page.pageId, surface, width, height)) {
                    Log.w(TAG, "CEM extensions page surface attach rejected");
                }
            }
        });
    }

    // ------------------------------------------------------------------
    // Input forwarding
    // ------------------------------------------------------------------

    private void forwardMotion(@NonNull MotionEvent event) {
        final ExtensionsDataSource.Page page = mPage;
        if (page == null) {
            return;
        }
        final int kind = isGenericMotion(event) ? INPUT_GENERIC_MOTION : INPUT_TOUCH;
        final MotionEvent copy = MotionEvent.obtain(event);
        if (copy == null) {
            return;
        }
        TRANSFER.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    BinderIpcTransport transport = HostAttachment.binderTransport();
                    if (transport != null) {
                        transport.sendPopupInput(page.pageId, kind, copy);
                    }
                } finally {
                    copy.recycle();
                }
            }
        });
    }

    private static boolean isGenericMotion(@NonNull MotionEvent event) {
        int action = event.getActionMasked();
        return action == MotionEvent.ACTION_SCROLL
                || action == MotionEvent.ACTION_HOVER_MOVE
                || action == MotionEvent.ACTION_HOVER_ENTER
                || action == MotionEvent.ACTION_HOVER_EXIT;
    }

    @Override
    public boolean onKey(View v, int keyCode, KeyEvent event) {
        // The content view only receives keys while it owns focus. Back and
        // Escape are left to Chrome: with no PopupWindow there is no overlay
        // window to dismiss, and Chrome's tab history remains authoritative.
        if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE) {
            return false;
        }
        final ExtensionsDataSource.Page page = mPage;
        if (page == null) {
            return false;
        }
        final KeyEvent copy = new KeyEvent(event);
        TRANSFER.execute(new Runnable() {
            @Override
            public void run() {
                BinderIpcTransport transport = HostAttachment.binderTransport();
                if (transport != null) {
                    transport.sendPopupInput(page.pageId, INPUT_KEY, copy);
                }
            }
        });
        return true;
    }

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    private void close() {
        if (mClosed) {
            return;
        }
        mClosed = true;
        if (sOpening == this) {
            sOpening = null;
        }
        if (sCurrent == this) {
            sCurrent = null;
        }
        if (mObserver != null && mObserver.isAlive() && mLayoutListener != null) {
            mObserver.removeOnGlobalLayoutListener(mLayoutListener);
        }
        mObserver = null;
        mLayoutListener = null;
        if (mRoot != null && mRoot.getParent() instanceof ViewGroup) {
            mRemoving = true;
            ((ViewGroup) mRoot.getParent()).removeView(mRoot);
            mRemoving = false;
        }
        final ExtensionsDataSource.Page page = mPage;
        if (page != null) {
            mSource.closePage(page.pageId);
        }
        mRoot = null;
        mSurfaceView = null;
        mHostContent = null;
    }
}
