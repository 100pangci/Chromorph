// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

import android.util.Log;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Array;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.ArrayList;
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
    /**
     * WebContentsImpl has carried both a primary-frame and a focused-frame
     * accessor in some Chrome builds.  They have the same Java shape after R8
     * and the names are not stable, so keep every shape-compatible candidate
     * and select it only after checking the live frame identity.
     */
    private final Method[] mainCandidates;
    private final Method frameMain, privateFrame, frames, globalId, lookup;

    private HostFrameQuery(Class<?> contents, Class<?> frame) throws ReflectiveOperationException {
        mainCandidates = findMainCandidates(contents, frame);
        if (mainCandidates.length == 0) {
            throw new NoSuchMethodException("main frame candidates");
        }
        Class<?> frameReturn = mainCandidates[0].getReturnType();
        frameMain = findFrameMain(frame, frameReturn);
        privateFrame = findRequired(frame, "isIncognito", boolean.class);
        IdentityMethods identity = findIdentityMethods(contents, frame, frameReturn);
        globalId = identity.id;
        lookup = identity.lookup;
        frames = findFrameList(frame);
        if (!frameReturn.isAssignableFrom(frame)
                || frameMain.getReturnType() != frameReturn
                || !frameReturn.isAssignableFrom(lookup.getReturnType())
                || privateFrame.getReturnType() != boolean.class) {
            throw new NoSuchMethodException("frame identity");
        }
        for (Method method : allMethods()) {
            method.setAccessible(true);
        }
    }

    private Method[] allMethods() {
        Method[] methods = new Method[mainCandidates.length + 5];
        System.arraycopy(mainCandidates, 0, methods, 0, mainCandidates.length);
        int offset = mainCandidates.length;
        methods[offset++] = frameMain;
        methods[offset++] = privateFrame;
        methods[offset++] = frames;
        methods[offset++] = globalId;
        methods[offset] = lookup;
        return methods;
    }

    /** Return all preferred-name or shape-compatible primary-frame methods. */
    private static Method[] findMainCandidates(Class<?> contents, Class<?> frame)
            throws NoSuchMethodException {
        List<Method> named = new ArrayList<>();
        for (Method method : contents.getDeclaredMethods()) {
            if (!isInstanceNoArg(method) || !"getMainFrame".equals(method.getName())
                    || !isFrameReturn(method.getReturnType(), frame)) continue;
            named.add(method);
        }
        if (!named.isEmpty()) {
            if (named.size() != 1) throw new NoSuchMethodException("ambiguous named main frame");
            return named.toArray(new Method[0]);
        }
        List<Method> shaped = new ArrayList<>();
        for (Method method : contents.getDeclaredMethods()) {
            if (isInstanceNoArg(method) && isFrameReturn(method.getReturnType(), frame)) {
                shaped.add(method);
            }
        }
        if (shaped.isEmpty()) throw new NoSuchMethodException("main frame shape");
        return shaped.toArray(new Method[0]);
    }

    private static Method findFrameMain(Class<?> frame, Class<?> returnType)
            throws NoSuchMethodException {
        List<Method> named = new ArrayList<>();
        for (Method method : frame.getDeclaredMethods()) {
            if (isInstanceNoArg(method) && "getMainFrame".equals(method.getName())
                    && method.getReturnType() == returnType) named.add(method);
        }
        if (!named.isEmpty()) {
            if (named.size() != 1) throw new NoSuchMethodException("ambiguous named frame main");
            return named.get(0);
        }
        List<Method> shaped = new ArrayList<>();
        for (Method method : frame.getDeclaredMethods()) {
            if (isInstanceNoArg(method) && method.getReturnType() == returnType) {
                shaped.add(method);
            }
        }
        if (shaped.size() != 1) throw new NoSuchMethodException("ambiguous frame main shape");
        return shaped.get(0);
    }

    private static Method findRequired(Class<?> owner, String name, Class<?> returnType)
            throws NoSuchMethodException {
        Method found = null;
        for (Method method : owner.getDeclaredMethods()) {
            if (!isInstanceNoArg(method) || !name.equals(method.getName())
                    || method.getReturnType() != returnType) continue;
            if (found != null) throw new NoSuchMethodException("ambiguous " + name);
            found = method;
        }
        if (found == null) throw new NoSuchMethodException("missing " + name);
        return found;
    }

    private static Method findFrameList(Class<?> frame) throws NoSuchMethodException {
        List<Method> named = new ArrayList<>();
        for (Method method : frame.getDeclaredMethods()) {
            if (isInstanceNoArg(method) && "getAllRenderFrameHosts".equals(method.getName())
                    && (method.getReturnType() == List.class || method.getReturnType().isArray())) {
                named.add(method);
            }
        }
        if (!named.isEmpty()) {
            if (named.size() != 1) throw new NoSuchMethodException("ambiguous named frame list");
            return named.get(0);
        }
        List<Method> shaped = new ArrayList<>();
        for (Method method : frame.getDeclaredMethods()) {
            if (isInstanceNoArg(method)
                    && (method.getReturnType() == List.class || method.getReturnType().isArray())) {
                shaped.add(method);
            }
        }
        if (shaped.size() != 1) throw new NoSuchMethodException("ambiguous frame list shape");
        return shaped.get(0);
    }

    private static boolean isInstanceNoArg(Method method) {
        return !Modifier.isStatic(method.getModifiers()) && method.getParameterCount() == 0;
    }

    private static boolean isFrameReturn(Class<?> returnType, Class<?> frame) {
        return returnType != void.class && returnType.isInterface()
                && returnType.isAssignableFrom(frame);
    }

    /** Pair a frame identity accessor with the host's reverse lookup method. */
    private static IdentityMethods findIdentityMethods(Class<?> contents, Class<?> frame,
                                                       Class<?> frameReturn)
            throws NoSuchMethodException {
        List<Method> namedIds = new ArrayList<>();
        for (Method method : frame.getDeclaredMethods()) {
            if (isInstanceNoArg(method) && "getGlobalRenderFrameHostId".equals(method.getName())
                    && !method.getReturnType().isPrimitive()) namedIds.add(method);
        }
        if (!namedIds.isEmpty()) {
            if (namedIds.size() != 1) throw new NoSuchMethodException("ambiguous named frame id");
            Method lookup = findLookup(contents, namedIds.get(0).getReturnType(), frameReturn);
            return new IdentityMethods(namedIds.get(0), lookup);
        }

        List<IdentityMethods> pairs = new ArrayList<>();
        for (Method id : frame.getDeclaredMethods()) {
            if (!isInstanceNoArg(id) || id.getReturnType().isPrimitive()
                    || id.getReturnType() == String.class || id.getReturnType() == List.class
                    || id.getReturnType().isArray()) continue;
            Method lookup = null;
            for (Method candidate : contents.getDeclaredMethods()) {
                if (!isInstanceNoArg(candidate) || candidate.getParameterCount() != 1
                        || candidate.getParameterTypes()[0] != id.getReturnType()
                        || !frameReturn.isAssignableFrom(candidate.getReturnType())) continue;
                if (lookup != null) {
                    lookup = null;
                    break;
                }
                lookup = candidate;
            }
            if (lookup != null) pairs.add(new IdentityMethods(id, lookup));
        }
        if (pairs.size() != 1) throw new NoSuchMethodException("ambiguous frame id shape");
        return pairs.get(0);
    }

    private static Method findLookup(Class<?> contents, Class<?> idType, Class<?> frameReturn)
            throws NoSuchMethodException {
        Method found = null;
        for (Method method : contents.getDeclaredMethods()) {
            if (!Modifier.isStatic(method.getModifiers()) && method.getParameterCount() == 1
                    && method.getParameterTypes()[0] == idType
                    && frameReturn.isAssignableFrom(method.getReturnType())) {
                if (found != null) throw new NoSuchMethodException("ambiguous frame lookup");
                found = method;
            }
        }
        if (found == null) throw new NoSuchMethodException("missing frame lookup");
        return found;
    }

    private static final class IdentityMethods {
        final Method id;
        final Method lookup;

        IdentityMethods(Method id, Method lookup) {
            this.id = id;
            this.lookup = lookup;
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
            Method namedCreate = null;
            for (Method m : frame.getDeclaredMethods()) {
                Class<?>[] p = m.getParameterTypes();
                if (!Modifier.isStatic(m.getModifiers())
                        || m.getReturnType() != frame || p.length != 5 || p[0] != long.class
                        || p[1].isPrimitive() || p[2] != boolean.class || p[3] != int.class
                        || p[4] != int.class) continue;
                if ("create".equals(m.getName())) {
                    if (namedCreate != null) return;
                    namedCreate = m;
                } else {
                    if (create != null) return;
                    create = m;
                }
            }
            if (namedCreate != null) create = namedCreate;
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
            return primaryProcess(contents, null) == null ? null : binding.resolveMain(contents);
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            return null;
        }
    }

    static boolean mark(Object contents, String key, String value) {
        try {
            if (primaryProcess(contents, null) == null) return false;
            return markFrame(binding.resolveMain(contents), key, value);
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
        Object top = api.resolveMain(contents);
        if (top == null || (boolean) api.privateFrame.invoke(top)
                || api.frameMain.invoke(top) != top
                || api.lookup.invoke(contents, api.globalId.invoke(top)) != top) return null;
        Integer process = PROCESSES.get(top);
        if (process == null) return null;
        if (tree != null) {
            List<?> all = asFrameList(api.frames.invoke(top));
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

    /** Resolve a primary frame by live self-identity and reverse-ID evidence. */
    private Object resolveMain(Object contents) throws ReflectiveOperationException {
        List<Object> matches = new ArrayList<>();
        for (Method candidate : mainCandidates) {
            Object frame = candidate.invoke(contents);
            if (frame == null || !frameMain.getDeclaringClass().isInstance(frame)
                    || (boolean) privateFrame.invoke(frame)
                    || frameMain.invoke(frame) != frame
                    || lookup.invoke(contents, globalId.invoke(frame)) != frame
                    || PROCESSES.get(frame) == null) continue;
            matches.add(frame);
        }
        return matches.size() == 1 ? matches.get(0) : null;
    }

    @SuppressWarnings("unchecked")
    private static List<?> asFrameList(Object value) {
        if (value instanceof List) return (List<?>) value;
        if (value == null || !value.getClass().isArray()) return null;
        int length = Array.getLength(value);
        List<Object> out = new ArrayList<>(length);
        for (int i = 0; i < length; i++) out.add(Array.get(value, i));
        return out;
    }
}
