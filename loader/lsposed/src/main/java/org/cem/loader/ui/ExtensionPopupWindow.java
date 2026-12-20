// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.ui;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.PopupWindow;

import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;
import org.cem.loader.capability.CapabilityIds;
import org.cem.loader.engine.HostAttachment;
import org.cem.loader.ipc.binder.BinderIpcTransport;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * Official Chrome half of a grafted extension action popup.
 *
 * <p>Ported from upstream Android {@code ExtensionActionPopup}: the window is
 * anchored to the action button, is not shown until the popup document reports
 * loaded, starts at the upstream 25dp minimum, follows the renderer's
 * auto-resize up to the available decor size, closes on outside touch, and
 * forwards unhandled keys to the page. The difference is the content: instead
 * of an in-process ThinWebView, a real extension renderer in the independent
 * runtime draws into this window's {@link Surface}; touch and key events cross
 * the authenticated Binder session and are injected through the runtime's real
 * {@code EventForwarder}. There is no WebView and no local page copy.
 */
final class ExtensionPopupWindow implements PopupWindow.OnDismissListener,
        SurfaceHolder.Callback, View.OnKeyListener {

    private static final String TAG = "CEM";
    private static final long POLL_INTERVAL_MS = 120;
    private static final long LOAD_TIMEOUT_MS = 20_000;
    /** Upstream extension_action_popup_min_width/height. */
    private static final int MIN_DIP = 25;
    private static final int MARGIN_DP = 8;

    /** Input kinds shared with the runtime popup controller. */
    private static final int INPUT_TOUCH = 1;
    private static final int INPUT_KEY = 2;
    private static final int INPUT_GENERIC_MOTION = 3;

    interface Listener {
        void onClosed(@NonNull ExtensionPopupWindow window);
    }

    /**
     * Surface and input transfers are serialised on one thread: touch events
     * must reach the renderer in order, and a Surface must not be re-attached
     * before the previous transfer completed.
     */
    private static final ExecutorService TRANSFER =
            Executors.newSingleThreadExecutor(new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "cem-popup-transfer");
                    t.setDaemon(true);
                    return t;
                }
            });

    private final Activity mActivity;
    private final Context mUi;
    private final View mAnchor;
    private final ExtensionsDataSource mSource;
    private final String mActionId;
    private final Listener mListener;
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    private @Nullable ExtensionsDataSource.Popup mPopup;
    private @Nullable PopupWindow mWindow;
    private @Nullable RemotePageSurfaceView mSurfaceView;
    private @Nullable RemotePageBridge mRemoteBridge;
    private @Nullable FrameLayout mRoot;

    private int mWidthDip = MIN_DIP;
    private int mHeightDip = MIN_DIP;
    private int mWidthPx;
    private int mHeightPx;
    private boolean mShowing;
    private boolean mClosed;
    private long mOpenedAtMs;

    private final Runnable mPollRunnable = new Runnable() {
        @Override
        public void run() {
            poll();
        }
    };

    private ExtensionPopupWindow(@NonNull Activity activity, @NonNull Context ui,
                                 @NonNull View anchor, @NonNull ExtensionsDataSource source,
                                 @NonNull String actionId, @NonNull Listener listener) {
        mActivity = activity;
        mUi = ui;
        mAnchor = anchor;
        mSource = source;
        mActionId = actionId;
        mListener = listener;
    }

    /**
     * Starts the asynchronous open. The window is created only after the
     * runtime confirms it has a live popup, and shown only after the document
     * reports loaded (upstream shows in {@code onLoaded}).
     */
    @NonNull
    static ExtensionPopupWindow open(@NonNull Activity activity, @NonNull Context ui,
                                     @NonNull View anchor,
                                     @NonNull ExtensionsDataSource source,
                                     @NonNull String actionId,
                                     @NonNull Listener listener) {
        ExtensionPopupWindow popup =
                new ExtensionPopupWindow(activity, ui, anchor, source, actionId, listener);
        popup.requestOpen();
        return popup;
    }

    @NonNull
    String actionId() {
        return mActionId;
    }

    private void requestOpen() {
        mSource.openPopup(mActionId, new ExtensionsDataSource.PopupCallback() {
            @Override
            public void onResult(ExtensionsDataSource.Popup popup, String error) {
                if (mClosed) {
                    if (popup != null) {
                        mSource.closePopup(popup.popupId);
                    }
                    return;
                }
                if (mActivity.isFinishing() || mActivity.isDestroyed()) {
                    if (popup != null) {
                        mSource.closePopup(popup.popupId);
                    }
                    return;
                }
                if (error != null || popup == null) {
                    Log.w(TAG, "CEM extension popup open unavailable: "
                            + (error == null ? "no popup" : error));
                    close();
                    return;
                }
                mPopup = popup;
                mWidthDip = Math.max(MIN_DIP, popup.widthDip);
                mHeightDip = Math.max(MIN_DIP, popup.heightDip);
                mOpenedAtMs = SystemClock.uptimeMillis();
                buildWindow();
                if (mSurfaceView != null) {
                    mRemoteBridge = new RemotePageBridge(mSurfaceView, mActivity,
                            mSource, popup.popupId,
                            CapabilityIds.ENGINE_EXTENSION_POPUP);
                    mSurfaceView.setRemotePageBridge(mRemoteBridge);
                }
                mHandler.post(mPollRunnable);
            }
        });
    }

    private void buildWindow() {
        mRoot = new FrameLayout(mUi);
        mRoot.setFocusable(true);
        mRoot.setFocusableInTouchMode(true);
        mRoot.setOnKeyListener(this);

        mSurfaceView = new RemotePageSurfaceView(mUi);
        mSurfaceView.setFocusable(true);
        mSurfaceView.setFocusableInTouchMode(true);
        mSurfaceView.getHolder().addCallback(this);
        mSurfaceView.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    // The IME is served by this view; it must own focus, not
                    // the popup's root container.
                    v.requestFocus();
                }
                forwardMotion(event);
                return true;
            }
        });
        mRoot.addView(mSurfaceView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        PopupWindow window = new PopupWindow(mRoot,
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.setOutsideTouchable(true);
        window.setFocusable(true);
        window.setTouchable(true);
        window.setElevation(elevationPx());
        window.setOnDismissListener(this);
        mWindow = window;
        applyPreferredSize();
    }

    private void applyPreferredSize() {
        int width = Math.max(1, dipToPx(Math.max(MIN_DIP, mWidthDip)));
        int height = Math.max(1, dipToPx(Math.max(MIN_DIP, mHeightDip)));
        // Upstream caps the popup to the decor (ExtensionActionPopup's
        // resizeDueToAutoResize); the window must never exceed the host view.
        width = Math.min(width, Math.max(1, availableWidthPx()));
        height = Math.min(height, Math.max(1, availableHeightPx()));
        if (width == mWidthPx && height == mHeightPx) {
            return;
        }
        mWidthPx = width;
        mHeightPx = height;
        if (mWindow != null) {
            mWindow.setWidth(width);
            mWindow.setHeight(height);
        }
        if (mShowing) {
            updateWindowPosition();
        }
    }

    private void showWhenLoaded() {
        if (mShowing || mClosed || mWindow == null) {
            return;
        }
        if (mActivity.isFinishing() || mActivity.isDestroyed()
                || !mAnchor.isAttachedToWindow()) {
            close();
            return;
        }
        applyPreferredSize();
        int[] anchorLocation = new int[2];
        mAnchor.getLocationOnScreen(anchorLocation);
        int xoff = horizontalOffset(anchorLocation[0]);
        try {
            mWindow.showAsDropDown(mAnchor, xoff, 0, Gravity.NO_GRAVITY);
        } catch (Throwable t) {
            Log.w(TAG, "CEM extension popup cannot show: " + t);
            close();
            return;
        }
        mShowing = true;
        if (mRoot != null) {
            mRoot.requestFocus();
        }
        if (mSurfaceView != null) {
            mSurfaceView.requestFocus();
        }
        int[] popupLocation = new int[2];
        if (mRoot != null) {
            mRoot.getLocationOnScreen(popupLocation);
        }
        Log.i(TAG, "CEM extension popup shown: " + mPopup.popupId
                + " size=" + mWidthPx + "x" + mHeightPx
                + " at=" + popupLocation[0] + "," + popupLocation[1]);
    }

    private int horizontalOffset(int anchorScreenX) {
        int margin = dp(MARGIN_DP);
        int xoff = (mAnchor.getWidth() - mWidthPx) / 2;
        int left = anchorScreenX + xoff;
        if (left < margin) {
            xoff += margin - left;
            left = anchorScreenX + xoff;
        }
        int rightLimit = availableWidthPx() - margin;
        if (left + mWidthPx > rightLimit) {
            xoff -= (left + mWidthPx) - rightLimit;
        }
        return xoff;
    }

    private void updateWindowPosition() {
        if (mWindow == null || !mShowing) {
            return;
        }
        int[] anchorLocation = new int[2];
        mAnchor.getLocationOnScreen(anchorLocation);
        try {
            mWindow.update(mAnchor, horizontalOffset(anchorLocation[0]), 0,
                    mWidthPx, mHeightPx);
        } catch (Throwable t) {
            Log.w(TAG, "CEM extension popup resize failed: " + t);
        }
    }

    private void poll() {
        if (mClosed || mPopup == null) {
            return;
        }
        final ExtensionsDataSource.Popup popup = mPopup;
        mSource.popupState(popup.popupId, new ExtensionsDataSource.PopupStateCallback() {
            @Override
            public void onResult(boolean loaded, boolean closed, int widthDip,
                                 int heightDip, boolean rendererVerified,
                                 String rendererOrigin, String rendererSiteUrl,
                                 String error) {
                if (mClosed) {
                    return;
                }
                if (error != null) {
                    Log.w(TAG, "CEM extension popup state unavailable: " + error);
                    close();
                    return;
                }
                if (closed) {
                    // window.close() in the popup document; upstream dismisses
                    // the window from onClose().
                    close();
                    return;
                }
                if (widthDip > 0 && heightDip > 0) {
                    mWidthDip = Math.max(MIN_DIP, widthDip);
                    mHeightDip = Math.max(MIN_DIP, heightDip);
                    applyPreferredSize();
                }
                if (loaded) {
                    // A loaded flag alone is insufficient.  The runtime must
                    // have completed its live RenderFrameHost, origin and
                    // ProcessMap proof before the host presents a surface.
                    // This remains a fail-closed check when an older runtime
                    // omits the structured evidence fields.
                    if (!rendererVerified) {
                        Log.w(TAG, "CEM extension popup renderer proof unavailable"
                                + ": origin=" + rendererOrigin
                                + " site=" + rendererSiteUrl);
                        close();
                        return;
                    }
                    Log.i(TAG, "CEM extension popup renderer verified: origin="
                            + rendererOrigin + " site=" + rendererSiteUrl);
                    showWhenLoaded();
                } else if (SystemClock.uptimeMillis() - mOpenedAtMs > LOAD_TIMEOUT_MS) {
                    Log.w(TAG, "CEM extension popup did not load within "
                            + LOAD_TIMEOUT_MS + " ms; closing");
                    close();
                    return;
                }
                mHandler.postDelayed(mPollRunnable, POLL_INTERVAL_MS);
            }
        });
    }

    /** Closes the window and destroys the runtime popup. */
    void close() {
        if (mClosed) {
            return;
        }
        mClosed = true;
        mHandler.removeCallbacksAndMessages(null);
        if (mRemoteBridge != null) {
            mRemoteBridge.dispose();
            mRemoteBridge = null;
        }
        if (mSurfaceView != null) {
            mSurfaceView.setRemotePageBridge(null);
        }
        if (mWindow != null) {
            mWindow.setOnDismissListener(null);
            try {
                mWindow.dismiss();
            } catch (Throwable ignored) {
            }
        }
        mShowing = false;
        if (mSurfaceView != null) {
            mSurfaceView.getHolder().removeCallback(this);
        }
        if (mPopup != null) {
            mSource.closePopup(mPopup.popupId);
        }
        mListener.onClosed(this);
    }

    @Override
    public void onDismiss() {
        // Outside touch, back key or focus loss. The runtime popup must be
        // destroyed too; close() is idempotent.
        close();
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
        if (mSurfaceView != null && mPopup != null) {
            int[] location = new int[2];
            mSurfaceView.getLocationOnScreen(location);
            Log.i(TAG, "CEM popup surface layout: " + mPopup.popupId
                    + " size=" + width + "x" + height
                    + " at=" + location[0] + "," + location[1]);
        }
        attachSurface(holder);
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        final ExtensionsDataSource.Popup popup = mPopup;
        if (popup == null) {
            return;
        }
        Log.i(TAG, "CEM popup surface detached: " + popup.popupId);
        TRANSFER.execute(new Runnable() {
            @Override
            public void run() {
                BinderIpcTransport transport = HostAttachment.binderTransport();
                if (transport != null) {
                    transport.attachPopupSurface(popup.popupId, null, 0, 0);
                }
            }
        });
    }

    private void attachSurface(@NonNull SurfaceHolder holder) {
        final ExtensionsDataSource.Popup popup = mPopup;
        final Surface surface = holder.getSurface();
        final android.graphics.Rect frame = holder.getSurfaceFrame();
        final int width = frame != null ? frame.width() : 0;
        final int height = frame != null ? frame.height() : 0;
        if (popup == null || surface == null || !surface.isValid()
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
                if (!transport.attachPopupSurface(popup.popupId, surface, width, height)) {
                    Log.w(TAG, "CEM popup surface attach rejected: " + popup.popupId);
                } else {
                    Log.i(TAG, "CEM popup surface attached " + width + "x" + height
                            + ": " + popup.popupId);
                }
            }
        });
    }

    // ------------------------------------------------------------------
    // Input forwarding
    // ------------------------------------------------------------------

    private void forwardMotion(@NonNull MotionEvent event) {
        final ExtensionsDataSource.Popup popup = mPopup;
        if (popup == null) {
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
                        transport.sendPopupInput(popup.popupId, kind, copy);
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
        if (mPopup == null) {
            return false;
        }
        // Back/Escape belong to the host window, matching a focusable popup
        // in upstream Chrome; they must not be typed into the page.
        if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (event.getAction() == KeyEvent.ACTION_UP) {
                close();
            }
            return true;
        }
        final ExtensionsDataSource.Popup popup = mPopup;
        final KeyEvent copy = new KeyEvent(event);
        TRANSFER.execute(new Runnable() {
            @Override
            public void run() {
                BinderIpcTransport transport = HostAttachment.binderTransport();
                if (transport != null) {
                    transport.sendPopupInput(popup.popupId, INPUT_KEY, copy);
                }
            }
        });
        return true;
    }

    // ------------------------------------------------------------------
    // Host resources
    // ------------------------------------------------------------------

    private int availableWidthPx() {
        View decor = mActivity.getWindow() == null
                ? null : mActivity.getWindow().getDecorView();
        if (decor != null && decor.getWidth() > 0) {
            return decor.getWidth();
        }
        return mActivity.getResources().getDisplayMetrics().widthPixels;
    }

    private int availableHeightPx() {
        View decor = mActivity.getWindow() == null
                ? null : mActivity.getWindow().getDecorView();
        if (decor != null && decor.getHeight() > 0) {
            return decor.getHeight();
        }
        return mActivity.getResources().getDisplayMetrics().heightPixels;
    }

    private int elevationPx() {
        try {
            int id = mActivity.getResources().getIdentifier(
                    "extension_action_popup_elevation", "dimen",
                    mActivity.getPackageName());
            if (id != 0) {
                int px = mActivity.getResources().getDimensionPixelSize(id);
                if (px > 0) {
                    return px;
                }
            }
        } catch (Throwable ignored) {
        }
        return dp(6);
    }

    private int dipToPx(int dip) {
        return Math.round(dip * mUi.getResources().getDisplayMetrics().density);
    }

    private int dp(int value) {
        return Math.round(value * mUi.getResources().getDisplayMetrics().density);
    }
}
