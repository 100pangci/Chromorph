// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.ui;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;

import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;
import org.cem.loader.capability.CapabilityIds;
import org.cem.loader.host.ExtensionsUrl;
import org.cem.loader.host.HostCapabilityReport;
import org.cem.loader.host.HostProbe;
import org.cem.loader.host.HostTabBridge;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * Installs the real-tab management page seam.
 *
 * <p>The first-choice route — registering a host {@code WebUIConfig} for
 * chrome://extensions — is impossible on official Chrome 158: the extension
 * system, WebUIConfigMap and ExtensionsUI are not compiled into the APK. The
 * documented fallback is the host's own {@code NativePage} mechanism, entered
 * exactly the way Chrome's own Java pages enter it: the tab navigates to the
 * registered {@code chrome-native://extensions} URL (an empty-document scheme,
 * so no network error page exists behind the content), and Chrome calls
 * {@code TabDelegateFactory.createNativePage(url, candidate, tab, pdfInfo)}
 * for that navigation. Returning a page there makes Chrome run its normal
 * native-page lifecycle (view installation into the compositor,
 * navigation-entry title/URL, thumbnail readback, freeze/revive, destroy on
 * tab close). The chrome:// and chrome-native:// spellings are translated at
 * the host/runtime boundary by {@link ExtensionsUrl}.
 *
 * <p>The upstream page routes between list, details and dialogs with
 * {@code history.pushState}; those same-document entries live in the
 * runtime's WebContents and never reach this tab by themselves. The runtime
 * reports each committed main-frame URL and this graft mirrors it into the
 * tab's own navigation stack through {@code TabImpl.loadUrl} of the
 * chrome-native URL, so Back/Forward, session restore and the tab switcher
 * follow the route the page is showing (see
 * {@link #onRuntimePageNavigation}).
 *
 * <p>Nothing is hardcoded by obfuscated name. The seam is discovered
 * structurally: the native-page interface is the declared type of
 * {@code TabImpl}'s native-page field, the delegate-factory interface is the
 * declared type of the factory field, and the factory's creation method is
 * matched by its parameter and return types. The factory instance itself is
 * captured from the {@code TabImpl} methods that receive it.
 */
public final class ExtensionsTabGraft {

    private static final String TAG = "CEM";

    /**
     * The page type handed to the host's {@code NativePage.isChromePageUrl}
     * predicate for the management URL. It sits above the upstream
     * {@code NativePageType} IntDef (whose last value is SETTINGS=11), so the
     * host's native-page factory switch would fall into its default
     * {@code return null} branch; the value is only relied upon for the
     * boolean classification (URL bar suppression, media/tab-sharing checks),
     * exactly like Chrome's own native pages.
     */
    private static final int EXTENSIONS_NATIVE_PAGE_TYPE = 12;

    /** Poll cadence for tab URL/destroyed checks while a page session exists. */
    private static final long LIFECYCLE_POLL_MS = 1000;
    /** Grace for a frozen page to be revived by the same tab (tab switch). */
    private static final long ORPHAN_GRACE_MS = 60_000;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static final Object LOCK = new Object();
    private static final Map<Object, ExtensionsTabPage.Session> SESSIONS =
            Collections.synchronizedMap(new WeakHashMap<Object, ExtensionsTabPage.Session>());
    private static final Set<Class<?>> HOOKED_FACTORIES = new LinkedHashSet<>();
    private static boolean sInstalled;
    private static boolean sPolling;
    private static boolean sPageTypeHooked;
    private static boolean sPageTypeHitLogged;

    private static Class<?> sTabImpl;
    private static Class<?> sNativePageClass;
    /**
     * The host's thumbnail-provider interface (declares
     * {@code shouldCaptureThumbnail()} and {@code captureThumbnail(Canvas)}),
     * discovered from a live host native page such as the new tab page. The
     * host's {@code TabContentManager} draws a native page through this
     * interface when the page implements it, and falls back to a software
     * {@code View.draw} otherwise — which cannot read a TextureView's
     * hardware content and would produce a black thumbnail.
     */
    private static Class<?> sThumbnailProviderClass;
    private static boolean sThumbnailProviderResolved;
    private static Class<?> sFactoryInterface;
    private static Method sFactoryCreate;
    private static Method sGetContext;
    private static Method sIsIncognito;
    private static Method sIsDestroyed;
    private static Method sGetUrl;
    private static Method sMaybeShowNativePage;
    private static Field sNativePageField;
    private static Field sFactoryField;
    private static boolean sFactoryCaptured;

    /** Per-tab retry gates for the restored-tab native-page recovery. */
    private static final Map<Object, Long> RESTORE_RETRY_AT = new WeakHashMap<>();
    private static final long RESTORE_RETRY_MS = 2000;
    private static boolean sRestoreListenerAdded;

    private ExtensionsTabGraft() {}

    /**
     * Resolves the native-page seam. Returns false while the split-hosted
     * classes are not visible yet; the late lifecycle pass retries.
     */
    public static boolean install(@NonNull ClassLoader loader,
                                  @NonNull HostCapabilityReport report) {
        if (sInstalled) {
            // The classification hook needs HostTabBridge's GURL type, which
            // may arrive a pass later than the factory seam.
            hookChromePageType();
            return true;
        }
        try {
            Class<?> tabImpl = HostProbe.hostClass(
                    "org.chromium.chrome.browser.tab.TabImpl", loader);
            if (tabImpl == null) {
                return false;
            }
            Field nativePageField = findFieldByRole(tabImpl, true);
            Field factoryField = findFieldByRole(tabImpl, false);
            if (nativePageField == null || factoryField == null) {
                Log.d(TAG, "CEM extensions tab graft: TabImpl fields not resolved yet");
                return false;
            }
            Class<?> nativePageClass = nativePageField.getType();
            Class<?> factoryInterface = factoryField.getType();
            if (!nativePageClass.isInterface() || !factoryInterface.isInterface()) {
                Log.w(TAG, "CEM extensions tab graft: unexpected field types "
                        + nativePageClass + " / " + factoryInterface);
                return false;
            }
            Method create = findFactoryCreate(factoryInterface, nativePageClass, tabImpl);
            if (create == null) {
                Log.w(TAG, "CEM extensions tab graft: createNativePage shape not found on "
                        + factoryInterface.getName());
                return false;
            }
            Method getContext = findMethod(tabImpl, "getContext", Context.class);
            if (getContext == null) {
                getContext = findNoArg(tabImpl, Context.class);
            }
            Method isIncognito = findMethod(tabImpl, "isIncognito", boolean.class);
            Method isDestroyed = findMethod(tabImpl, "isDestroyed", boolean.class);
            Method getUrl = HostTabBridge.getUrlMethod();
            Method maybeShow = findMaybeShowNativePage(tabImpl);
            if (getContext == null || isIncognito == null || isDestroyed == null
                    || getUrl == null) {
                Log.w(TAG, "CEM extensions tab graft: TabImpl accessors incomplete (context="
                        + getContext + " incognito=" + isIncognito
                        + " destroyed=" + isDestroyed + " url=" + getUrl + ")");
                return false;
            }
            sTabImpl = tabImpl;
            sNativePageClass = nativePageClass;
            sFactoryInterface = factoryInterface;
            sFactoryCreate = create;
            sNativePageField = nativePageField;
            sFactoryField = factoryField;
            sGetContext = getContext;
            sIsIncognito = isIncognito;
            sIsDestroyed = isDestroyed;
            sGetUrl = getUrl;
            sMaybeShowNativePage = maybeShow;
            hookFactorySetters(tabImpl, factoryInterface);
            hookReload(tabImpl);
            sInstalled = true;
            hookChromePageType();
            addRestoreListener();
            // Official Chrome's TabBuilder assigns the delegate factory
            // straight into TabImpl.H (R8 moved the constructor into the
            // builder), so no method of TabImpl receives a ccr for ordinary
            // tab creation. Capture the live factory instance from an
            // existing tab's field and hook its class; every new tab shares
            // that implementation class.
            captureFactoryFromLiveTabs();
            resolveThumbnailProvider();
            if (!sFactoryCaptured) {
                // No initialized tab yet (the first one is still being
                // created); retry from the lifecycle loop.
                startLifecyclePolling();
            }
            report.put(CapabilityIds.EXTENSION_WEBUI, HostCapabilityReport.State.PRESENT,
                    "the real tab navigates the host-registered chrome-native://extensions "
                            + "page URL (Chrome's own NativePage scheme) and the runtime's "
                            + "upstream ExtensionsUI is installed as that tab's NativePage "
                            + "(createNativePage seam, view in tab content)");
            Log.i(TAG, "CEM extensions tab graft installed: nativePage="
                    + nativePageClass.getName() + " factory=" + factoryInterface.getName()
                    + " create=" + create.getName());
            return true;
        } catch (Throwable t) {
            Log.d(TAG, "CEM extensions tab graft not resolvable yet: " + t);
            return false;
        }
    }

    /**
     * Finds the two TabImpl fields by role: the native-page field is typed with
     * an interface that declares getView/getTitle/getUrl/destroy, and the
     * factory field with an interface that declares a method returning the
     * native-page type.
     */
    @Nullable
    private static Field findFieldByRole(@NonNull Class<?> tabImpl, boolean nativePage) {
        Field best = null;
        for (Field field : tabImpl.getFields()) {
            Class<?> type = field.getType();
            if (!type.isInterface()) {
                continue;
            }
            if (nativePage) {
                if (isNativePageInterface(type)) {
                    return field;
                }
            } else if (hasCreateNativePage(type)) {
                best = field;
            }
        }
        return best;
    }

    private static boolean isNativePageInterface(@NonNull Class<?> type) {
        boolean view = false;
        boolean title = false;
        boolean url = false;
        boolean destroy = false;
        for (Method method : type.getDeclaredMethods()) {
            if ("getView".equals(method.getName()) && method.getParameterCount() == 0
                    && View.class.isAssignableFrom(method.getReturnType())) {
                view = true;
            } else if ("getTitle".equals(method.getName()) && method.getParameterCount() == 0
                    && method.getReturnType() == String.class) {
                title = true;
            } else if ("getUrl".equals(method.getName()) && method.getParameterCount() == 0
                    && method.getReturnType() == String.class) {
                url = true;
            } else if ("destroy".equals(method.getName()) && method.getParameterCount() == 0) {
                destroy = true;
            }
        }
        return view && title && url && destroy;
    }

    private static boolean hasCreateNativePage(@NonNull Class<?> type) {
        for (Method method : type.getDeclaredMethods()) {
            Class<?>[] p = method.getParameterTypes();
            if (p.length != 4 || p[0] != String.class
                    || !p[1].isInterface() || method.getReturnType() != p[1]) {
                continue;
            }
            Class<?> viewType = null;
            for (Method candidate : p[1].getDeclaredMethods()) {
                if ("getView".equals(candidate.getName())
                        && candidate.getParameterCount() == 0) {
                    viewType = candidate.getReturnType();
                }
            }
            if (viewType != null && View.class.isAssignableFrom(viewType)) {
                return true;
            }
        }
        return false;
    }

    /** The factory's createNativePage method matched by types, not by name. */
    @Nullable
    private static Method findFactoryCreate(@NonNull Class<?> factoryInterface,
                                            @NonNull Class<?> nativePageClass,
                                            @NonNull Class<?> tabImpl) {
        for (Method method : factoryInterface.getDeclaredMethods()) {
            Class<?>[] p = method.getParameterTypes();
            if (p.length == 4 && p[0] == String.class && p[1] == nativePageClass
                    && p[2] == tabImpl && method.getReturnType() == nativePageClass) {
                return method;
            }
        }
        return null;
    }

    /**
     * Hooks the TabImpl methods that receive the delegate factory; every live
     * factory instance's concrete createNativePage method is then hooked once.
     */
    private static void hookFactorySetters(@NonNull Class<?> tabImpl,
                                           @NonNull Class<?> factoryInterface) {
        XC_MethodHook capture = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                // Before, not after: TabImpl.initialize() receives the delegate
                // factory and initializes the restored/created tab (including
                // its pending loadUrl) inside the same call. Hooking the
                // factory's concrete class only after initialize would miss
                // the first createNativePage of a session-restored management
                // tab, leaving it as a bare empty document.
                for (Object arg : param.args) {
                    if (arg != null && factoryInterface.isInstance(arg)) {
                        hookFactory(arg.getClass());
                    }
                }
            }
        };
        for (Class<?> current = tabImpl; current != null; current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                for (Class<?> p : method.getParameterTypes()) {
                    if (p == factoryInterface) {
                        try {
                            XposedBridge.hookMethod(method, capture);
                        } catch (Throwable t) {
                            Log.d(TAG, "CEM extensions tab graft: setter hook skipped: " + t);
                        }
                        break;
                    }
                }
            }
        }
    }

    /**
     * Routes the host tab's refresh to the runtime page. {@code TabImpl.reload()}
     * gives a NativePage priority over the WebContents, so without this the
     * refresh button would be a no-op on the management tab.
     */
    private static void hookReload(@NonNull Class<?> tabImpl) {
        Method reload = findMethod(tabImpl, "reload", void.class);
        if (reload == null) {
            // Official Chrome obfuscates Tab.reload(); refresh is handled by
            // the NativePage proxy's default-void slot instead.
            Log.d(TAG, "CEM extensions tab graft: TabImpl.reload renamed; "
                    + "refresh routed through the NativePage proxy");
            return;
        }
        try {
            XposedBridge.hookMethod(reload, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        ExtensionsTabPage.Session session;
                        synchronized (LOCK) {
                            session = SESSIONS.get(param.thisObject);
                        }
                        if (session == null) {
                            return;
                        }
                        ExtensionsTabPage page = session.page;
                        if (page != null && !page.isProxyDestroyed() && session.hasPage()) {
                            page.reloadRuntime();
                            param.setResult(null);
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "CEM extensions tab graft reload hook failed", t);
                    }
                }
            });
            Log.i(TAG, "CEM extensions tab graft reload hooked: " + reload.getName());
        } catch (Throwable t) {
            Log.w(TAG, "CEM extensions tab graft reload hook failed: " + t);
        }
    }

    private static void hookFactory(@NonNull Class<?> concrete) {
        synchronized (LOCK) {
            if (HOOKED_FACTORIES.contains(concrete)) {
                sFactoryCaptured = true;
                return;
            }
            Method target = findMethodByShape(concrete, sFactoryCreate);
            if (target == null) {
                // A different implementation class may give the override a
                // different obfuscated name; match its signature instead.
                target = findFactoryCreateImpl(concrete);
            }
            if (target == null) {
                return;
            }
            HOOKED_FACTORIES.add(concrete);
            try {
                XposedBridge.hookMethod(target, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            onFactoryCreate(param);
                        } catch (Throwable t) {
                            Log.w(TAG, "CEM extensions tab graft create hook failed", t);
                        }
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            // Any host native page (new tab, history, ...)
                            // reveals the thumbnail-provider interface the
                            // host's pages implement; later proxies adopt it.
                            adoptThumbnailProvider(param.getResult());
                        } catch (Throwable t) {
                            Log.d(TAG, "CEM thumbnail provider probe failed: " + t);
                        }
                    }
                });
                sFactoryCaptured = true;
                Log.i(TAG, "CEM extensions tab graft factory hooked: "
                        + concrete.getName() + "." + target.getName());
            } catch (Throwable t) {
                Log.w(TAG, "CEM extensions tab graft factory hook failed: " + t);
            }
        }
    }

    /**
     * Official Chrome's TabBuilder allocates the TabImpl and writes the
     * delegate factory straight into the field (R8 moved the constructor into
     * the builder, and no TabImpl method receives a {@code ccr} on ordinary
     * tab creation). The live factory instance is still reachable: every
     * initialized tab holds it in the field discovered by role. Reading the
     * host's own live-TabImpl registry gives us one instance, and hooking its
     * implementation class covers every tab the activity creates afterwards.
     */
    private static void captureFactoryFromLiveTabs() {
        if (sFactoryCaptured || sTabImpl == null || sFactoryField == null) {
            return;
        }
        try {
            Field registry = findStaticMapField(sTabImpl);
            if (registry == null) {
                return;
            }
            registry.setAccessible(true);
            Object value = registry.get(null);
            if (!(value instanceof android.util.LongSparseArray)) {
                return;
            }
            android.util.LongSparseArray<?> tabs =
                    (android.util.LongSparseArray<?>) value;
            synchronized (tabs) {
                for (int i = 0; i < tabs.size(); i++) {
                    Object tab = tabs.valueAt(i);
                    if (tab == null || !sTabImpl.isInstance(tab)) {
                        continue;
                    }
                    Object factory = sFactoryField.get(tab);
                    if (factory != null && sFactoryInterface.isInstance(factory)) {
                        hookFactory(factory.getClass());
                        return;
                    }
                }
            }
        } catch (Throwable t) {
            Log.d(TAG, "CEM extensions tab graft: factory capture not ready: " + t);
        }
    }

    @Nullable
    private static Field findStaticMapField(@NonNull Class<?> cls) {
        for (Field field : cls.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers())
                    && field.getType() == android.util.LongSparseArray.class) {
                return field;
            }
        }
        return null;
    }

    /**
     * Discovers the host's thumbnail-provider interface from a live host
     * native page (new tab, history, downloads ...). Chrome's
     * {@code TabContentManager} asks a native page for its thumbnail through
     * this interface when the page implements it; otherwise it software-draws
     * the view, which cannot read the hardware-rendered management surface.
     * The class cannot be looked up by name (the interface and the pages are
     * obfuscated), so it is matched by shape on a live instance.
     */
    private static void resolveThumbnailProvider() {
        if (sThumbnailProviderResolved || sTabImpl == null || sNativePageField == null) {
            return;
        }
        try {
            Field registry = findStaticMapField(sTabImpl);
            if (registry == null) {
                return;
            }
            registry.setAccessible(true);
            Object value = registry.get(null);
            if (!(value instanceof android.util.LongSparseArray)) {
                return;
            }
            android.util.LongSparseArray<?> tabs =
                    (android.util.LongSparseArray<?>) value;
            synchronized (tabs) {
                for (int i = 0; i < tabs.size(); i++) {
                    Object tab = tabs.valueAt(i);
                    if (tab == null || !sTabImpl.isInstance(tab)) {
                        continue;
                    }
                    adoptThumbnailProvider(sNativePageField.get(tab));
                    if (sThumbnailProviderResolved) {
                        return;
                    }
                }
            }
        } catch (Throwable t) {
            Log.d(TAG, "CEM native page thumbnail provider not resolvable yet: " + t);
        }
    }

    /** Adopts the thumbnail-provider interface from any live host native page. */
    private static void adoptThumbnailProvider(@Nullable Object page) {
        if (page == null || sThumbnailProviderResolved || !sNativePageClass.isInstance(page)
                || isOurProxy(page)) {
            return;
        }
        Class<?> provider = findThumbnailProvider(page.getClass());
        if (provider != null) {
            sThumbnailProviderClass = provider;
            sThumbnailProviderResolved = true;
            Log.i(TAG, "CEM native page thumbnail provider resolved: "
                    + provider.getName() + " from " + page.getClass().getName());
        }
    }

    private static boolean isOurProxy(@Nullable Object page) {
        if (page == null) {
            return false;
        }
        synchronized (LOCK) {
            for (ExtensionsTabPage.Session session : SESSIONS.values()) {
                ExtensionsTabPage live = session.page;
                if (live != null && live.isOurProxy(page)) {
                    return true;
                }
            }
        }
        return false;
    }

    @Nullable
    private static Class<?> findThumbnailProvider(@Nullable Class<?> cls) {
        for (Class<?> current = cls; current != null && current != Object.class;
             current = current.getSuperclass()) {
            for (Class<?> itf : current.getInterfaces()) {
                if (isThumbnailProvider(itf)) {
                    return itf;
                }
                Class<?> nested = findThumbnailProvider(itf);
                if (nested != null) {
                    return nested;
                }
            }
        }
        return null;
    }

    private static boolean isThumbnailProvider(@NonNull Class<?> itf) {
        if (!itf.isInterface()) {
            return false;
        }
        boolean capture = false;
        boolean should = false;
        for (Method method : itf.getDeclaredMethods()) {
            Class<?>[] p = method.getParameterTypes();
            if (p.length == 0 && method.getReturnType() == boolean.class) {
                should = true;
            } else if (p.length == 1 && p[0] == android.graphics.Canvas.class
                    && method.getReturnType() == void.class) {
                capture = true;
            }
        }
        return should && capture;
    }

    /** The createNativePage interception: return the tab's real page proxy. */
    private static void onFactoryCreate(@NonNull XC_MethodHook.MethodHookParam param)
            throws Throwable {
        Object[] args = param.args;
        if (args == null || args.length < 3 || !(args[0] instanceof String)) {
            return;
        }
        String url = (String) args[0];
        if (!isExtensionsUrl(url)) {
            return;
        }
        Object tab = args[2];
        if (tab == null || !sTabImpl.isInstance(tab)) {
            return;
        }
        if (Boolean.TRUE.equals(sIsIncognito.invoke(tab))) {
            // Extensions have no incognito access in this architecture. Leave
            // the navigation to Chrome instead of showing a page the runtime
            // is not allowed to serve there.
            Log.i(TAG, "CEM extensions tab graft: incognito navigation left to Chrome");
            return;
        }
        Object candidate = args[1];
        ExtensionsTabPage.Session session;
        synchronized (LOCK) {
            session = SESSIONS.get(tab);
            if (session == null) {
                session = new ExtensionsTabPage.Session(
                        ExtensionToolbarInjector.dataSource(), tab);
                SESSIONS.put(tab, session);
                startLifecyclePolling();
            }
        }
        ExtensionsTabPage existing = session.page;
        if (existing != null && !existing.isProxyDestroyed()
                && existing.isOurProxy(candidate)) {
            // Two host navigations reach this seam for a live page. The first
            // is the navigation this loader committed to mirror a route the
            // runtime page chose itself (pendingMirrorUrl): Chrome needs the
            // entry, but the runtime is already there. The second is a
            // navigation the host chose (Back/Forward, or a deep link typed
            // into the tab): the runtime must be steered to the same route
            // through its own history.
            final boolean mirrored = url.equals(session.pendingMirrorUrl);
            session.pendingMirrorUrl = null;
            if (mirrored) {
                existing.adoptMirroredUrl(url);
                Log.i(TAG, "CEM extensions tab graft adopted mirrored route " + url);
            } else {
                existing.updateUrl(url);
                Log.i(TAG, "CEM extensions tab graft reuses page for " + url);
            }
            param.setResult(candidate);
            return;
        }
        Context context = resolveContext(tab);
        if (context == null) {
            Log.w(TAG, "CEM extensions tab graft: no context for tab page");
            return;
        }
        Context resources = ExtensionToolbarInjector.moduleContextFrom(context);
        if (resources == null) {
            resources = context;
        }
        // Chrome nulls the reuse candidate for a frozen page or a forced
        // reload, but the runtime page itself may still be alive on the same
        // route. Keep it and steer it to the URL the host just committed
        // (Back/Forward) instead of leaving it on a stale route and letting
        // its next commit fight the host.
        resolveThumbnailProvider();
        final boolean hasRuntimePage = session.hasPage();
        final String previousUrl = session.url;
        session.pendingMirrorUrl = null;
        if (!hasRuntimePage) {
            session.url = url;
        }
        session.orphanedAtMs = 0;
        ExtensionsTabPage page = ExtensionsTabPage.create(
                session, sNativePageClass, sThumbnailProviderClass, context, resources);
        session.page = page;
        param.setResult(page.proxy());
        if (hasRuntimePage) {
            page.updateUrl(url);
        }
        Log.i(TAG, "CEM extensions tab graft installs page for " + url
                + " tab=" + tab.getClass().getName()
                + " runtime=" + (hasRuntimePage
                        ? "kept " + previousUrl + " -> " + session.url
                        : "new " + session.url));
    }

    @Nullable
    private static Context resolveContext(@NonNull Object tab) {
        try {
            Object value = sGetContext.invoke(tab);
            if (value instanceof Context) {
                return (Context) value;
            }
        } catch (Throwable ignored) {
            // Fall through to the activity observed by the toolbar injector.
        }
        Activity activity = ExtensionToolbarInjector.currentActivity();
        return activity;
    }

    /**
     * Mirrors one route the runtime management page committed into the owning
     * tab's real navigation history.
     *
     * <p>Upstream ExtensionsUI moves between list, details, activity and the
     * dialog routes with {@code history.pushState}; on desktop those entries
     * belong to the tab's navigation controller. In this architecture the page
     * document lives in the extension runtime's WebContents, so its
     * same-document entries would never reach the official Chrome tab. The
     * runtime reports each committed main-frame URL; the graft hands it to
     * Chrome's own {@code TabImpl.loadUrl} for the host-registered
     * {@code chrome-native://extensions} URL, which commits a real navigation
     * entry for the tab. Back/Forward, session restore and the tab switcher
     * then follow the same route the upstream page is showing.
     *
     * <p>The host navigation is tagged with {@code pendingMirrorUrl} so the
     * factory hook can distinguish it from a host-chosen Back/Forward and
     * avoid navigating the runtime a second time.
     */
    static void onRuntimePageNavigation(@NonNull final String pageId,
                                        @NonNull final String runtimeUrl) {
        if (!ExtensionsUrl.isExtensionsUrl(runtimeUrl)) {
            return;
        }
        final String hostUrl = ExtensionsUrl.toHostUrl(runtimeUrl);
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                Object tab = null;
                ExtensionsTabPage.Session session = null;
                synchronized (LOCK) {
                    for (Map.Entry<Object, ExtensionsTabPage.Session> entry
                            : SESSIONS.entrySet()) {
                        if (pageId.equals(entry.getValue().pageId)) {
                            tab = entry.getKey();
                            session = entry.getValue();
                            break;
                        }
                    }
                }
                if (tab == null || session == null) {
                    // The page finished opening after the host session was
                    // gone, or the session belongs to a closed page.
                    return;
                }
                // Already accounted for: the initial open, or a Back/Forward
                // the host itself routed to the runtime.
                if (hostUrl.equals(session.url)
                        || hostUrl.equals(session.pendingMirrorUrl)) {
                    return;
                }
                session.pendingMirrorUrl = hostUrl;
                if (!HostTabBridge.loadUrlInTab(tab, hostUrl)) {
                    session.pendingMirrorUrl = null;
                    Log.w(TAG, "CEM extensions page route mirror rejected: " + hostUrl);
                }
            }
        });
    }

    private static void startLifecyclePolling() {
        synchronized (LOCK) {
            if (sPolling) {
                return;
            }
            sPolling = true;
        }
        MAIN.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    pollSessions();
                } catch (Throwable t) {
                    Log.w(TAG, "CEM extensions tab graft poll failed", t);
                } finally {
                    MAIN.postDelayed(this, LIFECYCLE_POLL_MS);
                }
            }
        }, LIFECYCLE_POLL_MS);
    }

    /**
     * Closes runtime pages for tabs that are gone or no longer show the
     * management page. A page whose proxy was frozen stays alive for the same
     * tab and URL so a tab switch does not reload the management UI.
     */
    private static void pollSessions() {
        // A tab may not have existed at install time; keep trying until the
        // factory implementation class is hooked.
        captureFactoryFromLiveTabs();
        resolveThumbnailProvider();
        hookChromePageType();
        List<Map.Entry<Object, ExtensionsTabPage.Session>> entries;
        synchronized (LOCK) {
            entries = new ArrayList<>(SESSIONS.entrySet());
        }
        for (Map.Entry<Object, ExtensionsTabPage.Session> entry : entries) {
            Object tab = entry.getKey();
            ExtensionsTabPage.Session session = entry.getValue();
            boolean destroyed;
            String url;
            try {
                destroyed = Boolean.TRUE.equals(sIsDestroyed.invoke(tab));
                url = HostTabBridge.urlSpec(sGetUrl.invoke(tab));
            } catch (Throwable t) {
                destroyed = true;
                url = "";
            }
            boolean onPage = ExtensionsUrl.isExtensionsUrl(url);
            ExtensionsTabPage page = session.page;
            boolean proxyAlive = page != null && !page.isProxyDestroyed();
            long now = SystemClock.uptimeMillis();
            if (destroyed || !onPage) {
                if (page != null) {
                    page.close();
                }
                synchronized (LOCK) {
                    SESSIONS.remove(tab);
                }
                continue;
            }
            if (!proxyAlive && session.orphanedAtMs > 0
                    && now - session.orphanedAtMs > ORPHAN_GRACE_MS) {
                if (page != null) {
                    page.close();
                }
                synchronized (LOCK) {
                    SESSIONS.remove(tab);
                }
            }
        }
        restoreMissingPages();
    }

    /**
     * Restores the page as soon as a tab that already sits on the management
     * URL becomes active, instead of waiting for the lifecycle poll.
     */
    private static void addRestoreListener() {
        synchronized (LOCK) {
            if (sRestoreListenerAdded) {
                return;
            }
            sRestoreListenerAdded = true;
        }
        HostTabBridge.addTabUrlListener(view -> {
            if (!view.incognito && ExtensionsUrl.isExtensionsUrl(view.url)) {
                restoreMissingPages();
            }
        });
    }

    /**
     * Re-installs the NativePage of tabs restored from Chrome's session state.
     *
     * <p>Chrome persists the navigation entry — the registered
     * {@code chrome-native://extensions} URL — but not the {@code NativePage}
     * object itself. A restored tab unfreezes its serialized contents without
     * a new navigation commit, so TabImpl never reaches
     * {@code handleDidFinishNavigation} and never asks the delegate factory
     * for the page again. The graft therefore re-runs the tab's own committed
     * navigation through the host's navigation controller (the same call the
     * refresh path makes); Chrome's normal commit then calls
     * {@code maybeShowNativePage} → {@code createNativePage}, installs the
     * page through the normal showNativePage lifecycle (navigation-entry
     * title push, URL-bar update, thumbnail, freeze/revive, destroy), and the
     * address bar recomputes its URL from the real navigation. Only when the
     * host navigation surface is unavailable does the graft fall back to
     * re-entering {@code TabImpl.maybeShowNativePage} for the committed URL,
     * which is the same host method the commit path uses.
     *
     * <p>Only the active tab is retried, mirroring the host's lazy policy:
     * hidden native pages are detached and frozen rather than instantiated.
     */
    private static void restoreMissingPages() {
        Method maybeShow = sMaybeShowNativePage;
        if (sTabImpl == null) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        for (HostTabBridge.TabView view : HostTabBridge.snapshot()) {
            if (view.incognito || !view.active
                    || !ExtensionsUrl.isExtensionsUrl(view.url)) {
                continue;
            }
            Object tab = view.tabObject();
            if (!sTabImpl.isInstance(tab)) {
                continue;
            }
            synchronized (LOCK) {
                if (SESSIONS.containsKey(tab)) {
                    continue;
                }
            }
            Long last = RESTORE_RETRY_AT.get(tab);
            if (last != null && now - last < RESTORE_RETRY_MS) {
                continue;
            }
            RESTORE_RETRY_AT.put(tab, now);
            try {
                // The delegate factory may be an implementation class this
                // process has not seen yet (a second window's builder). Hook
                // the class of the tab's own factory before re-running its
                // navigation, otherwise Chrome's factory returns null and the
                // tab keeps the bare empty document.
                Object factory = sFactoryField == null ? null : sFactoryField.get(tab);
                if (factory != null && sFactoryInterface != null
                        && sFactoryInterface.isInstance(factory)) {
                    hookFactory(factory.getClass());
                }
                boolean requested = HostTabBridge.reloadTab(tab);
                if (!requested && maybeShow != null) {
                    requested = Boolean.TRUE.equals(
                            maybeShow.invoke(tab, view.url, false, null));
                }
                if (requested) {
                    Log.i(TAG, "CEM extensions tab graft restore requested for "
                            + view.url + " tab=" + tab.getClass().getName());
                }
            } catch (Throwable t) {
                Log.d(TAG, "CEM extensions tab graft restore skipped: " + t);
            }
        }
    }

    /**
     * Resolves TabImpl's native-page display method by shape, not by name:
     * an instance method returning boolean that takes the URL string, the
     * force-reload boolean and a reference-typed PDF-info slot.
     */
    @Nullable
    private static Method findMaybeShowNativePage(@NonNull Class<?> tabImpl) {
        for (Class<?> current = tabImpl; current != null; current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                Class<?>[] p = method.getParameterTypes();
                if (Modifier.isStatic(method.getModifiers())
                        || method.getReturnType() != boolean.class
                        || p.length != 3 || p[0] != String.class || p[1] != boolean.class) {
                    continue;
                }
                Class<?> pdf = p[2];
                if (pdf.isPrimitive() || pdf == String.class) {
                    continue;
                }
                method.setAccessible(true);
                return method;
            }
        }
        return null;
    }

    private static boolean isExtensionsUrl(@Nullable String url) {
        return ExtensionsUrl.isExtensionsUrl(url);
    }

    /**
     * Hooks the host's {@code NativePage.chromePageType(GURL, NativePage,
     * boolean)} so the management URL is classified as a Chrome page while it
     * is shown.
     *
     * <p>The method is found by its signature (static, returns int, takes the
     * GURL class and the native-page interface), never by name. Returning a
     * non-zero type makes the host's own consumers behave exactly as they do
     * for its native pages: the phone URL bar suppresses the URL, the tablet
     * URL bar shows {@code chrome://extensions}, and the media/tab-sharing
     * checks treat the tab as a native page. Chrome's non-PDF page-type
     * method calls this one internally, so this single seam covers the URL bar
     * and {@code isNativePageUrl} together.
     */
    private static void hookChromePageType() {
        synchronized (LOCK) {
            if (sPageTypeHooked) {
                return;
            }
            Class<?> gurl = HostTabBridge.gurlClass();
            if (gurl == null || sNativePageClass == null) {
                return;
            }
            Method target = findStaticBySignature(sNativePageClass, int.class,
                    gurl, sNativePageClass, boolean.class);
            if (target == null) {
                Log.d(TAG, "CEM extensions tab graft: chrome page type shape not found yet");
                return;
            }
            try {
                XposedBridge.hookMethod(target, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            if (param.args == null || param.args.length == 0) {
                                return;
                            }
                            String spec = HostTabBridge.urlSpec(param.args[0]);
                            if (ExtensionsUrl.isExtensionsUrl(spec)) {
                                if (!sPageTypeHitLogged) {
                                    sPageTypeHitLogged = true;
                                    Log.i(TAG, "CEM page classification hit for " + spec);
                                }
                                param.setResult(EXTENSIONS_NATIVE_PAGE_TYPE);
                            }
                        } catch (Throwable ignored) {
                            // Classification is best-effort; never throw into the host.
                        }
                    }
                });
                sPageTypeHooked = true;
                Log.i(TAG, "CEM extensions tab graft page classification hooked: "
                        + target.getName());
            } catch (Throwable t) {
                Log.w(TAG, "CEM extensions tab graft classification hook failed: " + t);
            }
        }
    }

    /** Finds a static method by return and parameter types, not by name. */
    @Nullable
    private static Method findStaticBySignature(@NonNull Class<?> cls,
                                                @NonNull Class<?> returnType,
                                                @NonNull Class<?>... params) {
        for (Method method : cls.getDeclaredMethods()) {
            if (!Modifier.isStatic(method.getModifiers())
                    || method.getReturnType() != returnType
                    || !Arrays.equals(method.getParameterTypes(), params)) {
                continue;
            }
            method.setAccessible(true);
            return method;
        }
        return null;
    }

    // ------------------------------------------------------------------
    // Reflection helpers
    // ------------------------------------------------------------------

    @Nullable
    private static Method findMethod(@NonNull Class<?> cls, @NonNull String name,
                                     @NonNull Class<?> returnType) {
        for (Class<?> current = cls; current != null; current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                if (name.equals(method.getName()) && method.getParameterCount() == 0
                        && method.getReturnType() == returnType) {
                    method.setAccessible(true);
                    return method;
                }
            }
        }
        return null;
    }

    @Nullable
    private static Method findNoArg(@NonNull Class<?> cls, @NonNull Class<?> returnType) {
        for (Class<?> current = cls; current != null; current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                if (method.getParameterCount() == 0 && method.getReturnType() == returnType
                        && !Modifier.isStatic(method.getModifiers())) {
                    method.setAccessible(true);
                    return method;
                }
            }
        }
        return null;
    }

    /**
     * Finds a concrete factory's createNativePage override by signature:
     * {@code (String, NativePage, TabImpl, PdfInfo) -> NativePage}. Used when
     * the class renames the override differently from the interface's method.
     */
    @Nullable
    private static Method findFactoryCreateImpl(@NonNull Class<?> concrete) {
        for (Class<?> current = concrete; current != null; current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                Class<?>[] p = method.getParameterTypes();
                if (p.length == 4 && p[0] == String.class
                        && p[1] == sNativePageClass && p[2] == sTabImpl
                        && method.getReturnType() == sNativePageClass) {
                    method.setAccessible(true);
                    return method;
                }
            }
        }
        return null;
    }

    @Nullable
    private static Method findMethodByShape(@NonNull Class<?> concrete,
                                            @NonNull Method shape) {
        Class<?>[] p = shape.getParameterTypes();
        for (Class<?> current = concrete; current != null; current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                if (method.getName().equals(shape.getName())
                        && java.util.Arrays.equals(method.getParameterTypes(), p)) {
                    method.setAccessible(true);
                    return method;
                }
            }
        }
        return null;
    }
}
