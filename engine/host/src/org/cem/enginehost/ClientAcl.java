// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.enginehost;

import android.content.Context;
import android.util.Log;

import java.io.InputStream;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

/**
 * The engine host's caller allowlist.
 *
 * <p>Format, generated at build time from {@code --allow-host
 * package=sha256} arguments into {@code assets/engine-host/acl.properties}:
 *
 * <pre>
 *   acl=1
 *   allow.1.package=com.android.chrome
 *   allow.1.signer_sha256=f0fd...
 * </pre>
 *
 * <p>Absent, malformed or empty means every caller is denied. This is the
 * actual authorization input: the service has no manifest permission, because
 * the injected module runs under the browser's UID.
 */
final class ClientAcl {

    private static final String TAG = "CEMEngine";

    private final Map<String, String> signerByPackage;

    private ClientAcl(Map<String, String> signerByPackage) {
        this.signerByPackage = signerByPackage;
    }

    static ClientAcl empty() {
        return new ClientAcl(Collections.<String, String>emptyMap());
    }

    static ClientAcl load(Context context) {
        try (InputStream in = context.getAssets()
                .open(EngineHostInfo.ACL_ASSET)) {
            Properties props = new Properties();
            props.load(in);
            if (!"1".equals(props.getProperty("acl"))) {
                Log.w(TAG, "CEM engine host ACL has an unknown schema; denying all");
                return empty();
            }
            Map<String, String> map = new LinkedHashMap<>();
            for (String key : props.stringPropertyNames()) {
                if (!key.startsWith("allow.") || !key.endsWith(".package")) {
                    continue;
                }
                String index = key.substring("allow.".length(),
                        key.length() - ".package".length());
                String pkg = props.getProperty(key, "").trim();
                String digest = props.getProperty(
                        "allow." + index + ".signer_sha256", "").trim()
                        .toLowerCase(java.util.Locale.ROOT);
                if (pkg.isEmpty() || !digest.matches("[0-9a-f]{64}")) {
                    Log.w(TAG, "CEM engine host ACL entry " + index + " is malformed; "
                            + "denying all");
                    return empty();
                }
                map.put(pkg, digest);
            }
            if (map.isEmpty()) {
                Log.w(TAG, "CEM engine host ACL allows no caller");
            }
            return new ClientAcl(map);
        } catch (Exception e) {
            Log.w(TAG, "CEM engine host has no readable ACL; denying all callers: " + e);
            return empty();
        }
    }

    boolean lists(String packageName) {
        return signerByPackage.containsKey(packageName);
    }

    boolean allows(String packageName, byte[] certificateDer) {
        String expected = signerByPackage.get(packageName);
        if (expected == null || certificateDer == null) {
            return false;
        }
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            byte[] digest = sha.digest(certificateDer);
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return expected.equals(hex.toString());
        } catch (Exception e) {
            return false;
        }
    }

    /** Visible for tests: parse an ACL from properties text. */
    static ClientAcl parse(String text) throws java.io.IOException {
        Properties props = new Properties();
        props.load(new java.io.StringReader(text));
        if (!"1".equals(props.getProperty("acl"))) {
            return empty();
        }
        Map<String, String> map = new LinkedHashMap<>();
        for (String key : props.stringPropertyNames()) {
            if (key.startsWith("allow.") && key.endsWith(".package")) {
                String index = key.substring("allow.".length(),
                        key.length() - ".package".length());
                String pkg = props.getProperty(key, "").trim();
                String digest = props.getProperty(
                        "allow." + index + ".signer_sha256", "").trim()
                        .toLowerCase(java.util.Locale.ROOT);
                if (pkg.isEmpty() || !digest.matches("[0-9a-f]{64}")) {
                    // Same fail-closed rule as load(): one malformed entry
                    // invalidates the whole ACL rather than partially
                    // authorizing a configuration the operator did not mean.
                    return empty();
                }
                map.put(pkg, digest);
            }
        }
        return new ClientAcl(map);
    }
}