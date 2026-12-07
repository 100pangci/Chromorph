// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

import org.cem.loader.host.HostDex;

import java.io.File;
import java.util.List;

/**
 * Regression test for the runtime DEX parser.
 *
 * <p>This is what makes "resolve the mux switch from the installed bytecode"
 * testable without a device: it runs the exact class the module ships against
 * a real pulled APK and asserts facts already confirmed with dexdump.
 *
 * <p>Run by tests/run_tests.py; exit code 0 iff every assertion holds.
 */
public final class HostDexTest {

    /**
     * Measured switch maps for the checked-in builds, as
     * {@code (bare file name) -> "incognito=N,destroyed=M"}.
     *
     * <p>Every number was read with dexdump from these exact files. The entry
     * exists so the parser is asserted against ground truth, not against
     * itself: a parser change that starts returning a different number for the
     * same file fails here.
     */
    private static final java.util.Map<String, String> KNOWN = new java.util.HashMap<>();

    /**
     * Whole-APK J/N method counts, matching artifacts.lock's measured.jn_methods
     * (340 for official 158 base.apk, 337 for ChromePublic 159). The per-dex
     * count for split_chrome.apk is 313; the lock's 340 is over base.apk, so the
     * two numbers are only comparable per APK.
     */
    private static final java.util.Map<String, Integer> KNOWN_JN = new java.util.HashMap<>();

    static {
        KNOWN.put("split_chrome.apk", "incognito=133,destroyed=130");      // official 158
        KNOWN.put("ChromePublic_arm64.apk", "incognito=-1,destroyed=128");  // ChromePublic 159
        KNOWN_JN.put("base.apk", 340);              // official 158, per artifacts.lock
        KNOWN_JN.put("ChromePublic_arm64.apk", 337); // ChromePublic 159, per artifacts.lock
    }

    private static int failures;

