// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Looper;
import android.util.Log;

import org.cem.loader.ipc.IpcException;
import org.cem.loader.ipc.IpcPeer;
import org.cem.loader.ipc.Json;
import org.cem.loader.ipc.Wire;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/** Read the ordered regular TabModel on Chrome's UI thread, without cached tab events. */
final class HostTabQuery {
    // The navigation entry carries an unrelated public handle. The one-use
    // runtime ticket never appears in the address bar, history or logs.
    private static final Map<Object, Grant> GRANTS = new WeakHashMap<>();

    private static final class Grant {
        final String route = ExtensionsUrl.DOCUMENT_PREFIX + UUID.randomUUID();
        final String ticket;
        final String session;
        final long generation;
        WeakReference<Object> tab;
        final ExtensionTabPlacement placement;

        Grant(IpcPeer peer, Map<String, Object> request) throws IpcException {
            session = peer.sessionId();
            generation = peer.generation();
            Object raw = request.get("ticket");
            if (!(raw instanceof String)
                    || !((String) raw).matches("[0-9a-fA-F]{32}")) throw unavailable("invalid grant");
            ticket = (String) raw;
            try {
                placement = new ExtensionTabPlacement(request);
            } catch (IllegalArgumentException e) {
                throw unavailable("invalid tab placement");
            }
        }
    }

    static Map<String, Object> createDocument(IpcPeer peer, Map<String, Object> request)
            throws ReflectiveOperationException, IpcException {
        if (binding == null || Looper.myLooper() != Looper.getMainLooper())
            throw unavailable("no tab model binding");
        return binding.snapshot(-1, null, new Grant(peer, request));
    }

    static String documentTicket(Object tab, String url, IpcPeer peer) {
        Grant grant = GRANTS.get(tab);
        if (grant == null || grant.tab.get() != tab || !grant.route.equals(url)
                || !grant.session.equals(peer.sessionId()) || grant.generation != peer.generation()
                || HostTabBridge.regularTabId(tab) < 0) return null;
        GRANTS.remove(tab);
        return grant.ticket;
    }
    private static final List<WeakReference<Object>> MODELS = new ArrayList<>();
    private static volatile HostTabQuery binding;
    private final Method nativePtr, activeModel, privateModel, restoring, count, index, at, indexOf;
    private final Method id, privateTab, destroyed, closing, custom, pinned, title, context;

    private static Method lookup(Class<?> owner, String name, Class<?> result, Class<?>... args)
            throws ReflectiveOperationException {
        Method method = owner.getDeclaredMethod(name, args);
        if (method.getReturnType() != result) throw new NoSuchMethodException(name);
        method.setAccessible(true);
        return method;
    }

    private HostTabQuery(Class<?> model, Class<?> tab) throws ReflectiveOperationException {
        Class<?> ptr = model.getDeclaredMethod("getNativePtr").getReturnType();
        if (ptr != long.class && !"org.jni_zero.JniPtr".equals(ptr.getName())) {
            throw new NoSuchMethodException("unsupported native handle");
        }
        nativePtr = lookup(model, "getNativePtr", ptr);
        activeModel = lookup(model, "isActiveModel", boolean.class);
        privateModel = lookup(model, "isIncognito", boolean.class);
        restoring = lookup(model, "isSessionRestoreInProgress", boolean.class);
        count = lookup(model, "getCount", int.class);
        index = lookup(model, "index", int.class);
        Class<?> item = model.getDeclaredMethod("getTabAt", int.class).getReturnType();
        if (!item.isAssignableFrom(tab)) throw new NoSuchMethodException("tab type mismatch");
        at = lookup(model, "getTabAt", item, int.class);
        indexOf = lookup(model, "getIndexOfTab", int.class, item);
        id = lookup(tab, "getId", int.class);
        privateTab = lookup(tab, "isIncognito", boolean.class);
        destroyed = lookup(tab, "isDestroyed", boolean.class);
        closing = lookup(tab, "isClosing", boolean.class);
        custom = lookup(tab, "isCustomTab", boolean.class);
        pinned = lookup(tab, "getIsPinned", boolean.class);
        title = lookup(tab, "getTitle", String.class);
        context = lookup(tab, "getContext", Context.class);
    }

