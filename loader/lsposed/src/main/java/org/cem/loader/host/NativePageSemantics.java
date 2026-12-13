// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Resolves which obfuscated {@code NativePage} no-argument void slot is
 * {@code reload()}.
 *
 * <p>The host interface declares {@code reload()}, {@code download()} and
 * {@code notifyHidingWithBack()} as three separate methods of the exact same
 * shape ({@code ()V}). Their names are renamed by R8, so a proxy cannot decide
 * by name which one the refresh button reached. The previous implementation
 * inferred it from what the host did over the following 200 ms, which is a
 * behavioural guess and can misclassify a fast Back.
 *
 * <p>This resolver reads the shipped bytecode instead. Upstream's only
 * {@code nativePage.reload()} call site is inside {@code TabImpl.reload()};
 * the other two slots are called from the toolbar back handler / download
 * helper, i.e. from other classes. If exactly one same-shape slot is invoked
 * by the host's {@code TabImpl}, that slot is the refresh slot. Zero matches,
 * or several distinct matches, are reported as unresolved rather than picking
 * one. An ambiguous result disables the caller-class fallback too: guessing
 * after detecting ambiguity is exactly what this class must not do.
 *
 * <p>The fallback for an unresolved build is still deterministic: a same-shape
 * slot invoked directly by {@code TabImpl} is the refresh slot, because that
 * is the caller identity, not a time-window inference.
 */
public final class NativePageSemantics {

    /** Classification of one proxied interface call. */
    public static final int IGNORE = 0;
    public static final int RELOAD = 1;

    private NativePageSemantics() {}

    /** The resolver's answer. {@code resolved} is false unless exactly one slot matched. */
    public static final class Resolution {
        @Nullable
        public final String reloadMethodName;
        public final boolean resolved;
        public final boolean ambiguous;
        /** Whether the invocation-time caller-class fallback may be used. */
        public final boolean callerFallbackAllowed;
        @NonNull
        public final String evidence;

        Resolution(@Nullable String reloadMethodName, boolean resolved, boolean ambiguous,
                   boolean callerFallbackAllowed, @NonNull String evidence) {
            this.reloadMethodName = reloadMethodName;
            this.resolved = resolved;
            this.ambiguous = ambiguous;
            this.callerFallbackAllowed = callerFallbackAllowed;
            this.evidence = evidence;
        }
    }

    /**
     * The resolution used before the shipped dex has been read (or when it
     * could not be read). It never guesses a slot; the caller-identity
     * fallback stays available because TabImpl's direct call remains a
     * deterministic signal even without bytecode evidence.
     */
    @NonNull
    public static Resolution unresolved(@NonNull String evidence) {
        return new Resolution(null, false, false, true, evidence);
    }

    /**
     * Every zero-argument void method the interface declares, renamed or not.
     *
     * <p>This set is the ambiguity domain: if the resolver ever reports a slot
     * outside it, the dex scan and the loaded interface disagree and the
     * answer must be rejected.
     */
    @NonNull
    public static Set<String> sameShapeSlots(@NonNull Class<?> nativePageClass) {
        Set<String> names = new LinkedHashSet<>();
        for (Method method : nativePageClass.getDeclaredMethods()) {
            if (method.getParameterCount() == 0 && method.getReturnType() == void.class) {
                names.add(method.getName());
            }
        }
        return names;
    }

