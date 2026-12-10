// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.engine;

import android.util.Log;

import java.io.InputStream;
import java.util.Properties;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * The module's pin for the independent engine host app.
 *
 * <p>Read from {@code assets/engine/host.properties} inside the signed module
 * APK. It names the engine host package, the Binder action, the signer digest
 * the client will accept, the engine build id the session must match, and the
 * IPC protocol version. The loader refuses to connect when this asset is
 * absent or malformed: there is no "guess the engine" path.
 *
 * <p>Pin fields:
 *
 * <pre>
 *   package=org.cem.engine
 *   action=org.cem.engine.IPC
 *   signer_sha256=&lt;64 hex&gt;
 *   engine_build_id=&lt;hex&gt;
 *   protocol_version=1
 * </pre>
 */
public final class EngineHostConfig {

    public static final String ASSET_PATH = "assets/engine/host.properties";

    public final String packageName;
    public final String action;
    public final String signerSha256;
    public final String engineBuildId;
    public final int protocolVersion;

    private EngineHostConfig(String packageName, String action, String signerSha256,
                             String engineBuildId, int protocolVersion) {
        this.packageName = packageName;
        this.action = action;
        this.signerSha256 = signerSha256;
        this.engineBuildId = engineBuildId;
        this.protocolVersion = protocolVersion;
    }

    /** Reads the pin from the module APK, or returns null when it is absent. */
    public static EngineHostConfig load(String moduleApkPath) {
        if (moduleApkPath == null || moduleApkPath.isEmpty()) {
            return null;
        }
        try (ZipFile apk = new ZipFile(moduleApkPath)) {
            ZipEntry entry = apk.getEntry(ASSET_PATH);
            if (entry == null) {
                return null;
            }
            try (InputStream in = apk.getInputStream(entry)) {
                return parse(in);
            }
        } catch (IllegalArgumentException e) {
            Log.e("CEM", "CEM engine host pin is malformed: " + e.getMessage());
            return null;
        } catch (Exception e) {
            Log.w("CEM", "CEM engine host pin unreadable: " + e);
            return null;
        }
    }

    public static EngineHostConfig parse(InputStream in) throws java.io.IOException {
        Properties props = new Properties();
        props.load(in);
        String pkg = require(props, "package");
        String action = require(props, "action");
        String signer = require(props, "signer_sha256").toLowerCase(java.util.Locale.ROOT);
        String buildId = require(props, "engine_build_id");
        int protocol = Integer.parseInt(require(props, "protocol_version"));
        if (protocol <= 0) {
            throw new IllegalArgumentException("protocol_version must be positive");
        }
        if (signer.length() != 64) {
            throw new IllegalArgumentException("signer_sha256 must be 64 hex characters");
        }
        return new EngineHostConfig(pkg, action, signer, buildId, protocol);
    }

    private static String require(Properties props, String key) {
        String value = props.getProperty(key);
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException("missing " + key);
        }
        return value.trim();
    }

    @Override
    public String toString() {
        return "EngineHostConfig{" + packageName + ", action=" + action
                + ", engine=" + engineBuildId + ", protocol=" + protocolVersion + "}";
    }
}