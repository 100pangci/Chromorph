// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.os.Build;
import android.util.Log;

import org.cem.loader.capability.HostIdentity;
import org.cem.loader.compatibility.HostFingerprint;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Builds the complete {@link HostIdentity} of the running host install.
 *
 * <p>The identity is read from the same installed artifacts the process is
 * executing: the signer certificate, the base APK, every split APK and the
 * native library's GNU build id. A field that cannot be read is recorded as an
 * error, and the resulting identity is incomplete — it is never filled with a
 * placeholder and never treated as a match.
 *
 * <p>Cost: hashing the installed APKs is linear in their size (~230 MiB on a
 * modern Chrome). This must run on a background thread, never on the browser
 * UI thread.
 */
public final class HostIdentityFactory {

    private static final String TAG = "CEM";
    public static final int RESOLVER_VERSION = 3;

    private HostIdentityFactory() {}

    public static HostIdentity from(Context context, HostFingerprint fingerprint,
                                    HostInterfaceManifest manifest) {
        HostIdentity.Builder builder = HostIdentity.builder(
                fingerprint.packageName, fingerprint.versionName, fingerprint.versionCode)
                .processAbi(fingerprint.primaryAbi)
                .providerSchemaVersion(HostIdentity.SCHEMA_VERSION)
                .resolverVersion(RESOLVER_VERSION);

        String signer = signerDigest(context, fingerprint.packageName);
        if (signer == null) {
            builder.error("signer certificate unreadable");
        } else {
            builder.signer(signer);
        }

        if (manifest == null) {
            builder.error("host interface manifest unavailable");
        } else {
            if (!manifest.identityComplete()) {
                builder.error("interface manifest identity incomplete: "
                        + manifest.digestFailures);
            }
            if (manifest.buildId != null) {
                builder.nativeBuildId(manifest.buildId);
            } else {
                builder.error("native build id missing");
            }
        }

        try {
            Map<String, String> observed = new LinkedHashMap<>();
            PackageManager pm = context.getPackageManager();
            ApplicationInfo info = pm.getApplicationInfo(fingerprint.packageName, 0);
            if (info.sourceDir == null) {
                builder.error("base APK path unknown");
            } else {
                String digest = sha256(new File(info.sourceDir));
                if (digest == null) {
                    builder.error("base APK unhashable");
                } else {
                    builder.baseApk(digest);
                    observed.put(new File(info.sourceDir).getName(), digest);
                }
            }
            if (info.splitSourceDirs != null) {
                for (String split : info.splitSourceDirs) {
                    if (split == null) {
                        builder.error("missing split APK path");
                        continue;
                    }
                    File file = new File(split);
                    String digest = sha256(file);
                    if (digest == null) {
                        builder.error("split APK unhashable: " + file.getName());
                    } else {
                        if (observed.put(file.getName(), digest) != null) {
                            builder.error("ambiguous APK in host install");
                        }
                        builder.splitApk(file.getName(), digest);
                    }
                }
            }
            // A Play update or split install can race the DEX scan. Bind
            // the resolved methods only to the exact freshly observed set.
            if (manifest == null || !manifest.matches(fingerprint.packageName,
                    fingerprint.versionName, fingerprint.versionCode, fingerprint.primaryAbi,
                    observed, new HostInterfaceResolver(context).hostBuildId())) {
                builder.error("host changed during interface discovery");
            }
        } catch (Throwable t) {
            builder.error("ApplicationInfo unreadable: " + t.getClass().getSimpleName());
        }
        HostIdentity identity = builder.build();
        Log.i(TAG, "CEM host identity: " + identity);
        if (!identity.complete()) {
            Log.w(TAG, "CEM host identity is incomplete: " + identity.missingFields());
        }
        return identity;
    }

    /**
     * SHA-256 of the app's current signing certificate.
     *
     * <p>Uses {@code signingInfo.getApkContentsSigners()} for the actual APK
     * signer, not the rotation history: the rotation history includes past
     * certificates and would make two differently signed installs compare
     * equal for some fields.
     */
    public static String signerDigest(Context context, String packageName) {
        try {
            PackageManager pm = context.getPackageManager();
            PackageInfo info;
            Signature[] signers;
            if (Build.VERSION.SDK_INT >= 28) {
                info = pm.getPackageInfo(packageName,
                        PackageManager.GET_SIGNING_CERTIFICATES);
                SigningInfo signing = info.signingInfo;
                if (signing == null) {
                    return null;
                }
                signers = signing.getApkContentsSigners();
            } else {
                info = pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES);
                signers = info.signatures;
            }
            if (signers == null || signers.length != 1) {
                return null;
            }
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] cert = signers[0].toByteArray();
            return hex(digest.digest(cert));
        } catch (Throwable t) {
            Log.w(TAG, "CEM cannot read signer for " + packageName, t);
            return null;
        }
    }

    private static String sha256(File file) {
        if (file == null || !file.isFile()) {
            return null;
        }
        try (InputStream in = new FileInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[256 * 1024];
            int n;
            while ((n = in.read(buffer)) > 0) {
                digest.update(buffer, 0, n);
            }
            return hex(digest.digest());
        } catch (Throwable t) {
            Log.w(TAG, "CEM cannot hash " + file.getName(), t);
            return null;
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b & 0xFF));
        }
        return sb.toString();
    }
}