    /**
     * Resolves the refresh slot from the installed host dex files.
     *
     * @param dexes every dex-bearing split of the installed host
     */
    @NonNull
    public static Resolution resolve(@NonNull List<HostDex> dexes,
                                     @NonNull Class<?> nativePageClass,
                                     @NonNull Class<?> tabImplClass) {
        // A slot whose upstream name survived R8 carries its role in the name
        // itself; it is not part of the obfuscation ambiguity. destroy() is
        // conserved on Chrome 158 (the proxy handler and Chrome's own
        // lifecycle call it by name), while reload() is renamed. Excluding the
        // conserved slot leaves the single TabImpl-invoked same-shape slot as
        // the refresh slot. If the conserved names ever disappear, the
        // remaining candidates stay ambiguous and refresh fails closed.
        Method namedReload = declaredNoArgVoid(nativePageClass, "reload");
        if (namedReload != null) {
            return new Resolution("reload", true, false, true,
                    "the host NativePage interface conserves reload() as a no-arg void slot");
        }
        Set<String> sameShape = sameShapeSlots(nativePageClass);
        boolean excludedDestroy = sameShape.remove("destroy");
        boolean excludedNamedReload = sameShape.remove("reload");
        if (sameShape.isEmpty()) {
            return new Resolution(null, false, false, false,
                    "the host NativePage interface declares no unresolved no-arg void slots"
                            + " (destroy=" + excludedDestroy
                            + ", reload=" + excludedNamedReload + ")");
        }
        String caller = descriptor(tabImplClass);
        String callee = descriptor(nativePageClass);
        Set<String> invoked = new LinkedHashSet<>();
        List<String> sites = new ArrayList<>();
        for (HostDex dex : dexes) {
            for (HostDex.InterfaceCallSite site : dex.interfaceCalls(caller, callee)) {
                if (!sameShape.contains(site.calleeName)) {
                    continue;
                }
                if (!"()V".equals(site.calleeSignature)) {
                    continue;
                }
                invoked.add(site.calleeName);
                sites.add(site.toString());
            }
        }
        if (invoked.size() == 1) {
            String slot = invoked.iterator().next();
            return new Resolution(slot, true, false, true,
                    "the only same-shape NativePage slot invoked from " + caller + " is "
                            + slot + " (" + sites.get(0) + ")");
        }
        if (invoked.size() > 1) {
            StringBuilder detail = new StringBuilder();
            for (String slot : invoked) {
                if (detail.length() > 0) {
                    detail.append(", ");
                }
                detail.append(slot);
            }
            return new Resolution(null, false, true, false,
                    "multiple unresolved same-shape NativePage slots are invoked from " + caller
                            + " (" + detail + "); refusing to choose"
                            + " (destroy/reload name-conserved slots excluded)");
        }
        return new Resolution(null, false, false, true,
                "no same-shape NativePage slot is invoked from " + caller
                        + "; refresh remains on the caller-identity fallback");
    }

    /**
     * Classifies one invocation of a no-argument void interface slot.
     *
     * @param methodName       the interface method the proxy was called through
     * @param resolvedSlot     the slot resolved from dex, or null
     * @param callerClassName  the immediate caller class, or null when unknown
     * @param tabImplClassName the host TabImpl class name, or null
     * @param allowFallback    false when the dex scan found ambiguity
     */
    public static int classify(@NonNull String methodName,
                               boolean isNoArgVoid,
                               @Nullable String resolvedSlot,
                               @Nullable String callerClassName,
                               @Nullable String tabImplClassName,
                               boolean allowFallback) {
        if (!isNoArgVoid) {
            return IGNORE;
        }
        if (resolvedSlot != null) {
            return resolvedSlot.equals(methodName) ? RELOAD : IGNORE;
        }
        if (allowFallback && callerClassName != null && callerClassName.equals(tabImplClassName)) {
            return RELOAD;
        }
        return IGNORE;
    }

    /** The interface's own {@code name()} slot when it has the no-arg void shape. */
    @Nullable
    private static Method declaredNoArgVoid(@NonNull Class<?> type, @NonNull String name) {
        try {
            Method method = type.getDeclaredMethod(name);
            return method.getParameterCount() == 0 && method.getReturnType() == void.class
                    ? method : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** JVM type descriptor of a loaded class, e.g. {@code Lorg/chromium/.../TabImpl;}. */
    @NonNull
    static String descriptor(@NonNull Class<?> cls) {
        return "L" + cls.getName().replace('.', '/') + ";";
    }
}
