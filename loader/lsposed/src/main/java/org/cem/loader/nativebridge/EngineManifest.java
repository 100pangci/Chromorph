// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.nativebridge;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.Properties;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * The trusted description of the engine artifact bundled with the module.
 *
 * <p>{@code NativeLoader.extractEngine} used to reuse a staged engine whenever
 * its file length matched the APK entry's. Length is not identity: a truncated
 * copy that happens to be the same length as a different build, a partially
 * overwritten file, or a file swapped by anything with write access to the
 * app's data directory all pass that check and then get {@code dlopen}'d. The
 * manifest closes that hole by pinning SHA-256, size, ABI and the compiled-in
 * build id; extraction verifies all four and replaces the staged file
 * atomically.
 *
 * <p>The manifest ships inside the module APK, so its integrity is exactly the
 * APK signature's integrity -- there is no second trust root to protect.
 *
 * <p>This class deliberately has no Android dependencies. It is exercised on
 * the JVM by {@code tests/EngineManifestTest.java}, which is the only way to
 * assert the tamper-detection path without a device.
 */
public final class EngineManifest {

    /** Asset path inside the module APK. */
    public static final String ASSET_PATH = "assets/engine/manifest.properties";

    /** Only schema 1 exists; an unknown schema is refused, not guessed. */
    public static final int SCHEMA = 1;

    public final int schema;
    public final String abi;
    public final String path;
    public final String sha256;
    public final long size;
    public final String buildId;
    public final String chromiumTag;

    private EngineManifest(int schema, String abi, String path, String sha256,
                           long size, String buildId, String chromiumTag) {
        this.schema = schema;
        this.abi = abi;
        this.path = path;
        this.sha256 = sha256;
        this.size = size;
        this.buildId = buildId;
        this.chromiumTag = chromiumTag;
    }

    /**
     * Parses and validates a manifest.
     *
     * @throws IllegalArgumentException when a required field is missing or
     *         malformed; callers must treat that as "no trusted engine"
     */
    public static EngineManifest parse(InputStream in) throws IOException {
        Properties props = new Properties();
        props.load(in);
        return fromProperties(props);
    }

    public static EngineManifest fromProperties(Properties props) {
        int schema = parseInt(props, "schema");
        if (schema != SCHEMA) {
            throw new IllegalArgumentException("unsupported manifest schema " + schema);
        }
        String abi = require(props, "abi");
        if (!isSupportedAbi(abi)) {
            throw new IllegalArgumentException("unsupported abi " + abi);
        }
        String path = require(props, "path");
        if (path.startsWith("/") || path.contains("..") || path.contains("\\")) {
            throw new IllegalArgumentException("manifest path must be a relative "
                    + "APK entry name: " + path);
        }
        // The basename becomes the staged file name, so it must be a plain
        // file name: an entry like "lib/" or "lib/." passes the check above but
        // would stage to an empty or "." name.
        String base = path.substring(path.lastIndexOf('/') + 1);
        if (base.isEmpty() || ".".equals(base) || base.indexOf(':') >= 0) {
            throw new IllegalArgumentException("manifest path has no usable file "
                    + "name: " + path);
        }
        String sha = require(props, "sha256").toLowerCase(Locale.ROOT);
        if (sha.length() != 64 || !isHex(sha)) {
            throw new IllegalArgumentException("sha256 is not 64 hex characters");
        }
        long size = parseLong(props, "size");
        if (size <= 0) {
            throw new IllegalArgumentException("size must be positive");
        }
        String buildId = require(props, "build_id");
        String chromium = require(props, "chromium");
        return new EngineManifest(schema, abi, path, sha, size, buildId, chromium);
    }

    /**
     * Reads the manifest out of an open module APK.
     *
     * @return the manifest, or null when the APK carries no manifest (which
     *         means no engine is bundled -- not an error by itself)
     * @throws IOException when the entry exists but cannot be read
     * @throws IllegalArgumentException when it exists but is malformed; a
     *         malformed manifest must never degrade into "no engine"
     */
    public static EngineManifest loadFromApk(ZipFile apk) throws IOException {
        ZipEntry entry = apk.getEntry(ASSET_PATH);
        if (entry == null) {
            return null;
        }
        try (InputStream in = apk.getInputStream(entry)) {
            return parse(in);
        }
    }

