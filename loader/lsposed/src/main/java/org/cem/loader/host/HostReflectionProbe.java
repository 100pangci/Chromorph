// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

import android.content.Context;
import android.util.Log;

import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * Measures which host Java surfaces the engine graft can actually call.
 *
 * <p>The native probe already established that a live {@code WebContents}
 * handle can be read through the host's own JNI entry. The page and tab bridge
 * need the Java half of the same object graph, so this probe resolves each
 * class and method it would use and reports the outcome instead of assuming
 * that a public API survives R8. Every check is read-only: no page script is
 * evaluated, no interface is injected, no tab state is changed.
 *
 * <p>Outcomes land in the capability report under {@code host_reflection/*}
 * and in logcat as {@code CEM reflect: ...} lines, so an acceptance run can
 * cite exactly which calls are available on the installed official Chrome.
 */
public final class HostReflectionProbe {

    private static final String TAG = "CEM";

    /** Static nested class jni_zero generates next to each @NativeMethods interface. */
    private static final String[] CLASSES = {
            "org.chromium.content.browser.webcontents.WebContentsImpl",
            "org.chromium.content.browser.webcontents.WebContentsObserverProxy",
            "org.chromium.content.browser.JavascriptInjectorImpl",
            "org.chromium.content_public.browser.WebContents",
            "org.chromium.content_public.browser.JavaScriptCallback",
            "org.chromium.components.origin_matcher.OriginMatcher",
            "org.chromium.chrome.browser.tab.TabImpl",
            "org.chromium.chrome.browser.tab.TabImplJni",
            "org.chromium.chrome.browser.tab.Tab",
            "org.chromium.url.GURL",
            "org.chromium.content.browser.webcontents.WebContentsImplJni",
            "org.chromium.content.browser.JavascriptInjectorImplJni",
            "org.chromium.components.origin_matcher.OriginMatcherJni",
            "org.jni_zero.GEN_JNI",
            "org.jni_zero.N",
            "org.chromium.chrome.browser.tab.TabImpl$Natives",
            "org.chromium.chrome.browser.tabmodel.TabModelSelectorImpl",
            "org.chromium.chrome.browser.tabmodel.TabModelObserver",
            "org.chromium.chrome.browser.tab.TabObserver",
            "org.chromium.chrome.browser.tab.TabCreationState",
            "org.chromium.chrome.browser.tab.TabLaunchType",
    };

    private HostReflectionProbe() {}

    /**
     * Resolves the page/tab bridge surfaces against one live WebContents.
     *
     * @param context the host Application; its class loader sees split APKs
     * @param report  receives one {@code host_reflection/*} row per surface
     * @param live    live WebContents instances found by the native probe
     */
    private static final java.util.concurrent.atomic.AtomicBoolean sRan =
            new java.util.concurrent.atomic.AtomicBoolean();

    public static void run(@NonNull Context context, @NonNull HostCapabilityReport report,
                            @NonNull List<Object> live) {
        if (!sRan.compareAndSet(false, true)) {
            return;
        }
        List<ClassLoader> loaders = loaders(context);
        Log.i(TAG, "CEM reflect: probing " + CLASSES.length + " classes, live wc=" + live.size());
        for (String name : CLASSES) {
            Class<?> cls = findClass(name, loaders);
            record(report, "class/" + simpleName(name), cls != null,
                    cls == null ? "class not found" : "visible to the host loader");
        }
        if (live.isEmpty()) {
            record(report, "webcontents/instance", false, "no live WebContents to inspect");
            return;
        }
        Object webContents = live.get(0);
        probeWebContents(report, webContents, loaders);
        probeTabs(report, webContents, loaders);
        probeInjector(report, webContents, loaders);
        Class<?> iface = findClass("org.chromium.content_public.browser.WebContents", loaders);
        logMethods(iface, "WebContents-interface");
        logMethods(findClass("org.chromium.content.browser.webcontents.WebContentsImpl",
                loaders), "WebContentsImpl");
        logMethods(findClass("org.chromium.chrome.browser.tab.TabImpl", loaders), "TabImpl");
        logMethods(findClass("org.chromium.content.browser.webcontents.WebContentsObserverProxy",
                loaders), "WebContentsObserverProxy");
        logConstructors(findClass("org.chromium.content.browser.JavascriptInjectorImpl",
                loaders), "JavascriptInjectorImpl");
        logMethods(findClass("org.chromium.content.browser.JavascriptInjectorImpl",
                loaders), "JavascriptInjectorImpl");
        logMethods(findClass("org.chromium.url.GURL", loaders), "GURL");
        probeJniEntry(report, findClass(
                "org.chromium.content.browser.webcontents.WebContentsImplJni", loaders),
                "WebContentsImplJni", loaders);
        probeGenJni(report, loaders);
        probeOriginMatcher(report, loaders);
        probeStructural(report, webContents, iface, loaders);
    }

    /** Logs the jni_zero generated dispatcher and any JS-execution entry. */
    private static void probeGenJni(HostCapabilityReport report, List<ClassLoader> loaders) {
        for (String name : new String[] {"org.jni_zero.GEN_JNI", "org.jni_zero.N"}) {
            Class<?> cls = findClass(name, loaders);
            if (cls == null) {
                record(report, "jni_zero/" + simpleName(name), false,
                        "dispatcher class not found");
                continue;
            }
            int nativeCount = 0;
            int evaluateCount = 0;
            StringBuilder names = new StringBuilder();
            for (Method method : cls.getDeclaredMethods()) {
                if (java.lang.reflect.Modifier.isNative(method.getModifiers())) {
                    nativeCount++;
                }
                String methodName = method.getName();
                if (methodName.toLowerCase(java.util.Locale.ROOT).contains("evaluate")) {
                    evaluateCount++;
                    names.append(methodName).append('/')
                            .append(method.getParameterCount()).append(' ');
                }
            }
            record(report, "jni_zero/" + simpleName(name), true,
                    "methods=" + cls.getDeclaredMethods().length
                            + " native=" + nativeCount
                            + " evaluate-like=" + evaluateCount
                            + (names.length() == 0 ? "" : " [" + names + "]"));
        }
    }

    /**
     * Checks whether OriginMatcher can be created and configured by structure.
     *
     * <p>The class name survives (it is referenced from the injector's JNI
     * descriptor), but its Java-only members are renamed and its generated
     * {@code OriginMatcherJni} proxy may have been folded into the dispatcher.
     * Creating an instance is the only way to prove the matcher can actually
     * be used for injection.
     */
    private static void probeOriginMatcher(HostCapabilityReport report,
                                           List<ClassLoader> loaders) {
        Class<?> cls = findClass(
                "org.chromium.components.origin_matcher.OriginMatcher", loaders);
        if (cls == null) {
            record(report, "origin_matcher/create", false, "OriginMatcher not visible");
            return;
        }
        Class<?> ruleReturn = null;
        Method setRules = null;
        Method serialize = null;
        Method destroy = null;
        try {
            Object matcher = cls.getConstructor().newInstance();
            Method[] methods = cls.getDeclaredMethods();
            for (Method method : methods) {
                Class<?>[] params = method.getParameterTypes();
                if (params.length == 1 && params[0] == List.class) {
                    setRules = method;
                    ruleReturn = method.getReturnType();
                } else if (params.length == 0 && method.getReturnType() == List.class) {
                    serialize = method;
                } else if (params.length == 0
                        && method.getReturnType() == Void.TYPE) {
                    destroy = method;
                }
            }
            String rules = "unavailable";
            if (setRules != null) {
                Object bad = setRules.invoke(matcher,
                        List.of("http://127.0.0.1:8137"));
                rules = "bad=" + bad;
            }
            String serialized = "unavailable";
            if (serialize != null) {
                serialized = String.valueOf(serialize.invoke(matcher));
            }
            record(report, "origin_matcher/create", true,
                    "setRules=" + (setRules == null ? "missing"
                            : setRules.getName() + "/" + ruleReturn.getSimpleName())
                            + " serialize=" + (serialize == null ? "missing"
                                    : serialize.getName())
                            + " destroy=" + (destroy == null ? "missing"
                                    : destroy.getName())
                            + " " + rules + " serialized=" + serialized);
            if (destroy != null) {
                destroy.invoke(matcher);
            }
        } catch (Throwable t) {
            record(report, "origin_matcher/create", false,
                    "instance unusable: " + t);
        }
    }

    /**
     * Resolves a jni_zero {@code XxxJni.get()} proxy and its native methods.
     *
     * <p>The generated proxy class is part of the JNI ABI, so it keeps its
     * name even when every Java-only caller of the wrapper is obfuscated. Its
     * {@code get()} returns the {@code Natives} interface, whose method names
     * are the ones {@code RegisterNatives} binds.
     */
    private static void probeJniEntry(HostCapabilityReport report, Class<?> jniClass,
                                      String label, List<ClassLoader> loaders) {
        if (jniClass == null) {
            record(report, "jni/" + label, false, "generated JNI proxy class not found");
            return;
        }
        try {
            Object natives = jniClass.getMethod("get").invoke(null);
            Class<?> set = natives.getClass();
            Method evaluate = findMethod(set, "evaluateJavaScript",
                    long.class, String.class, findClass(
                            "org.chromium.content_public.browser.JavaScriptCallback", loaders));
            record(report, "jni/" + label, evaluate != null,
                    evaluate == null ? "get() resolved but evaluateJavaScript(long,String,callback)"
                            + " not present; natives=" + set.getName()
                            : "get()=" + set.getName() + " evaluateJavaScript present");
            logMethods(set, label + "-natives");
        } catch (Throwable t) {
            record(report, "jni/" + label, false, String.valueOf(t));
        }
    }

    /**
     * Finds the JS execution entry point by signature, not by name.
     *
     * <p>Release builds may rename Java-only members ({@code evaluateJavaScript}
     * became obfuscated on the installed Chrome), while the JNI-visible names
     * stay. The parameter and return types are part of the method's linkage, so
     * matching {@code void (String, JavaScriptCallback)} finds the same entry
     * point regardless of the name R8 chose.
     */
    private static void probeStructural(HostCapabilityReport report, Object webContents,
                                        Class<?> iface, List<ClassLoader> loaders) {
        if (iface == null) {
            return;
        }
        Class<?> callbackClass = findClass(
                "org.chromium.content_public.browser.JavaScriptCallback", loaders);
        Method evaluate = null;
        for (Method method : iface.getMethods()) {
            Class<?>[] params = method.getParameterTypes();
            if (params.length == 2 && params[0] == String.class
                    && params[1] == callbackClass) {
                evaluate = method;
                break;
            }
        }
        record(report, "webcontents/evaluate-by-signature", evaluate != null,
                evaluate == null ? "no void(String,JavaScriptCallback) on WebContents"
                        : "method=" + evaluate.getName() + " on "
                                + evaluate.getDeclaringClass().getName());
        Class<?> gurl = findClass("org.chromium.url.GURL", loaders);
        if (gurl != null) {
            for (Method method : iface.getMethods()) {
                if (method.getParameterCount() != 0 || method.getReturnType() != gurl) {
                    continue;
                }
                String value;
                try {
                    Object url = method.invoke(webContents);
                    Method spec = url == null ? null : findMethod(url.getClass(), "getSpec");
                    value = spec == null ? "null" : String.valueOf(spec.invoke(url));
                    if (url != null) {
                        StringBuilder strings = new StringBuilder();
                        for (Method accessor : url.getClass().getDeclaredMethods()) {
                            if (accessor.getParameterCount() != 0
                                    || accessor.getReturnType() != String.class) {
                                continue;
                            }
                            try {
                                strings.append(accessor.getName()).append('=')
                                        .append(accessor.invoke(url)).append(' ');
                            } catch (Throwable ignored) {
                                // an accessor that throws is not the spec getter
                            }
                        }
                        value += " strings[" + strings + "]";
                    }
                } catch (Throwable t) {
                    value = "error:" + t;
                }
                record(report, "webcontents/url-method/" + method.getName(), true,
                        "value=" + value);
            }
        }
    }

    /** Logs constructor signatures for a class the bridge may instantiate. */
    private static void logConstructors(Class<?> cls, String label) {
        if (cls == null) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (Constructor<?> ctor : cls.getDeclaredConstructors()) {
            sb.append('(');
            for (Class<?> param : ctor.getParameterTypes()) {
                sb.append(param.getSimpleName()).append(',');
            }
            sb.append(") ");
        }
        Log.i(TAG, "CEM reflect: " + label + " constructors: " + sb);
    }

    /** Logs all declared method signatures for a class, parents included. */
    private static void logMethods(Class<?> cls, String label) {
        if (cls == null) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        Class<?> current = cls;
        while (current != null && sb.length() < 6000) {
            for (Method method : current.getDeclaredMethods()) {
                sb.append(method.getName()).append('(');
                for (Class<?> param : method.getParameterTypes()) {
                    sb.append(param.getSimpleName()).append(',');
                }
                sb.append(")->").append(method.getReturnType().getSimpleName()).append(' ');
            }
            current = current.getSuperclass();
        }
        Log.i(TAG, "CEM reflect: " + label + " declared methods: " + sb);
    }

    private static void probeWebContents(HostCapabilityReport report, Object webContents,
                                         List<ClassLoader> loaders) {
        Class<?> callbackClass = findClass(
                "org.chromium.content_public.browser.JavaScriptCallback", loaders);
        Class<?> iface = findClass("org.chromium.content_public.browser.WebContents", loaders);
        Method evaluate = findMethod(webContents.getClass(), "evaluateJavaScript",
                String.class, callbackClass);
        if (evaluate == null) {
            evaluate = findMethod(iface, "evaluateJavaScript", String.class, callbackClass);
        }
        record(report, "webcontents/evaluateJavaScript", evaluate != null,
                evaluate == null ? "evaluateJavaScript(String,JavaScriptCallback) not found"
                        : "declared on " + evaluate.getDeclaringClass().getName());
        Method getUrl = findMethod(webContents.getClass(), "getUrl");
        if (getUrl == null) {
            getUrl = findMethod(iface, "getUrl");
        }
        if (getUrl == null) {
            getUrl = findMethod(webContents.getClass(), "getLastCommittedUrl");
        }
        if (getUrl == null) {
            getUrl = findMethod(iface, "getLastCommittedUrl");
        }
        record(report, "webcontents/getUrl", getUrl != null,
                getUrl == null ? "getUrl/getLastCommittedUrl not found"
                        : "declared on " + getUrl.getDeclaringClass().getName());
        Method getTitle = findMethod(webContents.getClass(), "getTitle");
        if (getTitle == null) {
            getTitle = findMethod(iface, "getTitle");
        }
        record(report, "webcontents/getTitle", getTitle != null,
                getTitle == null ? "getTitle not found"
                        : "return=" + getTitle.getReturnType().getName());
        Method visibility = findMethod(webContents.getClass(), "getVisibility");
        if (visibility == null) {
            visibility = findMethod(iface, "getVisibility");
        }
        record(report, "webcontents/getVisibility", visibility != null,
                visibility == null ? "getVisibility not found"
                        : "value=" + invokeInt(visibility, webContents));

        if (getUrl != null) {
            try {
                Object url = getUrl.invoke(webContents);
                Method getSpec = url == null ? null : findMethod(url.getClass(), "getSpec");
                String spec = getSpec == null ? null : (String) getSpec.invoke(url);
                record(report, "webcontents/url-spec", spec != null,
                        spec == null ? "GURL.getSpec not resolvable" : "url=" + spec);
            } catch (Throwable t) {
                record(report, "webcontents/url-spec", false, String.valueOf(t));
            }
        }
        logInterfaceMethods(report, iface);
        logDeclaredMethods(webContents.getClass(), "WebContentsImpl");
    }

    /** Logs the interface methods so the bridge can match a renamed impl. */
    private static void logInterfaceMethods(HostCapabilityReport report, Class<?> iface) {
        if (iface == null) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (Method method : iface.getDeclaredMethods()) {
            String name = method.getName();
            if (name.startsWith("get") || name.startsWith("is") || name.startsWith("evaluate")
                    || name.startsWith("load") || name.startsWith("post")) {
                sb.append(name).append('/').append(method.getParameterCount()).append(' ');
            }
        }
        Log.i(TAG, "CEM reflect: WebContents interface methods: " + sb);
        report.put("host_reflection/webcontents/interface-methods",
                HostCapabilityReport.State.PRESENT, sb.toString());
    }

    /** Logs concrete method names without arguments, for structural matching. */
    private static void logDeclaredMethods(Class<?> cls, String label) {
        if (cls == null) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        Class<?> current = cls;
        while (current != null && sb.length() < 3000) {
            for (Method method : current.getDeclaredMethods()) {
                String name = method.getName();
                if (name.startsWith("evaluate") || name.startsWith("get") || name.equals("isHidden")
                        || name.equals("isIncognito")) {
                    sb.append(name).append('/').append(method.getParameterCount()).append(' ');
                }
            }
            current = current.getSuperclass();
        }
        Log.i(TAG, "CEM reflect: " + label + " methods: " + sb);
    }

    private static void probeTabs(HostCapabilityReport report, Object webContents,
                                  List<ClassLoader> loaders) {
        Class<?> jniClass = findClass("org.chromium.chrome.browser.tab.TabImplJni", loaders);
        if (jniClass == null) {
            record(report, "tab/fromWebContents", false,
                    "TabImplJni not visible; tab identity unavailable");
            return;
        }
        Object tab = null;
        String detail;
        try {
            Object proxy = jniClass.getMethod("get").invoke(null);
            Method from = findMethod(proxy.getClass(), "fromWebContents",
                    findClass("org.chromium.content_public.browser.WebContents", loaders));
            if (from == null) {
                detail = "fromWebContents(WebContents) not found on " + proxy.getClass().getName();
            } else {
                from.setAccessible(true);
                tab = from.invoke(proxy, webContents);
                detail = tab == null ? "native tab mapping returned null"
                        : "tab class=" + tab.getClass().getName();
            }
        } catch (Throwable t) {
            detail = String.valueOf(t);
        }
        record(report, "tab/fromWebContents", tab != null, detail);
        if (tab == null) {
            return;
        }
        int id = invokeInt(findMethod(tab.getClass(), "getId"), tab);
        record(report, "tab/getId", id >= 0, "id=" + id);
        Method getUrl = findMethod(tab.getClass(), "getUrl");
        if (getUrl != null) {
            try {
                Object url = getUrl.invoke(tab);
                Method getSpec = url == null ? null : findMethod(url.getClass(), "getSpec");
                String spec = getSpec == null ? null : (String) getSpec.invoke(url);
                record(report, "tab/getUrl", spec != null, "url=" + spec);
            } catch (Throwable t) {
                record(report, "tab/getUrl", false, String.valueOf(t));
            }
        } else {
            record(report, "tab/getUrl", false, "Tab.getUrl not found");
        }
        Method hidden = findMethod(tab.getClass(), "isHidden");
        record(report, "tab/isHidden", hidden != null,
                hidden == null ? "Tab.isHidden not found"
                        : "value=" + invokeBoolean(hidden, tab));
        Method incognito = findMethod(tab.getClass(), "isIncognito");
        record(report, "tab/isIncognito", incognito != null,
                incognito == null ? "Tab.isIncognito not found"
                        : "value=" + invokeBoolean(incognito, tab));
    }

    private static void probeInjector(HostCapabilityReport report, Object webContents,
                                      List<ClassLoader> loaders) {
        Class<?> impl = findClass("org.chromium.content.browser.JavascriptInjectorImpl", loaders);
        if (impl == null) {
            record(report, "injector/class", false, "JavascriptInjectorImpl not visible");
            return;
        }
        Class<?> matcherClass = findClass(
                "org.chromium.components.origin_matcher.OriginMatcher", loaders);
        Constructor<?> ctor = null;
        for (Constructor<?> candidate : impl.getDeclaredConstructors()) {
            Class<?>[] params = candidate.getParameterTypes();
            if (params.length == 1 && params[0].isInstance(webContents)) {
                ctor = candidate;
                break;
            }
        }
        record(report, "injector/constructor", ctor != null,
                ctor == null ? "no single-parameter constructor accepting the live WebContents"
                        : "present " + java.util.Arrays.toString(ctor.getParameterTypes()));
        if (ctor != null) {
            try {
                ctor.setAccessible(true);
                Object injector = ctor.newInstance(webContents);
                record(report, "injector/instance", injector != null,
                        injector == null ? "constructor returned null"
                                : "created " + injector.getClass().getName());
            } catch (Throwable t) {
                record(report, "injector/instance", false, "constructor failed: " + t);
            }
        }
        Method addByOrigins = null;
        for (Method method : impl.getDeclaredMethods()) {
            Class<?>[] params = method.getParameterTypes();
            if (params.length == 3 && params[1] == String.class
                    && matcherClass != null && params[2] == matcherClass) {
                addByOrigins = method;
                break;
            }
        }
        record(report, "injector/addByOrigins", addByOrigins != null,
                addByOrigins == null ? "no (Object,String,OriginMatcher) method"
                        : "method=" + addByOrigins.getName()
                                + " params=" + java.util.Arrays.toString(
                                        addByOrigins.getParameterTypes()));
        Method setRuleList = null;
        if (matcherClass != null) {
            for (Method method : matcherClass.getDeclaredMethods()) {
                Class<?>[] params = method.getParameterTypes();
                if (params.length == 1 && params[0] == List.class) {
                    setRuleList = method;
                    break;
                }
            }
        }
        record(report, "injector/originMatcher", setRuleList != null,
                setRuleList == null ? "OriginMatcher list setter not found"
                        : "method=" + setRuleList.getName()
                                + " returns=" + setRuleList.getReturnType().getSimpleName());
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static List<ClassLoader> loaders(Context context) {
        List<ClassLoader> loaders = new ArrayList<>();
        if (context != null) {
            loaders.add(context.getClassLoader());
            loaders.add(context.getClass().getClassLoader());
        }
        ClassLoader thread = Thread.currentThread().getContextClassLoader();
        if (thread != null) {
            loaders.add(thread);
        }
        loaders.add(HostReflectionProbe.class.getClassLoader());
        return loaders;
    }

    @Nullable
    private static Class<?> findClass(String name, List<ClassLoader> loaders) {
        for (ClassLoader loader : loaders) {
            if (loader == null) {
                continue;
            }
            try {
                return Class.forName(name, false, loader);
            } catch (Throwable ignored) {
                // try the next loader
            }
        }
        return null;
    }

    @Nullable
    private static Method findMethod(Class<?> cls, String name, Class<?>... params) {
        if (cls == null) {
            return null;
        }
        try {
            Method method = cls.getMethod(name, params);
            method.setAccessible(true);
            return method;
        } catch (Throwable ignored) {
            // Some public API methods are declared on a package-private impl;
            // fall back to the declared hierarchy scan.
        }
        while (cls != null) {
            try {
                Method method = cls.getDeclaredMethod(name, params);
                method.setAccessible(true);
                return method;
            } catch (Throwable ignored) {
                cls = cls.getSuperclass();
            }
        }
        return null;
    }

    private static int invokeInt(@Nullable Method method, Object target) {
        if (method == null) {
            return -1;
        }
        try {
            Object value = method.invoke(target);
            return value instanceof Integer ? (Integer) value : -1;
        } catch (Throwable t) {
            Log.d(TAG, "CEM reflect: " + method.getName() + " failed: " + t);
            return -1;
        }
    }

    private static String invokeBoolean(@Nullable Method method, Object target) {
        if (method == null) {
            return "unavailable";
        }
        try {
            return String.valueOf(method.invoke(target));
        } catch (Throwable t) {
            return "error:" + t;
        }
    }

    private static String simpleName(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? name : name.substring(dot + 1);
    }

    private static void record(HostCapabilityReport report, String name, boolean present,
                               String detail) {
        String state = present ? "ok" : "missing";
        Log.i(TAG, "CEM reflect: " + name + "=" + state + " — " + detail);
        report.put("host_reflection/" + name,
                present ? HostCapabilityReport.State.PRESENT
                        : HostCapabilityReport.State.ABSENT,
                detail);
    }
}