    static synchronized void install(ClassLoader loader, Class<?> tab) {
        if (binding != null) return;
        try {
            Class<?> model = HostProbe.hostClass(
                    "org.chromium.chrome.browser.tabmodel.TabModelJniBridge", loader);
            if (model == null) return;
            HostTabQuery resolved = new HostTabQuery(model, tab);
            XC_MethodHook observe = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.hasThrowable()) return;
                    synchronized (MODELS) {
                        for (int i = MODELS.size() - 1; i >= 0; --i) {
                            Object known = MODELS.get(i).get();
                            if (known == param.thisObject) return;
                            if (known == null) MODELS.remove(i);
                        }
                        MODELS.add(new WeakReference<>(param.thisObject));
                    }
                }
            };
            // R8 can inline every constructor of the abstract JNI bridge.
            // Its concrete JNI methods still run on the actual model instance.
            boolean installed = !XposedBridge.hookAllConstructors(model, observe).isEmpty();
            for (Method getter : new Method[] {resolved.privateModel, resolved.indexOf,
                    model.getDeclaredMethod("getProfile")}) {
                if (Modifier.isAbstract(getter.getModifiers())
                        || Modifier.isStatic(getter.getModifiers())) continue;
                XposedBridge.hookMethod(getter, observe);
                installed = true;
            }
            if (!installed) return;
            binding = resolved;
            Log.i("CEM", "CEM tab query model signatures resolved");
        } catch (Throwable t) {
            Log.w("CEM", "CEM tab query unavailable: " + t.getClass().getSimpleName()
                    + " " + t.getMessage());
        }
    }

    private static IpcException unavailable(String reason) {
        Log.w("CEM", "CEM tab query unavailable: " + reason);
        return new IpcException(IpcException.Code.NOT_AVAILABLE, reason);
    }

    // Internal only. The framesFor IPC still requires the entire frame tree.
    static Map<String, Object> readContentTarget(int id) throws IpcException {
        return read(Collections.singletonMap("framesFor", id), null);
    }

    static Map<String, Object> read(Map<String, Object> params, HostFrameQuery.Frames frames)
            throws IpcException {
        HostTabQuery live = binding;
        if (live == null || Looper.myLooper() != Looper.getMainLooper()) {
            throw unavailable("no tab model binding");
        }
        try {
            int framesFor = -1;
            if (!params.isEmpty()) {
                Object value = params.get("framesFor");
                if ((frames == null ? params.size() != 1 :
                        params.size() != 2 || !Boolean.TRUE.equals(params.get("frameProcesses")))
                        || !(value instanceof Long || value instanceof Integer)
                        || ((Number) value).longValue() < 0
                        || ((Number) value).longValue() > Integer.MAX_VALUE) {
                    throw new IpcException(IpcException.Code.INVALID_ARGUMENT, "invalid frame target");
                }
                framesFor = ((Number) value).intValue();
            }
            return live.snapshot(framesFor, frames, null);
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw unavailable("tab model read failed " + e.getClass().getSimpleName());
        }
    }

    private Map<String, Object> snapshot(int framesFor, HostFrameQuery.Frames frames, Grant grant)
            throws ReflectiveOperationException, IpcException {
        List<Object> candidates = new ArrayList<>();
        synchronized (MODELS) {
            for (WeakReference<Object> ref : MODELS) {
                Object model = ref.get();
                if (model != null) candidates.add(model);
            }
        }
        Object selected = null;
        for (Object model : candidates) {
            Object ptr = nativePtr.invoke(model);
            if (ptr == null || Long.valueOf(0).equals(ptr) || !(boolean) activeModel.invoke(model)) {
                continue;
            }
            if ((boolean) privateModel.invoke(model)) throw unavailable("private model");
            // ArchivedTabModelSelector also has an active model. Its index()
            // always returns INVALID_TAB_INDEX and it owns no browser window.
            if ((int) index.invoke(model) < 0) continue;
            if (selected != null) throw unavailable("ambiguous active model");
            selected = model;
        }
        if (selected == null || (boolean) restoring.invoke(selected)) {
            throw unavailable("no ready active model");
        }
        int length = (int) count.invoke(selected);
        int current = (int) index.invoke(selected);
        if (current < 0 || current >= length || length > 1024) {
            throw unavailable("cannot enumerate active model");
        }
        Object active = at.invoke(selected, current);
        if (active == null || (boolean) privateTab.invoke(active)) {
            throw unavailable("active tab unavailable");
        }
        Context owner = (Context) context.invoke(active);
        for (int depth = 0; depth < 12 && owner instanceof ContextWrapper
                && !(owner instanceof Activity); depth++) {
            owner = ((ContextWrapper) owner).getBaseContext();
        }
        if (!(owner instanceof Activity) || ((Activity) owner).isDestroyed()
                || ((Activity) owner).isFinishing() || ((Activity) owner).getTaskId() < 0) {
            throw unavailable("no live host window");
        }
        Activity activity = (Activity) owner;
        if (activity.isInMultiWindowMode() || activity.isInPictureInPictureMode()
                || activity.getWindow() == null
                || !activity.getWindow().getDecorView().isAttachedToWindow()) {
            throw unavailable("unsupported or detached host window");
        }
        int window = activity.getTaskId();
        if (grant != null) {
            if (!grant.placement.acceptsParent(window, (int) id.invoke(active), current)
                    || (boolean) custom.invoke(active) || (boolean) destroyed.invoke(active)
                    || (boolean) closing.invoke(active)) throw unavailable("invalid parent tab");
            Object created = HostTabBridge.createExtensionTab(
                    activity, grant.route, active, grant.placement.position);
            if (created == null || created == active || (boolean) privateTab.invoke(created)
                    || (boolean) custom.invoke(created) || (boolean) destroyed.invoke(created)
                    || (boolean) closing.invoke(created)) throw unavailable("invalid new tab");
            int position = (int) indexOf.invoke(selected, created);
            int tabId = (int) id.invoke(created);
            if (!grant.placement.acceptsResult(position, (int) indexOf.invoke(selected, active))
                    || tabId < 0 || at.invoke(selected, position) != created
                    || position != (int) index.invoke(selected)) throw unavailable("new tab not active");
            grant.tab = new WeakReference<>(created);
            GRANTS.put(created, grant);
            Map<String, Object> tab = new LinkedHashMap<>();
            tab.put("id", tabId);
            tab.put("windowId", window);
            tab.put("index", position);
            tab.put("incognito", false);
            tab.put("active", true);
            tab.put("pinned", pinned.invoke(created));
            return tab;
        }
        List<Object> rows = new ArrayList<>(length);
        Set<Integer> seen = new HashSet<>();
        for (int i = 0; i < length; i++) {
            Object tab = at.invoke(selected, i);
            if (tab == null || (boolean) privateTab.invoke(tab) || (boolean) custom.invoke(tab)
                    || (boolean) destroyed.invoke(tab) || (boolean) closing.invoke(tab)
                    || (int) indexOf.invoke(selected, tab) != i) {
                throw unavailable("inconsistent or unsupported tab");
            }
            int tabId = (int) id.invoke(tab);
            if (tabId < 0 || !seen.add(tabId)) throw unavailable("invalid tab identity");
            if (framesFor >= 0 && framesFor != tabId) continue;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", tabId);
            row.put("index", i);
            row.put("windowId", window);
            row.put("active", current == i);
            row.put("pinned", pinned.invoke(tab));
            row.put("incognito", false);
            // No URL inference from a pending navigation or another tab.
            HostTabBridge.CommitInfo commit = HostTabBridge.verifiedCommit(tab);
            if (framesFor >= 0) {
                Integer process = commit == null ? null
                        : HostTabBridge.primaryFrameProcess(tab, commit, frames);
                if (process == null) throw unavailable("unverified frame tree");
                if (frames != null) row.put("frameCount", frames.size());
                row.put("processId", process);
                row.put("documentId", commit.documentId);
                if (Integer.valueOf(1).equals(row.get("frameCount")))
                    Log.d("CEM", "CEM verified single host frame");
            }
            if (commit != null) {
                row.put("url", commit.url);
                row.put("title", title.invoke(tab));
                row.put("documentGeneration", commit.documentGeneration);
            }
            rows.add(row);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("tabs", rows);
        result.put("windowId", window);
        result.put("focused", activity.hasWindowFocus());
        if (Json.write(result).getBytes(StandardCharsets.UTF_8).length > Wire.MAX_PAYLOAD - 1024) {
            throw unavailable("tab snapshot exceeds IPC budget");
        }
        Log.d("CEM", "CEM ordered regular tab snapshot count=" + rows.size());
        return result;
    }
}