    public static void main(String[] args) {
        if (args.length < 1) {
            System.err.println("usage: HostDexTest <apk...>");
            System.exit(2);
        }
        boolean sawCaller = false;
        java.util.Map<String, Boolean> profileAccessorSeen = new java.util.HashMap<>();
        java.util.Map<String, Boolean> profileInterfaceSeen = new java.util.HashMap<>();
        for (String arg : args) {
            File apk = new File(arg);
            if (!apk.isFile()) {
                System.err.println("[SKIP] missing " + arg);
                continue;
            }
            List<HostDex> dexes = HostDex.openAll(apk);
            if (dexes.isEmpty()) {
                fail(arg, "no readable classes*.dex in the archive");
                continue;
            }
            boolean apkHasProfile = false;
            // J/N methods are counted per APK, deduplicated across its dex
            // entries (ChromePublic 159 splits them over two). Counting per
            // dex would print 313 where the whole APK has 340 and read as a
            // contradiction of artifacts.lock.
            java.util.Set<String> apkJn = new java.util.HashSet<>();
            for (HostDex dex : dexes) {
                List<String[]> jn = dex.methodsOf("LJ/N;");
                for (String[] method : jn) {
                    apkJn.add(method[0] + " " + method[1]);
                }
                if (jn.isEmpty()) {
                    continue;
                }
                // The mux name must decode with its exact descriptor. The first
                // parser draft stripped the leading character of every string,
                // which silently turned LJ/N; into J/N; and made lookups empty.
                boolean sawZj = false;
                for (String[] method : jn) {
                    if (!"ZJ".equals(method[0])) {
                        continue;
                    }
                    sawZj = true;
                    expect(arg, "ZJ descriptor", "(IJ)Z", method[1]);
                }
                if (!sawZj) {
                    fail(arg, "J/N declares no ZJ mux (parser or build drift)");
                }

                // Zero-argument methods were silently dropped by the first
                // parser: proto_id.params_off is 0 for "no parameters", and the
                // draft read data[0] there (the dex magic), decoded a bogus
                // count and returned null -- so methodsOf() lost every such
                // method. Measured on Chrome 158: Profile.a()J (the
                // BrowserContextHandle accessor) and ProfileManager.b()Profile
                // (the regular-profile factory) were missing while their
                // signed siblings were listed. Both are prerequisites of the
                // install_unpacked acceptance path, so this is asserted here.
                //
                // The assertion is per APK, aggregated across its dexes: a
                // multidex APK (ChromePublic 159) splits Profile's methods over
                // two dex entries, so a single-dex check would be wrong.
                List<String[]> profiles = dex.methodsOf(
                        "Lorg/chromium/chrome/browser/profiles/Profile;");
                if (!profiles.isEmpty()) {
                    apkHasProfile = true;
                }
                for (String[] method : profiles) {
                    if (method[1] == null) {
                        fail(arg, "Profile." + method[0] + " has a null descriptor");
                    }
                    if ("()J".equals(method[1])) {
                        profileAccessorSeen.put(arg, true);
                    }
                }
                for (String iface : dex.interfacesOf(
                        "Lorg/chromium/chrome/browser/profiles/Profile;")) {
                    if ("Lorg/chromium/content_public/browser/BrowserContextHandle;"
                            .equals(iface)) {
                        profileInterfaceSeen.put(arg, true);
                    }
                }

                int incognito = dex.findMuxSwitch(
                        "Lorg/chromium/content/browser/webcontents/WebContentsImpl;",
                        "isIncognito", "ZJ");
                int destroyed = dex.findMuxSwitch(
                        "Lorg/chromium/content/browser/webcontents/WebContentsImpl;",
                        "isDestroyed", "ZJ");
                if (incognito >= 0 || destroyed >= 0) {
                    sawCaller = true;
                    // Values confirmed with dexdump on each build. They differ
                    // between builds -- official 158 has isIncognito=133,
                    // ChromePublic 159 has no isIncognito at all and
                    // isDestroyed=128 -- which is exactly why the resolver
                    // reads them from the installed dex instead of trusting a
                    // constant. --known applies the build-specific expectation.
                    String expectation = KNOWN.get(tag(arg));
                    if (expectation != null) {
                        String got = "incognito=" + incognito
                                + ",destroyed=" + destroyed;
                        expect(arg, "known switch map", expectation, got);
                    }
                    println("[" + tag(arg) + "] isIncognito=ZJ#" + incognito
                            + " isDestroyed=ZJ#" + destroyed
                            + " (" + apkJn.size() + " J/N methods)");
                }
            }
            Integer knownJn = KNOWN_JN.get(tag(arg));
            if (knownJn != null && !apkJn.isEmpty()) {
                expect(tag(arg), "J/N method count (artifacts.lock)",
                        String.valueOf(knownJn), String.valueOf(apkJn.size()));
            }
            if (apkHasProfile) {
                // Per-APK verdict, after every dex of this APK has been read.
                if (!profileAccessorSeen.containsKey(arg)) {
                    fail(arg, "Profile declares no ()J accessor across any dex; "
                            + "zero-argument methods are being dropped again");
                }
                if (!profileInterfaceSeen.containsKey(arg)) {
                    fail(arg, "Profile does not declare BrowserContextHandle "
                            + "in any dex; interfacesOf() is broken");
                }
            }
        }
        if (!sawCaller) {
            fail("all inputs", "no J/N caller dex found; nothing was actually "
                    + "verified (pass the split_chrome APK, not just base)");
        }
        if (failures > 0) {
            System.err.println(failures + " assertion(s) failed");
            System.exit(1);
        }
        System.out.println("OK");
    }

    private static String tag(String arg) {
        int slash = Math.max(arg.lastIndexOf('/'), arg.lastIndexOf('\\'));
        return slash < 0 ? arg : arg.substring(slash + 1);
    }

    private static void expect(String where, String what, String want, String got) {
        if (!want.equals(got)) {
            fail(where, what + ": expected " + want + ", got " + got);
        }
    }

    private static void fail(String where, String message) {
        failures++;
        System.err.println("[FAIL] " + where + ": " + message);
    }

    private static void println(String message) {
        System.out.println(message);
    }

    private HostDexTest() {}
}
