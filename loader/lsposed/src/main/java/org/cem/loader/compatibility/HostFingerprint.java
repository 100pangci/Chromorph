// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.compatibility;

import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.content.Context;

import org.cem.loader.host.ProcessAbi;

import org.cem.loader.annotations.NonNull;

import java.util.Locale;

/**
 * Immutable description of the host app CEM is running inside.
 *
 * <p>Used for adapter selection and cached in the module's private storage so repeated launches do
 * not re-run package queries. The cache is invalidated whenever any field changes.
 */
public final class HostFingerprint {

    @NonNull public final String packageName;
    @NonNull public final String versionName;
    public final long versionCode;
    @NonNull public final String primaryAbi;
    @NonNull public final String chromiumTag;

    public HostFingerprint(
            @NonNull String packageName,
            @NonNull String versionName,
            long versionCode,
            @NonNull String primaryAbi,
            @NonNull String chromiumTag) {
        this.packageName = packageName;
        this.versionName = versionName;
        this.versionCode = versionCode;
        this.primaryAbi = primaryAbi;
        this.chromiumTag = chromiumTag;
    }

    /**
     * Builds a fingerprint from the live host process.
     *
     * <p>The ABI comes from {@link ProcessAbi}, i.e. the ABI this process was
     * actually started with. The device's preferred ABI is not used: a 32-bit
     * host process on a 64-bit device would otherwise be recorded as 64-bit
     * and every engine artifact would be accepted for the wrong process.
     */
    @NonNull
    public static HostFingerprint from(Context context, String packageName) throws Exception {
        PackageManager pm = context.getPackageManager();
        PackageInfo info = pm.getPackageInfo(packageName, 0);
        String versionName = info.versionName == null ? "unknown" : info.versionName;
        long versionCode =
                Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
        String abi = ProcessAbi.resolve(context);
        // Chrome's versionName equals the Chromium tag for stable builds
        // (e.g. "159.0.8154.58"). Beta/dev builds carry the same scheme.
        String tag = versionName;
        return new HostFingerprint(packageName, versionName, versionCode, abi, tag);
    }

    /** Stable key for on-disk caches. */
    @NonNull
    public String cacheKey() {
        return String.format(
                Locale.US, "%s|%s|%d|%s", packageName, versionName, versionCode, primaryAbi);
    }

    @Override
    @NonNull
    public String toString() {
        return "HostFingerprint{"
                + packageName
                + ", "
                + versionName
                + " ("
                + versionCode
                + "), "
                + primaryAbi
                + ", chromium="
                + chromiumTag
                + "}";
    }
}
