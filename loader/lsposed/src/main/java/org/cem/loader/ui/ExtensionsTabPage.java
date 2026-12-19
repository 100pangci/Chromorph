// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.ui;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;
import android.widget.TextView;

import org.cem.loader.R;
import org.cem.loader.annotations.NonNull;
import org.cem.loader.capability.CapabilityIds;
import org.cem.loader.annotations.Nullable;
import org.cem.loader.engine.HostAttachment;
import org.cem.loader.host.ExtensionsUrl;
import org.cem.loader.host.HostTabBridge;
import org.cem.loader.host.HostTabContext;
import org.cem.loader.host.NativePageSemantics;
import org.cem.loader.host.NavigationMirror;
import org.cem.loader.ipc.IpcPeer;
import org.cem.loader.ipc.binder.BinderIpcTransport;

import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * The management page installed as the tab's real {@code NativePage}.
 *
 * <p>Official Chrome 158 has no compiled extension WebUI, so the first-choice
 * route (host WebUIConfig serving chrome://extensions) is impossible. This
 * class takes the documented fallback: it implements the host's own
 * {@code NativePage} interface (discovered reflectively as the type of
 * {@code TabImpl}'s native-page field) and is returned from the host's
 * {@code TabDelegateFactory.createNativePage} seam for the tab's navigation
 * to the host-registered {@code chrome-native://extensions} URL (Chrome's own
 * Java-page scheme; the URL is translated back to chrome://extensions only
 * for the runtime). Chrome's own native-page
 * lifecycle then owns the page: it installs the view through
 * {@link org.chromium.chrome.browser.tab.TabImpl#getView()} into the
 * compositor, pushes the page URL/title into the active navigation entry,
 * notifies observers, captures the tab thumbnail from {@code View.draw}, and
 * calls {@code destroy()} when the page is replaced or the tab closes.
 *
 * <p>The view is a {@link TextureView}: the runtime renders the real upstream
 * chrome://extensions WebContents into a {@link SurfaceTexture} owned by this
 * view, so the page participates in the normal view hierarchy (unlike a
 * SurfaceView, it also renders into the thumbnail readback). Touch and key
 * events cross the authenticated Binder session into the runtime's real
 * {@code EventForwarder}. There is no Activity-root overlay, no PopupWindow,
 * no z-order override and no second browser.
 */
final class ExtensionsTabPage {

    private static final String TAG = "CEM";

    private static final int INPUT_TOUCH = 1;
    private static final int INPUT_KEY = 2;
    private static final int INPUT_GENERIC_MOTION = 3;

    /** The runtime page opens after the engine session usually attaches. */
    private static final long ENGINE_WAIT_MS = 700;
    private static final int ENGINE_WAIT_ATTEMPTS = 12;
    /** Poll interval for the real page title and load state. */
    private static final long STATE_POLL_MS = 500;
    /** A page whose state reads keep failing is gone; stop polling it. */
    private static final int MAX_STATE_ERRORS = 5;
    /** How long a destroyed proxy's runtime page is kept for tab freeze/restore. */
    private static final long ORPHAN_KEEP_MS = 60_000;

    private static final ExecutorService TRANSFER =
            Executors.newSingleThreadExecutor(new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "cem-tab-page-transfer");
                    t.setDaemon(true);
                    return t;
                }
            });

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    // Main-thread only. Frozen tabs keep their Session across NativePage proxies.
    private static final Set<Session> SESSIONS = Collections.newSetFromMap(new WeakHashMap<>());

    /** Retire only pages opened or opening on this exact Binder connection. */
    static void onPeerRetired(@NonNull IpcPeer peer) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            MAIN.post(() -> onPeerRetired(peer));
            return;
        }
        for (Session session : new ArrayList<>(SESSIONS)) {
            if (session.owner == peer && session.page != null) {
                session.page.retireRuntimePage();
            }
        }
    }

    /** One live runtime page shared by successive proxy instances of one tab. */
    static final class Session {
        final ExtensionsDataSource source;
        /**
         * The host tab is held weakly: the graft's session map is keyed by the
         * tab, and a strong field here would make every value retain its own
         * key, so a closed tab could never be collected.
         */
        private final WeakReference<Object> tabRef;
        /**
         * Explicit host-entry to runtime-entry identity mapping. Runtime
         * routes are mirrored into the host history by entry identity, never
         * by URL equality; see {@link NavigationMirror}.
         */
        final NavigationMirror mirror = new NavigationMirror();
        @Nullable volatile String pageId;
        @Nullable volatile IpcPeer owner;
        boolean recovering;
        boolean extensionDocument;
        /**
         * Engine session the page id was created under. A reply delivered
         * after the Binder session reconnected belongs to a page this host no
         * longer owns; it must not mutate the new session's state.
         */
        String ipcSessionId = "";
        long ipcSessionGeneration;
        /** Host tab document identity this runtime page was opened for. */
        @Nullable HostTabContext document;
        String url;
        /** Runtime NavigationEntry unique id currently shown, or NONE. */
        int runtimeEntryId = NavigationMirror.NONE;
        /** Host NavigationController entry index this page is installed on. */
        int hostEntryIndex = NavigationMirror.NONE;
        int hostEntryCount;
        /** Monotonic token for runtime navigation requests; late replies drop. */
        long navigationSeq;
        String title = "";
        boolean loaded;
        boolean closed;
        boolean opening;
        int attempts;
        /** Consecutive failed state polls; a dead page stops polling. */
        int stateErrors;
        boolean destroyRequested;
        long orphanedAtMs;
        @Nullable Surface pendingSurface;
        int pendingWidth;
        int pendingHeight;
        @Nullable Surface attachedSurface;
        int attachedWidth;
        int attachedHeight;
        /** The proxy currently installed for this tab, if any. */
        @Nullable ExtensionsTabPage page;

        Session(@NonNull ExtensionsDataSource source, @NonNull Object tab) {
            this.source = source;
            this.tabRef = new WeakReference<>(tab);
            SESSIONS.add(this);
        }

        @Nullable
        Object tab() {
            return tabRef.get();
        }

        boolean hasPage() {
            return pageId != null && !closed;
        }
    }

    private final Session mSession;
    private final Class<?> mNativePageClass;
    @Nullable private final Class<?> mThumbnailProviderClass;
    @NonNull private final NativePageSemantics.Resolution mSemantics;
    @Nullable private final String mTabImplClassName;
    private final Context mViewContext;
    private final Context mResourceContext;
    private final Object mProxy;

    private RemotePageTextureView mView;
    @Nullable private RemotePageBridge mRemoteBridge;
    private TextView mFailure;
    private FrameLayout mRoot;
    private boolean mProxyDestroyed;
    private final Runnable mOpenRunnable = this::openWhenReady;
    private int mWidth;
    private int mHeight;

    // Top browser-controls offset (see startToolbarInsetTracking).
    @Nullable private Activity mHostActivity;
    @Nullable private View mHostToolbar;
    @Nullable private ViewTreeObserver mToolbarObserver;
    @Nullable private ViewTreeObserver.OnPreDrawListener mToolbarInsetListener;
    private boolean mToolbarInsetApplied;
    private int mToolbarRefBottom;
    private int mToolbarRefRootTop;
    private int mToolbarRefHeight;
    private final int[] mTmpLocation = new int[2];

    private final Runnable mPollRunnable = new Runnable() {
        @Override
        public void run() {
            pollState();
        }
    };

    private ExtensionsTabPage(@NonNull Session session, @NonNull Class<?> nativePageClass,
                              @Nullable Class<?> thumbnailProviderClass,
                              @NonNull NativePageSemantics.Resolution semantics,
                              @Nullable String tabImplClassName,
                              @NonNull Context viewContext, @NonNull Context resourceContext) {
        mSession = session;
        mNativePageClass = nativePageClass;
        mThumbnailProviderClass = thumbnailProviderClass;
        mSemantics = semantics;
        mTabImplClassName = tabImplClassName;
        mViewContext = viewContext;
        mResourceContext = resourceContext;
        final Class<?>[] interfaces = thumbnailProviderClass == null
                ? new Class<?>[] {nativePageClass}
                : new Class<?>[] {nativePageClass, thumbnailProviderClass};
        mProxy = Proxy.newProxyInstance(nativePageClass.getClassLoader(),
                interfaces, new NativePageHandler());
        buildView();
        if (mSession.hasPage()) {
            showRuntimePage();
            return;
        }
        // TabCreator must return a concrete TabImpl before a document grant
        // can be associated with it. Never resolve a grant by URL alone.
        if (mSession.url.startsWith(ExtensionsUrl.DOCUMENT_PREFIX)) MAIN.post(mOpenRunnable);
        else openWhenReady();
    }

    /**
     * Creates the interaction bridge for the session's live page. A revived
     * NativePage (tab switched back) reuses the runtime page but has a new
     * view, so the bridge is attached to the view, not to the session.
     */
    private void ensureRemoteBridge() {
        if (mRemoteBridge != null || mProxyDestroyed
                || mSession.pageId == null || mSession.closed || !ownsPeer()) {
            return;
        }
        mRemoteBridge = new RemotePageBridge(mView, activityFrom(mViewContext),
                mSession.source, mSession.pageId,
                CapabilityIds.ENGINE_EXTENSIONS_PAGE);
        mView.setRemotePageBridge(mRemoteBridge);
    }

    /** Creates one proxy page for {@code tab} and installs it as the native page. */
    @NonNull
    static ExtensionsTabPage create(@NonNull Session session, @NonNull Class<?> nativePageClass,
                                    @Nullable Class<?> thumbnailProviderClass,
                                    @NonNull NativePageSemantics.Resolution semantics,
                                    @Nullable String tabImplClassName,
                                    @NonNull Context viewContext,
                                    @NonNull Context resourceContext) {
        return new ExtensionsTabPage(session, nativePageClass, thumbnailProviderClass,
                semantics, tabImplClassName, viewContext, resourceContext);
    }

    /** The object returned from {@code TabDelegateFactory.createNativePage}. */
    @NonNull
    Object proxy() {
        return mProxy;
    }

    @NonNull
    Session session() {
        return mSession;
    }

    boolean isOurProxy(@Nullable Object candidate) {
        return candidate == mProxy;
    }

    boolean visibleForPrompt() {
        return !mProxyDestroyed && mSession.loaded && !mSession.closed && ownsPeer()
                && mRoot != null && mRoot.isAttachedToWindow() && mRoot.isShown();
    }

    boolean isProxyDestroyed() {
        return mProxyDestroyed;
    }

    // ------------------------------------------------------------------
    // View
    // ------------------------------------------------------------------

    private void buildView() {
        // A TextureView draws nothing into a software canvas, so Chrome's
        // thumbnail fallback (TabContentManager#readbackNativeView ->
        // View.draw) would capture only the background. Paint the texture's
        // last frame instead whenever the host draws this view in software
        // (tab switcher thumbnails); hardware rendering is untouched.
        mRoot = new FrameLayout(mViewContext) {
            @Override
            public void onVisibilityAggregated(boolean visible) {
                super.onVisibilityAggregated(visible);
                if (mSession.recovering && !mProxyDestroyed) {
                    MAIN.removeCallbacks(mOpenRunnable);
                    if (visible) MAIN.post(mOpenRunnable);
                }
            }

            @Override
            public void draw(@NonNull Canvas canvas) {
                if (!canvas.isHardwareAccelerated()) {
                    if (drawFrame(canvas)) {
                        return;
                    }
                }
                super.draw(canvas);
            }
        };
        mRoot.setBackgroundColor(Color.WHITE);
        mRoot.setContentDescription("Chromorph extensions page");

        mView = new RemotePageTextureView(mViewContext);
        mView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) {
                onTextureAvailable(texture, width, height);
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int width, int height) {
                onTextureSizeChanged(texture, width, height);
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
                onTextureDestroyed();
                // The runtime must detach the Surface before the texture is
                // released; the transfer is queued on the ordered executor and
                // the Surface object is already invalid, which the runtime's
                // surface listener handles.
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture texture) {
                // First real frame arrived; the white fallback is no longer
                // visible underneath the texture.
            }
        });
        mView.setFocusable(true);
        mView.setFocusableInTouchMode(true);
        mView.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    v.requestFocus();
                }
                forwardMotion(event);
                return true;
            }
        });
        mView.setOnKeyListener(new View.OnKeyListener() {
            @Override
            public boolean onKey(View v, int keyCode, KeyEvent event) {
                return forwardKey(keyCode, event);
            }
        });
        mRoot.addView(mView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        mFailure = new TextView(mViewContext);
        mFailure.setTextColor(Color.DKGRAY);
        mFailure.setText(mResourceContext.getString(R.string.cem_extensions_page_failed,
                mResourceContext.getString(R.string.cem_extensions_page_starting)));
        mView.setVisibility(View.VISIBLE);
        mFailure.setVisibility(View.GONE);
        mRoot.addView(mFailure, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.CENTER));

        mRoot.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
                startToolbarInsetTracking();
            }

            @Override
            public void onViewDetachedFromWindow(View v) {
                stopToolbarInsetTracking();
            }
        });
    }

    /**
     * Offsets the page below Chrome's top browser controls while the tab is
     * attached.
     *
     * <p>A NativePage's view lives in the compositor view holder, which spans
     * the window from below the status bar; Chrome's address bar and toolbar
     * are drawn over the top of it. Upstream native pages therefore offset
     * themselves by the browser controls (RecentTabsPage observes
     * {@code BrowserControlsStateProvider#getTopControlsHeight/getContentOffset}).
     * This view has no compiled browser-product wiring, so it measures the
     * host's own toolbar view instead: at rest the page is padded below the
     * toolbar, and when Chrome slides the top controls away (scrolling), the
     * page translates with them exactly as upstream does, using the same
     * view-level mechanism rather than a second window. Without this the
     * upstream extensions page's own toolbar (☰ Extensions / search /
     * Developer mode) would sit behind Chrome's address bar.
     */
    private void startToolbarInsetTracking() {
        if (mToolbarInsetListener != null || mProxyDestroyed) {
            return;
        }
        Activity activity = activityFrom(mViewContext);
        if (activity == null) {
            activity = ExtensionToolbarInjector.currentActivity();
        }
        if (activity == null) {
            return;
        }
        mHostActivity = activity;
        mHostToolbar = HostToolbarAnchor.toolbarView(activity);
        if (mHostToolbar == null) {
            return;
        }
        mToolbarObserver = mRoot.getViewTreeObserver();
        mToolbarInsetListener = new ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
                updateToolbarInset();
                return true;
            }
        };
        mToolbarObserver.addOnPreDrawListener(mToolbarInsetListener);
        updateToolbarInset();
    }

    private void stopToolbarInsetTracking() {
        if (mToolbarObserver != null && mToolbarInsetListener != null
                && mToolbarObserver.isAlive()) {
            mToolbarObserver.removeOnPreDrawListener(mToolbarInsetListener);
        }
        mToolbarObserver = null;
        mToolbarInsetListener = null;
        mHostToolbar = null;
        mToolbarInsetApplied = false;
        mToolbarRefBottom = 0;
        mToolbarRefRootTop = 0;
        mToolbarRefHeight = 0;
    }

    /** Applies the resting inset once, then translates with the moving toolbar. */
    private void updateToolbarInset() {
        if (mProxyDestroyed || !mRoot.isAttachedToWindow()) {
            return;
        }
        Activity activity = mHostActivity;
        View toolbar = mHostToolbar;
        if (activity == null) {
            return;
        }
        if (toolbar == null || !toolbar.isAttachedToWindow() || toolbar.getHeight() == 0) {
            // The activity rebuilt its window (rotation); re-anchor.
            toolbar = HostToolbarAnchor.toolbarView(activity);
            if (toolbar == null || toolbar.getHeight() == 0) {
                return;
            }
            mHostToolbar = toolbar;
            mToolbarInsetApplied = false;
            mView.setTranslationY(0f);
        }
        toolbar.getLocationOnScreen(mTmpLocation);
        int toolbarBottom = mTmpLocation[1] + toolbar.getHeight();
        mRoot.getLocationOnScreen(mTmpLocation);
        int rootTop = mTmpLocation[1];
        int inset = Math.max(0, toolbarBottom - rootTop);
        int toolbarHeight = toolbar.getHeight();
        if (!mToolbarInsetApplied
                || (rootTop == mToolbarRefRootTop && toolbarHeight != mToolbarRefHeight)) {
            // Resting layout: place the page directly below the toolbar. The
            // TextureView's size change reaches the runtime page as a normal
            // surface resize.
            mRoot.setPadding(0, inset, 0, 0);
            mToolbarInsetApplied = true;
            mToolbarRefBottom = toolbarBottom;
            mToolbarRefRootTop = rootTop;
            mToolbarRefHeight = toolbarHeight;
            mView.setTranslationY(0f);
            return;
        }
        // The address bar has not moved and the root has not been re-laid:
        // the delta is Chrome sliding the top controls (dynamic toolbar).
        // Upstream native pages move their view with the controls instead of
        // resizing it.
        int delta = toolbarBottom - mToolbarRefBottom;
        if (delta != (int) mView.getTranslationY()) {
            mView.setTranslationY(delta);
        }
    }

    /** Unwraps a context chain to the hosting activity, or null. */
    @Nullable
    private static Activity activityFrom(@Nullable Context context) {
        Context current = context;
        while (current instanceof ContextWrapper) {
            if (current instanceof Activity) {
                return (Activity) current;
            }
            current = ((ContextWrapper) current).getBaseContext();
        }
        return current instanceof Activity ? (Activity) current : null;
    }

    private void onTextureAvailable(@NonNull SurfaceTexture texture, int width, int height) {
        if (mProxyDestroyed) {
            return;
        }
        mWidth = width;
        mHeight = height;
        texture.setDefaultBufferSize(width, height);
        Surface surface = new Surface(texture);
        attachSurface(surface, width, height);
    }

    private void onTextureSizeChanged(@NonNull SurfaceTexture texture, int width, int height) {
        if (mProxyDestroyed) {
            return;
        }
        mWidth = width;
        mHeight = height;
        texture.setDefaultBufferSize(width, height);
        Surface surface = mSession.pendingSurface != null
                ? mSession.pendingSurface : mSession.attachedSurface;
        if (surface != null) {
            // Re-attach the same producer with the new buffer size; the
            // runtime resizes the compositor surface from the dimensions.
            attachSurface(surface, width, height);
        }
    }

    private void onTextureDestroyed() {
        detachSurface();
    }

    /** Binder transfers run off-thread and can outlive the page that queued them. */
    @Nullable
    private BinderIpcTransport pageTransport(String pageId) {
        IpcPeer owner = mSession.owner;
        if (owner == null || !pageId.equals(mSession.pageId)) return null;
        BinderIpcTransport transport = HostAttachment.binderTransport();
        return owner == HostAttachment.peer() ? transport : null;
    }

    private void attachSurface(@NonNull Surface surface, int width, int height) {
        mSession.pendingSurface = surface;
        mSession.pendingWidth = width;
        mSession.pendingHeight = height;
        if (!mSession.hasPage()) {
            return;
        }
        final String pageId = mSession.pageId;
        if (pageId == null) {
            return;
        }
        final Surface target = surface;
        final int w = width;
        final int h = height;
        TRANSFER.execute(new Runnable() {
            @Override
            public void run() {
                BinderIpcTransport transport = pageTransport(pageId);
                if (transport == null) {
                    return;
                }
                if (transport.attachPopupSurface(pageId, target, w, h)) {
                    MAIN.post(() -> {
                        if (!pageId.equals(mSession.pageId) || target != mSession.pendingSurface
                                || w != mSession.pendingWidth || h != mSession.pendingHeight
                                || !ownsPeer()) return;
                        mSession.attachedSurface = target;
                        mSession.attachedWidth = w;
                        mSession.attachedHeight = h;
                        mSession.pendingSurface = null;
                        Log.i(TAG, "CEM extensions page surface attached " + w + "x" + h);
                    });
                } else {
                    Log.w(TAG, "CEM extensions page surface attach rejected");
                }
            }
        });
    }

    private void detachSurface() {
        // A replaced proxy (force reload / freeze revive) must not detach the
        // Surface that the new proxy already attached for the same runtime page.
        if (mSession.page != this && mSession.page != null) {
            return;
        }
        final String pageId = mSession.pageId;
        mSession.attachedSurface = null;
        mSession.pendingSurface = null;
        if (pageId == null) {
            return;
        }
        TRANSFER.execute(new Runnable() {
            @Override
            public void run() {
                BinderIpcTransport transport = pageTransport(pageId);
                if (transport != null) {
                    transport.attachPopupSurface(pageId, null, 0, 0);
                }
            }
        });
        Log.i(TAG, "CEM extensions page surface detached");
    }

    // ------------------------------------------------------------------
    // Runtime page lifecycle
    // ------------------------------------------------------------------

    private boolean ownsPeer() {
        IpcPeer owner = mSession.owner;
        return owner != null && owner == HostAttachment.peer();
    }

    private void stopInteraction() {
        MAIN.removeCallbacks(mOpenRunnable);
        MAIN.removeCallbacks(mPollRunnable);
        if (mRemoteBridge != null) {
            mRemoteBridge.dispose();
            mRemoteBridge = null;
            mView.setRemotePageBridge(null);
        }
    }

    private void retireRuntimePage() {
        mSession.owner = null;
        mSession.pageId = null;
        mSession.ipcSessionId = "";
        mSession.ipcSessionGeneration = 0;
        mSession.document = null;
        mSession.opening = false;
        mSession.loaded = false;
        mSession.title = "";
        mSession.attempts = mSession.stateErrors = 0;
        // Keep Chrome's NativePage, route and actual host navigation entry.
        // The old runtime's entry identities cannot survive a new WebContents.
        ++mSession.navigationSeq;
        mSession.mirror.reset();
        mSession.runtimeEntryId = NavigationMirror.NONE;
        stopInteraction();
        if (mSession.pendingSurface == null) {
            mSession.pendingSurface = mSession.attachedSurface;
            mSession.pendingWidth = mSession.attachedWidth;
            mSession.pendingHeight = mSession.attachedHeight;
        }
        mSession.attachedSurface = null;
        if (mSession.closed) return;
        mSession.recovering = true;
        if (mProxyDestroyed) return; // A frozen tab resumes with a new proxy.
        mView.setVisibility(View.INVISIBLE);
        mFailure.setText(mResourceContext.getString(R.string.cem_extensions_page_starting));
        mFailure.setVisibility(View.VISIBLE);
        openWhenReady();
    }

    private void openWhenReady() {
        if (mProxyDestroyed || mSession.closed || mSession.hasPage() || mSession.opening) {
            return;
        }
        if (mSession.recovering) {
            if (mSession.page != this || mSession.tab() == null || !mRoot.isAttachedToWindow()
                    || !mRoot.isShown() || mRoot.getWindowVisibility() != View.VISIBLE) return;
            // A document grant is one-use, even if the public route is still present.
            if (mSession.extensionDocument) {
                showFailure("Extension page authorization expired");
                return;
            }
        }
        final IpcPeer openingPeer = HostAttachment.peer();
        if (openingPeer == null) {
            final long delay;
            if (mSession.attempts++ < ENGINE_WAIT_ATTEMPTS) {
                delay = ENGINE_WAIT_MS;
            } else {
                showFailure("extension runtime unavailable");
                delay = 5000;
            }
            MAIN.postDelayed(mOpenRunnable, delay);
            return;
        }
        mSession.opening = true;
        // Capture the session/document the request is made under. A reply on
        // a different session belongs to a page this tab no longer owns.
        mSession.owner = openingPeer;
        mSession.ipcSessionId = openingPeer.sessionId();
        mSession.ipcSessionGeneration = openingPeer.generation();
        Object tabForDocument = mSession.tab();
        mSession.document = tabForDocument == null
                ? null : HostTabBridge.contextOf(tabForDocument);
        // The host tab's entry URL stays chrome-native://extensions (that is
        // what Chrome's navigation stack and the NativePage contract see);
        // the upstream ExtensionsUI only ever receives chrome://extensions.
        final String url = ExtensionsUrl.toRuntimeUrl(mSession.url);
        String ticket = null;
        if (mSession.url.startsWith(ExtensionsUrl.DOCUMENT_PREFIX)) {
            mSession.extensionDocument = true;
            ticket = HostTabBridge.documentTicket(tabForDocument, mSession.url, openingPeer);
            if (ticket == null) {
                mSession.opening = false;
                showFailure("Extension page authorization expired");
                return;
            }
        }
        mSession.source.openExtensionsPage(url, ticket, new ExtensionsDataSource.PageCallback() {
            @Override
            public void onResult(ExtensionsDataSource.Page page, String error) {
                // A delayed callback must not clear a newer open or close an
                // old page through a replacement peer.
                if (openingPeer != mSession.owner || openingPeer != HostAttachment.peer()) return;
                mSession.opening = false;
                if (page != null && !peerMatches("open")) {
                    mSession.source.closePage(page.pageId);
                    error = "host document changed while opening the page";
                    page = null;
                }
                if (mSession.closed) {
                    if (page != null) {
                        mSession.source.closePage(page.pageId);
                    }
                    return;
                }
                if (error != null || page == null) {
                    final long delay;
                    if (mSession.attempts++ < ENGINE_WAIT_ATTEMPTS) {
                        delay = ENGINE_WAIT_MS;
                    } else {
                        Log.w(TAG, "CEM extensions page unavailable: " + error);
                        showFailure(String.valueOf(error));
                        delay = 5000;
                    }
                    ExtensionsTabPage current = mSession.page;
                    if (current != null && !current.mProxyDestroyed) {
                        MAIN.postDelayed(current.mOpenRunnable, delay);
                    }
                    return;
                }
                mSession.pageId = page.pageId;
                // Keep the host-form URL: NativePage.getUrl() must match the
                // tab's committed chrome-native navigation entry exactly, or
                // Chrome drops the native-page title push.
                mSession.attempts = 0;
                mSession.recovering = false;
                if (mSession.page != null) mSession.page.showRuntimePage();
                Object tab = mSession.tab();
                Log.i(TAG, "CEM extensions page opened: " + page.pageId
                        + " url=" + page.url + " tab="
                        + (tab == null ? "gone" : tab.getClass().getName()));
            }
        });
    }

    private void showRuntimePage() {
        if (mProxyDestroyed || !ownsPeer()) return;
        ensureRemoteBridge();
        mFailure.setVisibility(View.GONE);
        mView.setVisibility(View.VISIBLE);
        Surface pending = mSession.pendingSurface;
        if (pending != null && pending.isValid()) {
            attachSurface(pending, mSession.pendingWidth, mSession.pendingHeight);
        } else if (mView.isAvailable() && mView.getSurfaceTexture() != null) {
            onTextureAvailable(mView.getSurfaceTexture(), mView.getWidth(), mView.getHeight());
        }
        MAIN.removeCallbacks(mPollRunnable);
        MAIN.postDelayed(mPollRunnable, STATE_POLL_MS);
    }

    private void showFailure(@NonNull String detail) {
        if (mProxyDestroyed) {
            return;
        }
        mView.setVisibility(View.GONE);
        mFailure.setText(mResourceContext.getString(
                R.string.cem_extensions_page_failed, detail));
        mFailure.setVisibility(View.VISIBLE);
    }

    /**
     * True while the reply still belongs to the engine session and host
     * document the request was made for. A Binder reconnect, a runtime page
     * replacement or a new host document revokes the operation.
     */
    private boolean peerMatches(@NonNull String operation) {
        IpcPeer peer = HostAttachment.peer();
        if (peer == null || peer != mSession.owner || !mSession.ipcSessionId.equals(peer.sessionId())
                || mSession.ipcSessionGeneration != peer.generation()) {
            Log.i(TAG, "CEM extensions page " + operation
                    + " reply dropped: engine session changed");
            return false;
        }
        Object tab = mSession.tab();
        if (tab == null) {
            Log.i(TAG, "CEM extensions page " + operation + " reply dropped: tab gone");
            return false;
        }
        HostTabContext now = HostTabBridge.contextOf(tab);
        if (mSession.document != null
                && mSession.document.documentIdentity(now)
                        == HostTabContext.Identity.DIFFERENT) {
            Log.i(TAG, "CEM extensions page " + operation
                    + " reply dropped: host document changed");
            return false;
        }
        return true;
    }

    /**
     * Routes the live page to a host-chosen navigation.
     *
     * <p>{@code runtimeEntryId} is the exact runtime NavigationEntry identity
     * mapped to the host entry the tab committed. The runtime performs
     * {@code GoToIndex} on that entry and never searches its history by URL;
     * {@link NavigationMirror#NONE} means the host entry has no runtime
     * counterpart yet (deep link or restored tab), so the runtime loads the
     * URL as a new document and the resulting entry is mapped when it reports
     * its commit.
     *
     * <p>Every request carries a monotonic token. A reply from an older token
     * is logged and dropped instead of overwriting the newer route.
     */
    void navigate(@NonNull String url, int runtimeEntryId) {
        if (mProxyDestroyed || !ownsPeer()) {
            return;
        }
        final long seq = ++mSession.navigationSeq;
        final String pageId = mSession.pageId;
        if (pageId == null || mSession.closed) {
            return;
        }
        mSession.source.navigatePage(pageId, ExtensionsUrl.toRuntimeUrl(url),
                runtimeEntryId, seq, new ExtensionsDataSource.PageCallback() {
                    @Override
                    public void onResult(ExtensionsDataSource.Page page, String error) {
                        if (mProxyDestroyed || seq != mSession.navigationSeq
                                || !pageId.equals(mSession.pageId)
                                || !peerMatches("navigate")) {
                            Log.i(TAG, "CEM extensions page navigate reply dropped: seq="
                                    + seq + " current=" + mSession.navigationSeq);
                            return;
                        }
                        if (error != null || page == null) {
                            // The runtime did not move to the entry the host
                            // selected. Drop the pending host-led identity
                            // instead of letting a later commit inherit it.
                            mSession.mirror.cancelHostLedNavigation();
                            Log.w(TAG, "CEM extensions page navigate rejected: " + error
                                    + " entry=" + runtimeEntryId);
                            return;
                        }
                        Log.i(TAG, "CEM extensions page navigated to " + page.url
                                + " entry=" + runtimeEntryId);
                    }
                });
    }

    /**
     * Adopts a host commit that mirrored a runtime entry. The mapping itself
     * is owned by {@link Session#mirror}; this only records the page state.
     */
    void adoptMirroredEntry(@NonNull String url, int hostEntryIndex,
                            int hostEntryCount, int runtimeEntryId) {
        if (mProxyDestroyed) {
            return;
        }
        mSession.mirror.completeMirror(hostEntryIndex, hostEntryCount, url);
        mSession.url = url;
        mSession.runtimeEntryId = runtimeEntryId;
    }

    /** Records a runtime entry that answered a host-led navigation. */
    void adoptRuntimeEntry(@NonNull String url, int runtimeEntryId) {
        if (mProxyDestroyed) {
            return;
        }
        mSession.url = url;
        mSession.runtimeEntryId = runtimeEntryId;
    }

    /** Records a same-document URL update (replaceState) without an entry. */
    void updateSameDocumentUrl(@NonNull String url) {
        if (mProxyDestroyed) {
            return;
        }
        mSession.url = url;
    }

    @Nullable
    String pageId() {
        return mSession.pageId;
    }

    int runtimeEntryId() {
        return mSession.runtimeEntryId;
    }

    private void pollState() {
        if (mProxyDestroyed || !mSession.hasPage() || !ownsPeer()) {
            return;
        }
        final String pageId = mSession.pageId;
        if (pageId == null) {
            return;
        }
        mSession.source.pageState(pageId, new ExtensionsDataSource.PageStateCallback() {
            @Override
            public void onResult(boolean loaded, boolean closed, String title, String error) {
                if (mProxyDestroyed || mSession.closed || !pageId.equals(mSession.pageId)
                        || !peerMatches("state")) {
                    Log.i(TAG, "CEM extensions page state reply dropped: page or session changed");
                    return;
                }
                boolean giveUp = false;
                if (error != null) {
                    giveUp = ++mSession.stateErrors >= MAX_STATE_ERRORS;
                    if (giveUp) {
                        Log.w(TAG, "CEM extensions page state unavailable after "
                                + mSession.stateErrors + " polls: " + error);
                    }
                } else {
                    mSession.stateErrors = 0;
                    if (mSession.hasPage()) {
                        mSession.loaded = loaded;
                        mSession.closed = closed;
                        if (title != null && !title.isEmpty()
                                && !title.equals(mSession.title)) {
                            mSession.title = title;
                            Log.i(TAG, "CEM extensions page title=" + title);
                        }
                    }
                }
                if (!mProxyDestroyed && !closed && !giveUp) {
                    MAIN.postDelayed(mPollRunnable, STATE_POLL_MS);
                }
            }
        });
    }

    /**
     * Draws the management page into the host's thumbnail canvas.
     *
     * <p>Chrome's {@code TabContentManager} captures a native page by asking
     * it for a thumbnail when it implements the host's thumbnail-provider
     * interface; otherwise it software-draws the view, which cannot read the
     * hardware-rendered texture and yields a black card. The current texture
     * frame is the real runtime page content, so it is the native page's
     * thumbnail exactly like the upstream pages' own {@code captureThumbnail}
     * implementations draw their view.
     */
    private void captureThumbnail(@NonNull Canvas canvas) {
        drawFrame(canvas);
    }

    /** Paints the texture's current frame into {@code canvas}; false if unavailable. */
    private boolean drawFrame(@NonNull Canvas canvas) {
        if (mProxyDestroyed || !mSession.hasPage() || !ownsPeer()
                || mView == null || !mView.isAvailable()
                || Looper.myLooper() != Looper.getMainLooper()) {
            return false;
        }
        Bitmap frame = null;
        try {
            frame = mView.getBitmap();
        } catch (Throwable t) {
            Log.d(TAG, "CEM extensions page thumbnail frame unavailable: " + t);
            return false;
        }
        if (frame == null) {
            return false;
        }
        try {
            canvas.drawBitmap(frame, 0f, 0f, null);
            return true;
        } finally {
            frame.recycle();
        }
    }

    /** The runtime page's real document title, or the upstream fallback. */
    @NonNull
    String title() {
        return mSession.title.isEmpty() ? "Extensions" : mSession.title;
    }

    @NonNull
    String url() {
        return mSession.url;
    }

    /**
     * Called by Chrome when the NativePage is destroyed (tab close, navigation
     * away, or freeze for tab switch). A freeze must not tear the runtime page
     * down: the same tab may revive it seconds later. The session stays alive
     * while the tab still shows chrome://extensions and is closed by the graft
     * once the tab is gone or its URL changed.
     */
    private void onProxyDestroyed() {
        if (mProxyDestroyed) {
            return;
        }
        mProxyDestroyed = true;
        stopInteraction();
        detachSurface();
        mSession.orphanedAtMs = android.os.SystemClock.uptimeMillis();
        Object tab = mSession.tab();
        Log.i(TAG, "CEM extensions page proxy destroyed; runtime page kept for tab "
                + (tab == null ? "gone" : tab.getClass().getName())
                + " page=" + mSession.pageId);
    }

    /**
     * Forwards the host tab's refresh ({@code TabImpl.reload()} with a native
     * page installed) to the runtime page's current navigation.
     */
    void reloadRuntime() {
        if (mProxyDestroyed || !ownsPeer()) {
            return;
        }
        final String pageId = mSession.pageId;
        if (pageId == null || mSession.closed) {
            return;
        }
        mSession.loaded = false;
        mSession.source.reloadPage(pageId, new ExtensionsDataSource.PageCallback() {
            @Override
            public void onResult(ExtensionsDataSource.Page page, String error) {
                if (!pageId.equals(mSession.pageId) || !peerMatches("reload")) {
                    Log.i(TAG, "CEM extensions page reload reply dropped: page or"
                            + " session changed");
                    return;
                }
                if (error != null || page == null) {
                    Log.w(TAG, "CEM extensions page reload rejected: " + error);
                }
            }
        });
        Log.i(TAG, "CEM extensions page reload requested: " + pageId);
    }

    /** Closes the runtime page. Called by the graft when the tab is gone. */
    void close() {
        if (mSession.closed) {
            return;
        }
        mSession.closed = true;
        stopInteraction();
        final String pageId = mSession.pageId;
        if (pageId != null && ownsPeer()) {
            mSession.source.closePage(pageId);
        }
        Log.i(TAG, "CEM extensions page closed: " + pageId);
    }

    // ------------------------------------------------------------------
    // Input
    // ------------------------------------------------------------------

    private void forwardMotion(@NonNull MotionEvent event) {
        final String pageId = mSession.pageId;
        if (pageId == null || mSession.closed) {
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
                    BinderIpcTransport transport = pageTransport(pageId);
                    if (transport != null) {
                        transport.sendPopupInput(pageId, kind, copy);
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

    private boolean forwardKey(int keyCode, @NonNull KeyEvent event) {
        // Back and Escape stay Chrome's: the tab history is authoritative and
        // there is no ephemeral window to dismiss.
        if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE) {
            return false;
        }
        final String pageId = mSession.pageId;
        if (pageId == null || mSession.closed) {
            return false;
        }
        final KeyEvent copy = new KeyEvent(event);
        TRANSFER.execute(new Runnable() {
            @Override
            public void run() {
                BinderIpcTransport transport = pageTransport(pageId);
                if (transport != null) {
                    transport.sendPopupInput(pageId, INPUT_KEY, copy);
                }
            }
        });
        return true;
    }

    // ------------------------------------------------------------------
    // NativePage proxy
    // ------------------------------------------------------------------

    /**
     * Implements the host interface by role. The JNI-locked names
     * ({@code getView}, {@code getTitle}, {@code getUrl}, {@code destroy},
     * {@code isFrozen}) are addressed directly; every other slot is matched by
     * its signature (String host, abstract int background, String update,
     * default methods). Interface default methods are delegated to their real
     * upstream body via {@link java.lang.reflect.InvocationHandler#invokeDefault}
     * so host defaults such as {@code needsToolbarShadow=true} and the
     * toolbar-color identity functions are reproduced exactly on every Chrome
     * version, without naming an obfuscated method.
     */
    private final class NativePageHandler implements InvocationHandler {
        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            Class<?> returnType = method.getReturnType();
            Class<?>[] params = method.getParameterTypes();
            if ("getView".equals(name)) {
                return mRoot;
            }
            if ("getTitle".equals(name)) {
                return title();
            }
            if ("getUrl".equals(name)) {
                return url();
            }
            if ("destroy".equals(name)) {
                onProxyDestroyed();
                return null;
            }
            if ("isFrozen".equals(name)) {
                return false;
            }
            if ("toString".equals(name)) {
                return "ExtensionsNativePage(" + url() + ")";
            }
            if ("hashCode".equals(name)) {
                return System.identityHashCode(proxy);
            }
            if ("equals".equals(name)) {
                return args != null && args.length == 1 && proxy == args[0];
            }
            if (mThumbnailProviderClass != null
                    && method.getDeclaringClass().isAssignableFrom(mThumbnailProviderClass)) {
                if (params.length == 1 && params[0] == Canvas.class
                        && returnType == void.class) {
                    if (args != null && args.length == 1 && args[0] instanceof Canvas) {
                        captureThumbnail((Canvas) args[0]);
                    }
                    return null;
                }
                if (params.length == 0 && returnType == boolean.class) {
                    return !mProxyDestroyed && mSession.loaded
                            && mView != null && mView.isAvailable();
                }
            }
            if (params.length == 0 && returnType == View.class) {
                return mRoot;
            }
            if (params.length == 0 && returnType == String.class) {
                // The only String-returning slot left is getHost(); Chrome's
                // nativePageType() matches it against "extensions".
                return "extensions";
            }
            if (params.length == 1 && params[0] == String.class
                    && returnType == void.class) {
                // updateForUrl(String): NativePageFactory calls this once on a
                // freshly built page with the URL it was created for. It is
                // not a committed navigation and carries no entry identity;
                // the graft's factory seam already recorded the session URL
                // from the commit that owns this page.
                if (args != null && args[0] instanceof String
                        && mSession.url.isEmpty() && !mSession.hasPage()) {
                    mSession.url = (String) args[0];
                }
                return null;
            }
            if (params.length == 1 && params[0] == int.class && returnType == int.class) {
                // Toolbar color identity functions: upstream returns the given
                // default color. Preserve that even if invokeDefault is not
                // available on this ART.
                return args[0];
            }
            if (params.length == 0 && returnType == void.class) {
                // NativePage.reload()/download()/notifyHidingWithBack(). The
                // three slots share one obfuscated shape, so the role comes
                // from the shipped bytecode (the only same-shape slot invoked
                // by TabImpl is reload) with the caller class as the
                // deterministic fallback. Nothing is inferred from a time
                // window: download() and notifyHidingWithBack() are no-ops
                // here, and Back is the host's own history navigation.
                int role = NativePageSemantics.classify(
                        name, true, mSemantics.reloadMethodName,
                        immediateHostCaller(), mTabImplClassName,
                        mSemantics.callerFallbackAllowed);
                if (role == NativePageSemantics.RELOAD) {
                    reloadRuntime();
                }
                return null;
            }
            if (!method.isDefault()) {
                if (params.length == 0 && returnType == int.class) {
                    // getBackgroundColor() is the only abstract no-arg int.
                    return Color.WHITE;
                }
                return defaultValue(returnType);
            }
            Object result = invokeDefault(proxy, method, args);
            if (result != NO_DEFAULT) {
                return result;
            }
            return defaultValue(returnType);
        }
    }

    /** Marker for "invokeDefault is unavailable"; distinct from a null result. */
    private static final Object NO_DEFAULT = new Object();

    /**
     * The class that invoked the proxy, skipping the handler and the generated
     * {@code $Proxy} frame. Used only when the shipped bytecode yielded no
     * unique reload slot: then TabImpl's direct call is the sole trustworthy
     * signal, and any other caller (download, back, a future slot) is a no-op.
     */
    @Nullable
    private static String immediateHostCaller() {
        StackTraceElement[] stack = new Throwable().getStackTrace();
        boolean leftHandler = false;
        String handlerName = NativePageHandler.class.getName();
        for (StackTraceElement frame : stack) {
            String cls = frame.getClassName();
            if (!leftHandler) {
                if (handlerName.equals(cls)) {
                    leftHandler = true;
                }
                continue;
            }
            if (cls.contains("$Proxy") || cls.equals(Proxy.class.getName())
                    || cls.startsWith("jdk.proxy")) {
                continue;
            }
            return cls;
        }
        return null;
    }

    @Nullable
    private static Method sInvokeDefault;
    /** The runtime permanently lacks InvocationHandler.invokeDefault; stop retrying. */
    private static boolean sInvokeDefaultUnavailable;

    /**
     * Runs the interface's own default implementation for {@code method} on
     * {@code proxy}. Returns {@link #NO_DEFAULT} when the runtime cannot do so
     * (the method is not a default or the ART API is missing).
     */
    private static Object invokeDefault(@NonNull Object proxy, @NonNull Method method,
                                        @Nullable Object[] args) {
        if (!method.isDefault()) {
            return NO_DEFAULT;
        }
        if (sInvokeDefault == null) {
            if (sInvokeDefaultUnavailable) {
                return NO_DEFAULT;
            }
            try {
                sInvokeDefault = InvocationHandler.class.getMethod(
                        "invokeDefault", Object.class, Method.class, Object[].class);
            } catch (Throwable t) {
                sInvokeDefaultUnavailable = true;
                Log.d(TAG, "CEM NativePage: invokeDefault unavailable: " + t);
                return NO_DEFAULT;
            }
        }
        try {
            return sInvokeDefault.invoke(null, proxy, method, args == null ? new Object[0] : args);
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            Log.w(TAG, "CEM NativePage default " + method.getName() + " failed: " + cause);
            return NO_DEFAULT;
        }
    }

    @Nullable
    private static Object defaultValue(@NonNull Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return Boolean.FALSE;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == float.class) {
            return 0f;
        }
        if (type == double.class) {
            return 0d;
        }
        if (type == short.class) {
            return (short) 0;
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == char.class) {
            return (char) 0;
        }
        return null;
    }
}
