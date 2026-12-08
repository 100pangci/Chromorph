// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.nativebridge;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Properties;

/**
 * Regression test for the engine manifest.
 *
 * <p>{@link EngineManifest} is the only thing standing between a tampered
 * {@code libcem_engine.so} in the app's data directory and a {@code dlopen}.
 * It has no Android dependencies, so every branch can be exercised here on the
 * JVM -- including the ones that only fire on a hostile or corrupt module.
 *
 * <p>Run by tests/run_tests.py; exit code 0 iff every assertion holds.
 */
public final class EngineManifestTest {

    private static int failures;

    public static void main(String[] args) throws Exception {
        checkRoundTrip();
        checkTamperDetection();
        checkRejectsBadFields();
        checkPathValidation();
        checkUnknownSchema();
        if (failures > 0) {
            System.err.println(failures + " assertion(s) failed");
            System.exit(1);
        }
        System.out.println("OK");
    }

    private static EngineManifest sample(String sha, long size, String path) {
        return EngineManifest.create("arm64-v8a", path, sha, size,
                "fa13198b7e63e04f", "159.0.8154.58");
    }

    private static void checkRoundTrip() throws Exception {
        File tmp = File.createTempFile("cem-manifest", ".so");
        try {
            byte[] payload = new byte[4096];
            for (int i = 0; i < payload.length; i++) {
                payload[i] = (byte) (i * 31 + 7);
            }
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(payload);
            }
            String sha = EngineManifest.sha256Of(tmp);
            EngineManifest manifest = sample(sha, payload.length,
                    "lib/arm64-v8a/libcem_engine.so");
            if (!manifest.matches(tmp)) {
                fail("round trip", "a file matching its own digest was rejected");
            }
            Properties reparsed = new Properties();
            reparsed.load(new java.io.ByteArrayInputStream(
                    manifest.toPropertiesText().getBytes(StandardCharsets.UTF_8)));
            EngineManifest again = EngineManifest.fromProperties(reparsed);
            if (!again.sha256.equals(sha) || again.size != payload.length
                    || !again.buildId.equals(manifest.buildId)
                    || !again.chromiumTag.equals(manifest.chromiumTag)) {
                fail("round trip", "toPropertiesText/fromProperties lost fields");
            } else {
                println("[ok] round trip preserves every pinned field");
            }
        } finally {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    private static void checkTamperDetection() throws Exception {
        File tmp = File.createTempFile("cem-tamper", ".so");
        try {
            byte[] original = new byte[8192];
            for (int i = 0; i < original.length; i++) {
                original[i] = (byte) (i * 13);
            }
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(original);
            }
            String sha = EngineManifest.sha256Of(tmp);
            EngineManifest manifest = sample(sha, original.length, "lib/arm64/libcem_engine.so");
            if (!manifest.matches(tmp)) {
                fail("tamper", "the pristine file did not match");
            }
            // Flip one bit deep in the middle: same length, different bytes.
            // This is exactly what a length-only check would have accepted.
            try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(tmp, "rw")) {
                raf.seek(original.length / 2);
                int b = raf.read();
                raf.seek(original.length / 2);
                raf.write(b ^ 0x40);
            }
            if (manifest.matches(tmp)) {
                fail("tamper", "a same-length, one-bit change was accepted");
            } else {
                println("[ok] tamper: a same-length one-bit change is rejected");
            }
            // Truncation must also fail, both on length and on digest.
            try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(tmp, "rw")) {
                raf.setLength(original.length - 1);
            }
            if (manifest.matches(tmp)) {
                fail("tamper", "a truncated file was accepted");
            } else {
                println("[ok] tamper: truncation is rejected");
            }
        } finally {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    private static void checkRejectsBadFields() {
        expectInvalid("bad schema", () -> {
            Properties p = baseProps();
            p.setProperty("schema", "2");
            EngineManifest.fromProperties(p);
        });
        expectInvalid("non-hex sha", () -> {
            Properties p = baseProps();
            p.setProperty("sha256", "z".repeat(64));
            EngineManifest.fromProperties(p);
        });
        expectInvalid("short sha", () -> {
            Properties p = baseProps();
            p.setProperty("sha256", "abc");
            EngineManifest.fromProperties(p);
        });
        expectInvalid("zero size", () -> {
            Properties p = baseProps();
            p.setProperty("size", "0");
            EngineManifest.fromProperties(p);
        });
        expectInvalid("negative size", () -> {
            Properties p = baseProps();
            p.setProperty("size", "-1");
            EngineManifest.fromProperties(p);
        });
        expectInvalid("unknown abi", () -> {
            Properties p = baseProps();
            p.setProperty("abi", "mips");
            EngineManifest.fromProperties(p);
        });
        expectInvalid("missing build id", () -> {
            Properties p = baseProps();
            p.remove("build_id");
            EngineManifest.fromProperties(p);
        });
        expectInvalid("missing chromium tag", () -> {
            Properties p = baseProps();
            p.remove("chromium");
            EngineManifest.fromProperties(p);
        });
    }

    private static void checkPathValidation() {
        expectInvalid("absolute path", () -> EngineManifest.fromProperties(
                pathProps("/data/local/tmp/libcem_engine.so")));
        expectInvalid("traversal", () -> EngineManifest.fromProperties(
                pathProps("lib/../../x.so")));
        expectInvalid("backslash", () -> EngineManifest.fromProperties(
                pathProps("lib\\\\x.so")));
        expectInvalid("empty basename", () -> EngineManifest.fromProperties(
                pathProps("lib/arm64/")));
        expectInvalid("dot basename", () -> EngineManifest.fromProperties(
                pathProps("lib/.")));
        expectInvalid("colon in basename", () -> EngineManifest.fromProperties(
                pathProps("lib/a:b.so")));
        if (failures == 0) {
            println("[ok] path validation rejects absolute, traversal and unusable names");
        }
    }

    private static void checkUnknownSchema() {
        Properties p = baseProps();
        p.setProperty("schema", "99");
        try {
            EngineManifest.fromProperties(p);
            fail("schema", "an unknown schema was accepted");
        } catch (IllegalArgumentException expected) {
            println("[ok] schema: unknown version refused, not guessed");
        }
    }

    private static Properties baseProps() {
        Properties p = new Properties();
        p.setProperty("schema", "1");
        p.setProperty("abi", "arm64-v8a");
        p.setProperty("path", "lib/arm64-v8a/libcem_engine.so");
        p.setProperty("sha256", "0".repeat(64));
        p.setProperty("size", "12345");
        p.setProperty("build_id", "fa13198b7e63e04f");
        p.setProperty("chromium", "159.0.8154.58");
        return p;
    }

    private static Properties pathProps(String path) {
        Properties p = baseProps();
        p.setProperty("path", path);
        return p;
    }

    private static void expectInvalid(String what, Runnable body) {
        try {
            body.run();
            fail(what, "was accepted but should have been refused");
        } catch (IllegalArgumentException expected) {
            println("[ok] " + what + " refused");
        }
    }

    private static void fail(String where, String message) {
        failures++;
        System.err.println("[FAIL] " + where + ": " + message);
    }

    private static void println(String message) {
        System.out.println(message);
    }

    private EngineManifestTest() {}
}
