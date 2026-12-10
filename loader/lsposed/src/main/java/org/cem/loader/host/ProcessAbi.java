// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

import android.content.Context;
import android.os.Build;
import android.os.Process;

import org.cem.loader.annotations.NonNull;

/**
 * Resolves the ABI the host process actually runs.
 *
 * <p>{@code Build.SUPPORTED_ABIS[0]} describes the device's preferred ABI, not
 * the ABI selected for this application. On a 64-bit device an app that ships
 * only 32-bit libraries runs as 32-bit, and installing a 64-bit engine into
 * that process fails at dlopen. The package manager's
 * {@code ApplicationInfo.primaryCpuAbi} is the platform's answer for the
 * running install; the fallback uses {@link Process#is64Bit()} and the matching
 * supported-ABI list, never the first entry of the combined list.
 */
public final class ProcessAbi {

    private ProcessAbi() {}

    @NonNull
    public static String resolve(@NonNull Context context) {
        // ApplicationInfo.primaryCpuAbi is a hidden system-API field and is
        // absent from the public android.jar the module compiles against.
        // Process.is64Bit() is the public answer to the question actually
        // asked: which ABI can this process load? Select from the matching
        // supported-ABI list instead of Build.SUPPORTED_ABIS[0], which is the
        // device preference and can name an ABI this 32-bit process cannot run.
        boolean is64 = Process.is64Bit();
        String[] abis = is64 ? Build.SUPPORTED_64_BIT_ABIS : Build.SUPPORTED_32_BIT_ABIS;
        if (abis != null && abis.length > 0 && abis[0] != null && !abis[0].isEmpty()) {
            return abis[0];
        }
        return "unknown";
    }

    /** True when the resolved ABI names a 64-bit process. */
    public static boolean is64Bit(@NonNull String abi) {
        return abi.contains("64");
    }
}