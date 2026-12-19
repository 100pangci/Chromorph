// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.nativebridge;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/** Typed values shared by both the UI watch and the verified JNI capability probe. */
final class HostProbeValues {
    private HostProbeValues() {}

    /** Only WebContentsImpl's own @CalledByNative ()J accessor may supply the handle. */
    static long nativePointer(Object contents) {
        if (contents == null) return 0;
        try {
            Method getter = contents.getClass().getDeclaredMethod("getNativePointer");
            if (getter.getReturnType() != long.class || Modifier.isStatic(getter.getModifiers())) {
                return 0;
            }
            getter.setAccessible(true);
            return (Long) getter.invoke(contents);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return 0;
        }
    }

    /** An unavailable observation must never compare equal to false. */
    static Boolean javaValue(Object contents, boolean destroyed) {
        if (contents == null) return null;
        try {
            Method getter = contents.getClass().getMethod(destroyed ? "isDestroyed" : "isIncognito");
            if (getter.getReturnType() != boolean.class || Modifier.isStatic(getter.getModifiers())) {
                return null;
            }
            getter.setAccessible(true);
            return (Boolean) getter.invoke(contents);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    /**
     * cem_host_probe.cpp appends a function address and implementation details.
     * Emit only fixed strings. Both accepted stages must include a matching VM bit.
     */
    static String publicStatus(String raw) {
        if (raw != null) {
            for (String accepted : ACCEPTED) {
                if (raw.startsWith(accepted)) return accepted;
            }
        }
        return "ok=0;stage=unavailable;";
    }

    private static final String[] ACCEPTED = {
        "ok=1;stage=ok;value=0;vm=0;",
        "ok=1;stage=ok;value=1;vm=1;",
        "ok=1;stage=vm_only;value=0;vm=0;",
        "ok=1;stage=vm_only;value=1;vm=1;",
    };
}
