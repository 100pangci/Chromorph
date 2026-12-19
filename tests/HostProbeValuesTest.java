// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.nativebridge;

/** No host code or JNI is invoked by this test. */
public final class HostProbeValuesTest {
    private static final class Contents {
        long unrelated = 67;
        long current = 17;
        private long getNativePointer() { return current; }
        public boolean isIncognito() { return true; }
        public boolean isDestroyed() { return current == 0; }
    }

    private static final class Missing {
        long unrelated = 67;
    }

    private static final class Misleading {
        private static long getNativePointer() { throw new AssertionError("static getter"); }
        public static boolean isDestroyed() { throw new AssertionError("static boolean"); }
        public int isIncognito() { throw new AssertionError("wrong primitive"); }
    }

    private static final class Boxed {
        private Long getNativePointer() { return 17L; }
        public Boolean isDestroyed() { return Boolean.FALSE; }
    }

    private static final class Overload {
        private long getNativePointer(int unused) { return 17L; }
        public boolean isDestroyed(int unused) { return false; }
    }

    private static final class Unavailable {
        long unrelated = 67;
        private long getNativePointer() { throw new IllegalStateException(); }
        public boolean isDestroyed() { throw new IllegalStateException(); }
        public boolean isIncognito() { throw new IllegalStateException(); }
    }

    private static void check(boolean value, String reason) {
        if (!value) throw new AssertionError(reason);
    }

    public static void main(String[] args) {
        Contents live = new Contents();
        check(HostProbeValues.nativePointer(live) == 17, "exact instance getter");
        check(Boolean.FALSE.equals(HostProbeValues.javaValue(live, true)), "live state");
        check(Boolean.TRUE.equals(HostProbeValues.javaValue(live, false)), "incognito state");
        live.current = 0;
        check(HostProbeValues.nativePointer(live) == 0, "no stale value or unrelated field");
        check(Boolean.TRUE.equals(HostProbeValues.javaValue(live, true)), "lost state");
        for (Object unsupported : new Object[]{null, new Missing(), new Misleading(),
                new Boxed(), new Overload(), new Unavailable()}) {
            check(HostProbeValues.nativePointer(unsupported) == 0, "invalid handle accessor");
            check(HostProbeValues.javaValue(unsupported, true) == null, "unknown destroyed state");
            check(HostProbeValues.javaValue(unsupported, false) == null, "unknown incognito state");
        }
        String suffix = "fn=0xabcdef;detail=do not report;java=1;value=1";
        for (String stage : new String[]{"ok", "vm_only"}) {
            for (int bit = 0; bit < 2; bit++) {
                String status = "ok=1;stage=" + stage + ";value=" + bit + ";vm=" + bit + ";";
                check(status.equals(HostProbeValues.publicStatus(status + suffix)),
                        "only canonical status may be published");
            }
        }
        for (String raw : new String[]{null, "", "ok=0;stage=resolve;" + suffix,
                "ok=1;stage=ok;value=0;vm=1;", "ok=1;stage=ok;value=1;",
                "ok=1;stage=unknown;value=1;vm=1;" + suffix}) {
            check("ok=0;stage=unavailable;".equals(HostProbeValues.publicStatus(raw)),
                    "missing, inconsistent or unknown native result");
        }
        System.out.println("OK: verified host accessors and redacted JNI diagnostics");
    }
}
