// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.ui;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.PopupWindow;
import android.widget.Toast;

import org.cem.loader.R;
import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;
import org.cem.loader.engine.HostAttachment;
import org.cem.loader.ipc.binder.BinderIpcTransport;

import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * Official Chrome half of the upstream chrome://extensions management page.
 *
 * <p>The page itself is a real WebContents in the independent extension
 * runtime, served at chrome://extensions by the runtime's port of the
 * upstream Thorium ExtensionsUI data source. This window only hosts it inside
 * the official Chrome Activity: a full-screen {@link SurfaceView} supplies
 * the output Surface, and touch/key events cross the authenticated Binder
 * session into the runtime's real {@code EventForwarder}, exactly like the
 * action popup. There is no WebView, no local page copy and no reimplemented
 * management UI.
 */
final class ExtensionsPageWindow implements PopupWindow.OnDismissListener,
        SurfaceHolder.Callback, View.OnKeyListener {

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
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    /** The window currently hosting a page, if any. Main thread only. */
    private static volatile ExtensionsPageWindow sCurrent;
    /** The window with a runtime open request in flight, if any. Main thread only. */
    private static ExtensionsPageWindow sOpening;

    private final boolean mRequireHostUrl;
    private ExtensionsDataSource.Page mPage;
    private PopupWindow mWindow;
    private SurfaceView mSurfaceView;
    private FrameLayout mRoot;
    private boolean mClosed;
    /** True only when a back gesture/key was the cause of this close. */
    private boolean mBackHandled;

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
     * Opens the page; the window appears only after the runtime has a live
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

    /** True while a page window is live; main thread only. */
    static boolean isShowing() {
        ExtensionsPageWindow window = sCurrent;
        return window != null && !window.mClosed && window.mWindow != null
                && window.mWindow.isShowing();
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
     * Closes the live page window or cancels an in-flight open. Main thread
     * only. Cancelling matters when the host tab navigates away while the
     * runtime page is still being created: the late result is then closed
     * instead of being shown over the new page.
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
                    // The host left the page (or the window was dismissed)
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
                buildWindow();
                showWindow();
            }
        });
    }

    private void buildWindow() {
        mRoot = new FrameLayout(mUi);
        // Match the host theme until the page's first frame; the page paints
        // its own background from the vendored chrome://theme colors.
        android.util.TypedValue background = new android.util.TypedValue();
        mUi.getTheme().resolveAttribute(android.R.attr.colorBackground, background, true);
        mRoot.setBackgroundColor(background.data);
        mRoot.setFocusable(true);
        mRoot.setFocusableInTouchMode(true);
        mRoot.setOnKeyListener(this);

        mSurfaceView = new SurfaceView(mUi);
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

        PopupWindow window = new PopupWindow(mRoot,
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT);
        window.setBackgroundDrawable(new ColorDrawable(Color.WHITE));
        window.setFocusable(true);
        window.setTouchable(true);
        window.setOutsideTouchable(false);
        window.setOnDismissListener(this);
        mWindow = window;
    }

    private void showWindow() {
        if (mClosed || mWindow == null) {
            return;
        }
        if (mActivity.isFinishing() || mActivity.isDestroyed()) {
            close();
            return;
        }
        try {
            View decor = mActivity.getWindow().getDecorView();
            // Keep Chrome's own toolbar and omnibox visible: the official host
            // navigated a real tab to chrome://extensions, and the address bar
            // shows that URL. Only the tab's content area is covered by the
            // runtime page.
            int top = HostToolbarAnchor.contentTopPx(mActivity);
            int available = decor.getHeight() - top;
            if (top > 0 && available > 0) {
                mWindow.setWidth(ViewGroup.LayoutParams.MATCH_PARENT);
                mWindow.setHeight(available);
                mWindow.showAtLocation(decor, Gravity.TOP | Gravity.START, 0, top);
            } else {
                mWindow.showAtLocation(decor, Gravity.FILL, 0, 0);
            }
            sCurrent = this;
            mRoot.requestFocus();
            registerBackCallback();
        } catch (Throwable t) {
            Log.w(TAG, "CEM extensions page cannot show: " + t);
            close();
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
        // Back/Escape close the page and belong to the host window.
        if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (event.getAction() == KeyEvent.ACTION_UP) {
                handleBack();
            }
            return true;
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

    /** A real back key/gesture: close and hand the key back to Chrome. */
    private void handleBack() {
        mBackHandled = true;
        Log.i(TAG, "CEM extensions page back");
        close();
        // The host tab still sits on its committed chrome://extensions entry.
        // Hand the key back to Chrome after the overlay is gone so its own
        // history/back stack stays authoritative.
        postBackToHost();
    }

    private void postBackToHost() {
        mHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!mActivity.isFinishing() && !mActivity.isDestroyed()) {
                    mActivity.onBackPressed();
                }
            }
        }, 80);
    }

    /**
     * Registers a back callback on the page's own window. A focusable
     * PopupWindow otherwise owns back; register at overlay priority so the
     * page sees the gesture before the window's default dismiss handler and
     * can tell a real back from a dismissal caused by focus loss (for
     * example when a Chrome menu opens on top).
     */
    private void registerBackCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return;
        }
        try {
            BackCallbackApi33.register(this);
        } catch (Throwable t) {
            Log.w(TAG, "CEM extensions page back callback unavailable: " + t);
        }
    }

    /** API 33+ types live in their own class so API 31/32 never resolve them. */
    private static final class BackCallbackApi33 {
        static void register(@NonNull final ExtensionsPageWindow window) {
            OnBackInvokedDispatcher dispatcher =
                    window.mRoot.findOnBackInvokedDispatcher();
            if (dispatcher == null) {
                return;
            }
            dispatcher.registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_OVERLAY,
                    new OnBackInvokedCallback() {
                        @Override
                        public void onBackInvoked() {
                            window.handleBack();
                        }
                    });
        }
    }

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
        final ExtensionsDataSource.Page page = mPage;
        if (mWindow != null) {
            mWindow.dismiss();
            mWindow = null;
        }
        if (page != null) {
            mSource.closePage(page.pageId);
        }
    }

    @Override
    public void onDismiss() {
        // Dismissal can also come from the system back dispatcher (predictive
        // back dismisses the PopupWindow without going through onKey) or from
        // the Activity going away. Route it through the same close path so the
        // runtime page never leaks.
        final boolean systemDismiss = !mClosed;
        Log.i(TAG, "CEM extensions page dismissed: system=" + systemDismiss
                + " back=" + mBackHandled);
        if (sCurrent == this) {
            sCurrent = null;
        }
        if (!mClosed) {
            mClosed = true;
            if (mPage != null) {
                mSource.closePage(mPage.pageId);
            }
        }
        if (!systemDismiss) {
            return;
        }
        if (mBackHandled && ChromeExtensionsEntry.currentTabOnPage()) {
            // A back dismissal leaves Chrome's tab on its committed
            // chrome://extensions entry; hand the key back so Chrome's own
            // history resolves it.
            postBackToHost();
        }
        // Any other dismissal (a Chrome menu taking focus, the activity
        // going away) is not a navigation: leave Chrome's URL untouched. The
        // toolbar entry reopens the page; a back press is handled by Chrome
        // itself once the overlay is gone.
    }
}
