// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.ui;

import android.content.Context;
import android.graphics.Rect;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.TextureView;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

import org.cem.loader.annotations.Nullable;

/**
 * {@link TextureView} host for the chrome://extensions management page that
 * participates in the real Android IME and accessibility pipelines. Rendering
 * and the SurfaceTexture lifecycle are unchanged; this subclass only answers
 * the InputConnection/AccessibilityNodeProvider callbacks the framework makes
 * on the view itself, delegating them to {@link RemotePageBridge}.
 */
final class RemotePageTextureView extends TextureView {

    private @Nullable RemotePageBridge mBridge;
    private @Nullable GestureDetector mGestureDetector;

    RemotePageTextureView(Context context) {
        super(context);
    }

    void setRemotePageBridge(@Nullable RemotePageBridge bridge) {
        mBridge = bridge;
    }

    @Override
    public boolean onCheckIsTextEditor() {
        return mBridge != null && mBridge.handleCheckIsTextEditor();
    }

    @Override
    public @Nullable InputConnection onCreateInputConnection(EditorInfo outAttrs) {
        return mBridge == null ? null : mBridge.handleCreateInputConnection(outAttrs);
    }

    @Override
    protected void onFocusChanged(boolean gainFocus, int direction,
                                  @Nullable Rect previouslyFocusedRect) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect);
        if (mBridge != null) {
            mBridge.handleViewFocusChanged(gainFocus);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        if (mBridge != null) {
            mBridge.handleWindowFocusChanged(hasWindowFocus);
        }
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        RemotePageBridge bridge = mBridge;
        if (bridge != null) {
            if (mGestureDetector == null) {
                mGestureDetector = new GestureDetector(getContext(),
                        new GestureDetector.SimpleOnGestureListener() {
                            @Override
                            public void onLongPress(MotionEvent e) {
                                bridge.onLongPress();
                            }
                        });
            }
            mGestureDetector.onTouchEvent(event);
        }
        return super.dispatchTouchEvent(event);
    }
}
