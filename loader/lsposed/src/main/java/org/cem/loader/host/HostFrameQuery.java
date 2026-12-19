// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

import android.util.Log;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/** UI-thread evidence for a regular primary frame and its current descendants. */
final class HostFrameQuery {
    private static final Map<Object, Integer> PROCESSES =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static volatile HostFrameQuery binding;
    private final Method main, frameMain, privateFrame, frames, globalId, lookup;

    private HostFrameQuery(Class<?> contents, Class<?> frame) throws ReflectiveOperationException {
        main = contents.getDeclaredMethod("getMainFrame");
        frameMain = frame.getDeclaredMethod("getMainFrame");
        privateFrame = frame.getDeclaredMethod("isIncognito");
        globalId = frame.getDeclaredMethod("getGlobalRenderFrameHostId");
        lookup = contents.getDeclaredMethod("getRenderFrameHostFromId", globalId.getReturnType());
        if (!main.getReturnType().isAssignableFrom(frame)
                || main.getReturnType() != frameMain.getReturnType()
                || lookup.getReturnType() != main.getReturnType()
                || privateFrame.getReturnType() != boolean.class) {
            throw new NoSuchMethodException("frame identity");
        }
        // RenderFrameHostImpl.getAllRenderFrameHosts is R8-renamed. Require
        // a unique instance signature and verify the result by object identity.
        Method list = null;
        for (Method method : frame.getDeclaredMethods()) {
            if (Modifier.isStatic(method.getModifiers()) || method.getParameterCount() != 0
                    || method.getReturnType() != List.class) continue;
            if (list != null) throw new NoSuchMethodException("ambiguous frame list");
            list = method;
        }
        if (list == null) throw new NoSuchMethodException("frame list");
        frames = list;
        for (Method method : new Method[] {main, frameMain, privateFrame, frames, globalId, lookup}) {
            method.setAccessible(true);
        }
    }

    static synchronized void install(ClassLoader loader) {
        if (binding != null) return;
        try {
            Class<?> contents = HostProbe.hostClass(
                    "org.chromium.content.browser.webcontents.WebContentsImpl", loader);
            Class<?> frame = HostProbe.hostClass(
                    "org.chromium.content.browser.framehost.RenderFrameHostImpl", loader);
            if (contents == null || frame == null) return;
            HostFrameQuery resolved = new HostFrameQuery(contents, frame);
            Method create = null;
            for (Method m : frame.getDeclaredMethods()) {
                Class<?>[] p = m.getParameterTypes();
                if (!m.getName().equals("create") || !Modifier.isStatic(m.getModifiers())
                        || m.getReturnType() != frame || p.length != 5 || p[0] != long.class
                        || p[1].isPrimitive() || p[2] != boolean.class || p[3] != int.class
                        || p[4] != int.class) continue;
                if (create != null) return;
                create = m;
            }
            if (create == null) return;
            // @CalledByNative create(..., isIncognito, renderProcessId, renderFrameId).
            // Observe Chrome's child process ID, never a pointer or an OS pid.
            XposedBridge.hookMethod(create, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!param.hasThrowable() && param.getResult() != null
                            && Boolean.FALSE.equals(param.args[2]) && (int) param.args[3] > 0) {
                        PROCESSES.put(param.getResult(), (Integer) param.args[3]);
                    }
                }
            });
            binding = resolved;
            Log.i("CEM", "CEM host frame signatures resolved");
        } catch (Throwable t) {
            Log.w("CEM", "CEM host frame lookup unavailable: " + t.getClass().getSimpleName());
        }
    }

    static Object primaryFrame(Object contents) {
        try {
            return primaryProcess(contents, null) == null ? null : binding.main.invoke(contents);
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            return null;
        }
    }

    static boolean mark(Object contents, String key, String value) {
        try {
            if (primaryProcess(contents, null) == null) return false;
            return markFrame(binding.main.invoke(contents), key, value);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }
    }

    private static boolean markFrame(Object frame, String key, String value) {
        try {
            // Only use the host-provided isolated-world overload. R8 folds
            // Chrome's internal world ID into this method on some releases.
            Method execute = null;
            for (Method method : frame.getClass().getDeclaredMethods()) {
                Class<?>[] params = method.getParameterTypes();
                if (!method.getName().equals("executeJavaScriptInIsolatedWorld")
                        || method.getReturnType() != void.class || params.length != 2
                        || params[0] != String.class || !params[1].isInterface()) continue;
                if (execute != null) return false;
                execute = method;
            }
            if (execute == null) return false;
            String name = org.cem.loader.ipc.Json.write(key);
            execute.setAccessible(true);
            execute.invoke(frame, "Object.defineProperty(globalThis," + name + ",{value:"
                    + org.cem.loader.ipc.Json.write(value) + ",configurable:true});"
                    + "setTimeout(()=>delete globalThis[" + name + "],5000)", null);
            return true;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }
    }

    /** One query only. Keep the actual RFHs on the UI thread and bind a
     * different random value to each descendant when targets are split. */
    static final class Frames {
        private final Map<Object, Integer> members = new IdentityHashMap<>();
        private Object root;
        final Map<String, Integer> challenges = new HashMap<>();
        String key;
        final boolean forScripts;

        Frames() { this(false); }
        Frames(boolean forScripts) { this.forScripts = forScripts; }

        int size() { return members.size(); }

        boolean current(Object contents) throws ReflectiveOperationException {
            Frames now = new Frames();
            if (collect(contents, now) == null || root != now.root || size() != now.size()) {
                return false;
            }
            for (Map.Entry<Object, Integer> frame : members.entrySet()) {
                if (!frame.getValue().equals(now.members.get(frame.getKey()))) return false;
            }
            return true;
        }
    }

    static Integer primaryProcess(Object contents, Frames tree)
            throws ReflectiveOperationException {
        Integer process = collect(contents, tree);
        if (process == null || tree == null) return process;
        for (Integer child : tree.members.values()) {
            if (tree.size() == 1 || (!tree.forScripts && process.equals(child))) continue;
            tree.key = UUID.randomUUID().toString();
            for (Map.Entry<Object, Integer> entry : tree.members.entrySet()) {
                if (entry.getKey() == tree.root) continue;
                String value = UUID.randomUUID().toString();
                if (tree.challenges.put(value, entry.getValue()) != null
                        || !markFrame(entry.getKey(), tree.key, value)) return null;
            }
            break;
        }
        return process;
    }

    private static Integer collect(Object contents, Frames tree)
            throws ReflectiveOperationException {
        HostFrameQuery api = binding;
        if (api == null || contents == null) return null;
        Object top = api.main.invoke(contents);
        if (top == null || (boolean) api.privateFrame.invoke(top)
                || api.frameMain.invoke(top) != top
                || api.lookup.invoke(contents, api.globalId.invoke(top)) != top) return null;
        Integer process = PROCESSES.get(top);
        if (process == null) return null;
        if (tree != null) {
            List<?> all = (List<?>) api.frames.invoke(top);
            if (all == null || all.isEmpty() || all.size() > 32 || all.get(0) != top) return null;
            tree.root = top;
            for (Object frame : all) {
                Integer child = PROCESSES.get(frame);
                if (frame == null || child == null || tree.members.put(frame, child) != null
                        || (boolean) api.privateFrame.invoke(frame)
                        || api.frameMain.invoke(frame) != top
                        || api.lookup.invoke(contents, api.globalId.invoke(frame)) != frame) return null;
            }
        }
        return process;
    }
}