    /** True when the file on disk is exactly the artifact this manifest pins. */
    public boolean matches(File file) throws IOException {
        if (!file.isFile() || file.length() != size) {
            return false;
        }
        return sha256.equals(sha256Of(file));
    }

    /** Computes the lowercase hex SHA-256 of a file. */
    public static String sha256Of(File file) throws IOException {
        MessageDigest digest = newSha256();
        byte[] buf = new byte[256 * 1024];
        try (InputStream in = new FileInputStream(file)) {
            int n;
            while ((n = in.read(buf)) > 0) {
                digest.update(buf, 0, n);
            }
        }
        return hex(digest.digest());
    }

    /** Extracts a zip entry into memory, refusing anything larger than the manifest size. */
    public static byte[] readEntryBounded(ZipFile apk, String entryName, long limit)
            throws IOException {
        ZipEntry entry = apk.getEntry(entryName);
        if (entry == null) {
            throw new IOException(entryName + " is not packaged in " + apk.getName());
        }
        long declared = entry.getSize();
        if (declared > limit) {
            throw new IOException(entryName + " declares " + declared
                    + " bytes, above the manifest limit " + limit);
        }
        try (InputStream in = apk.getInputStream(entry)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(
                    declared > 0 ? (int) Math.min(declared, Integer.MAX_VALUE) : 64 * 1024);
            byte[] buf = new byte[256 * 1024];
            long total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > limit) {
                    throw new IOException(entryName + " is larger than the manifest "
                            + "size " + limit + "; refusing to read further");
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    public static boolean isSupportedAbi(String abi) {
        return "arm64-v8a".equals(abi) || "armeabi-v7a".equals(abi)
                || "x86_64".equals(abi) || "x86".equals(abi);
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            // Every Android release and every JDK ships SHA-256; if this ever
            // throws, refusing to load an unverified engine is the only safe
            // response.
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static boolean isHex(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static String require(Properties props, String key) {
        String value = props.getProperty(key);
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException("manifest is missing " + key);
        }
        return value.trim();
    }

    private static int parseInt(Properties props, String key) {
        try {
            return Integer.parseInt(require(props, key));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("manifest " + key + " is not an integer");
        }
    }

    private static long parseLong(Properties props, String key) {
        try {
            return Long.parseLong(require(props, key));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("manifest " + key + " is not an integer");
        }
    }

    /** Renders the manifest in the properties format the generator writes. */
    public String toPropertiesText() {
        StringBuilder sb = new StringBuilder();
        sb.append("# Generated by tools/build/gen_engine_manifest.py. Do not edit.\n");
        sb.append("schema=").append(schema).append('\n');
        sb.append("abi=").append(abi).append('\n');
        sb.append("path=").append(path).append('\n');
        sb.append("sha256=").append(sha256).append('\n');
        sb.append("size=").append(size).append('\n');
        sb.append("build_id=").append(buildId).append('\n');
        sb.append("chromium=").append(chromiumTag).append('\n');
        return sb.toString();
    }

    public static EngineManifest create(String abi, String path, String sha256, long size,
                                        String buildId, String chromiumTag) {
        return new EngineManifest(SCHEMA, abi, path, sha256.toLowerCase(Locale.ROOT),
                size, buildId, chromiumTag);
    }

    @Override
    public String toString() {
        return "EngineManifest{abi=" + abi + ", path=" + path + ", size=" + size
                + ", build_id=" + buildId + ", chromium=" + chromiumTag + "}";
    }

    // Kept for callers that read a manifest from raw bytes (tests, tooling).
    public static EngineManifest parse(byte[] bytes) throws IOException {
        return parse(new java.io.ByteArrayInputStream(bytes));
    }

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    static String utf8(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
