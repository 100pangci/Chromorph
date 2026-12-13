// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.Build;
import android.util.Log;

import org.cem.loader.annotations.NonNull;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * The host's own dex-bearing files, read through the package manager.
 *
 * <p>Every structural resolver needs the same list: the base APK plus the
 * split APKs Chrome installs. The paths are host-owned values; the loader
 * never constructs one. {@link HostInterfaceResolver} uses this list for the
 * JNI Zero mux scan, and the native-page graft uses it once to resolve the
 * obfuscated {@code NativePage.reload()} slot (see
 * {@link NativePageSemantics}).
 */
public final class HostDexSource {

    private static final String TAG = "CEM";

    private HostDexSource() {}

    /**
     * Every dex-bearing file the host installed: base APK plus split APKs.
     *
     * <p>{@code ApplicationInfo.sourceDir} is the base; {@code splitSourceDirs}
     * covers the rest. Both are read through the package manager for the
     * context's package, so this only addresses the official host when the
     * context is a host-owned one (an Activity/Tab context inside Chrome).
     */
    @NonNull
    public static List<File> hostApkFiles(@NonNull Context context) {
        List<File> files = new ArrayList<>();
        try {
            ApplicationInfo info = context.getPackageManager().getApplicationInfo(
                    context.getPackageName(), 0);
            if (info.sourceDir != null) {
                files.add(new File(info.sourceDir));
            }
            if (Build.VERSION.SDK_INT >= 21 && info.splitSourceDirs != null) {
                for (String split : info.splitSourceDirs) {
                    if (split != null) {
                        files.add(new File(split));
                    }
                }
            }
        } catch (Throwable t) {
            Log.d(TAG, "CEM host dex files unavailable: " + t);
        }
        return files;
    }

    /**
     * Reads every host dex once and resolves the NativePage refresh slot.
     * Blocking; callers run this on a background executor.
     */
    @NonNull
    public static NativePageSemantics.Resolution resolveNativePageSemantics(
            @NonNull Context hostContext, @NonNull Class<?> nativePageClass,
            @NonNull Class<?> tabImplClass) {
        List<File> apks = hostApkFiles(hostContext);
        List<HostDex> dexes = new ArrayList<>();
        for (File apk : apks) {
            dexes.addAll(HostDex.openAll(apk));
        }
        if (dexes.isEmpty()) {
            return NativePageSemantics.unresolved(
                    "host dex files unreadable; refresh stays on the caller identity");
        }
        return NativePageSemantics.resolve(dexes, nativePageClass, tabImplClass);
    }
}
