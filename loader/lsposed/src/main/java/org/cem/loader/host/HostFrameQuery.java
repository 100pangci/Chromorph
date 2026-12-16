// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

import android.util.Log;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/** Evidence for a single, currently committed outermost frame on the host UI thread. */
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

    static boolean mark(Object contents, String key, String value) {
        try {
            if (primaryProcess(contents, null) == null) return false;
            Object top = binding.main.invoke(contents);
            // Only use the host-provided isolated-world overload. R8 folds
            // Chrome's internal world ID into this method on some releases.
            Method execute = null;
            for (Method method : top.getClass().getDeclaredMethods()) {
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
            execute.invoke(top, "Object.defineProperty(globalThis," + name + ",{value:"
                    + org.cem.loader.ipc.Json.write(value) + ",configurable:true});"
                    + "setTimeout(()=>delete globalThis[" + name + "],5000)", null);
            return true;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }
    }

    static Integer primaryProcess(Object contents, Map<String, Object> tree)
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
            // The CDP session only owns same-process frames. Reject the whole
            // tree if a child cannot be tied to this regular primary frame.
            java.util.IdentityHashMap<Object, Boolean> seen = new java.util.IdentityHashMap<>();
            for (Object frame : all) {
                if (frame == null || seen.put(frame, true) != null
                        || (boolean) api.privateFrame.invoke(frame)
                        || api.frameMain.invoke(frame) != top
                        || api.lookup.invoke(contents, api.globalId.invoke(frame)) != frame
                        || !process.equals(PROCESSES.get(frame))) return null;
            }
            tree.put("frameCount", all.size());
        }
        return process;
    }
}
