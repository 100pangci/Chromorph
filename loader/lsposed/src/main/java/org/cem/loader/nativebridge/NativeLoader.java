// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.nativebridge;

import android.content.Context;
import android.util.Log;

import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;

import org.cem.loader.compatibility.HostAdapter;
import org.cem.loader.compatibility.HostFingerprint;
import org.cem.loader.host.HostCapabilityReport;

import java.io.File;
import java.util.HashMap;
import java.util.Map;

/**
 * Loads the CEM native loader library and calls into it.
 *
 * <p>The JNI methods here are implemented by {@code loader/native/cem_loader_jni.cpp}. The Java
 * class name and package ({@code org.cem.loader.NativeLoader}) must match the JNI symbol names
 * exactly; {@code tools/build/verify_jni.py} checks that.
 *
 * <p>Loading is guarded: the module never attempts to load the loader when the adapter reports no
 * engine path, because that means no compatible engine exists for the host build.
 */
public final class NativeLoader {

    private static final String TAG = "CEM";
    private static final String LOADER_LIB = "cem_loader";

    private static boolean sLoaded;
    private static String sLastReport = "not attempted";
    private static volatile String sModuleApkPath;

    private NativeLoader() {}

    /**
     * Records the module APK path reported by the module's own zygote hook. The
     * engine library is extracted from this APK at load time, so it must be set
     * before {@link #load} runs.
     */
    public static void setModuleApkPath(@Nullable String path) {
        // Never accept the host's own APK as the module path. In an LSPosed host
        // process the two are different files; pointing the extractor at the
        // host would find no libcem_loader.so and, worse, would make a later
        // fix depend on which value won the race.
        if (path == null || path.isEmpty()) {
            return;
        }
        if (path.endsWith("com.android.chrome/base.apk")
                || path.contains("/com.android.chrome-")) {
            Log.w(TAG, "CEM ignoring host APK as module path: " + path);
            return;
        }
        sModuleApkPath = path;
    }

    /**
     * The module APK path as recorded from {@code startupParam.modulePath}.
     *
     * @return the path, or null when the module has not recorded one yet
     */
    @Nullable
    public static String moduleApkPath() {
        return resolveModuleApkPath();
    }

    /** The primary ABI for this device, matching what the module APK ships. */
    @NonNull
    public static String primaryAbi() {
        return preferredAbi();
    }

    /** Returns true when the native loader is available in this process. */
    public static synchronized boolean ensureLoaded(@NonNull Context context) {
        if (sLoaded) {
            return true;
        }
        try {
            // System.loadLibrary searches the *host's* nativeLibraryDir, which
            // contains libchrome.so and friends, never the module's .so. Inside
            // an LSPosed process this module is not the APK that owns the
            // process, so loadLibrary("cem_loader") would always fail with
            // UnsatisfiedLinkError even though the library is packaged. Extract
            // the module's own .so and load it by absolute path.
            String path = extractLoaderLibrary(context);
            System.load(path);
            sLoaded = true;
            Log.i(TAG, "CEM native loader loaded from " + path);
            return true;
        } catch (UnsatisfiedLinkError e) {
            // No lib/ entry for this ABI, or the symbol map is wrong.
            Log.e(TAG, "CEM native loader unavailable: " + e.getMessage());
            return false;
        } catch (SecurityException e) {
            // The host (or the sandbox) forbade loading the library. Must not
            // escape into the host's Application.onCreate.
            Log.e(TAG, "CEM native loader blocked: " + e.getMessage());
            return false;
        } catch (Throwable t) {
            Log.e(TAG, "CEM native loader failed to load", t);
            return false;
        }
    }

    /**
     * Copies {@code lib/<abi>/libcem_loader.so} out of the module APK and returns
     * its absolute path.
     *
     * <p>Unlike the engine, the loader library ships compressed in the APK
     * regardless of {@code android:extractNativeLibs}, and there is no
     * module-managed nativeLibraryDir accessible from the host process.
     * Extraction also lets an updated module replace a stale copy: the file is
     * rewritten on every module version change.
     */
    @NonNull
    private static String extractLoaderLibrary(@NonNull Context context) throws Exception {
        String apkPath = resolveModuleApkPath();
        if (apkPath == null) {
            // Last resort: if the library happens to be available under the
            // loader's own search path (e.g. a standalone test harness), let the
            // platform resolve it.
            System.loadLibrary(LOADER_LIB);
            return LOADER_LIB;
        }
        String abi = preferredAbi();
        String entryName = "lib/" + abi + "/libcem_loader.so";
        File out = new File(context.getFilesDir(), "cem/native/libcem_loader-" + abi + ".so");
        File outDir = out.getParentFile();
        if (outDir != null) {
            //noinspection ResultOfMethodCallIgnored
            outDir.mkdirs();
        }
        java.util.zip.ZipFile apk = new java.util.zip.ZipFile(apkPath);
        try {
            java.util.zip.ZipEntry entry = apk.getEntry(entryName);
            if (entry == null) {
                throw new java.io.FileNotFoundException(entryName + " is not packaged in " + apkPath);
            }
            try (java.io.InputStream in = apk.getInputStream(entry);
                 java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    fos.write(buf, 0, n);
                }
            }
            //noinspection ResultOfMethodCallIgnored
            out.setReadable(true, true);
            return out.getAbsolutePath();
        } finally {
            apk.close();
        }
    }

    @NonNull
    private static String preferredAbi() {
        for (String abi : android.os.Build.SUPPORTED_ABIS) {
            if ("arm64-v8a".equals(abi) || "armeabi-v7a".equals(abi)
                    || "x86_64".equals(abi) || "x86".equals(abi)) {
                return abi;
            }
        }
        return "arm64-v8a";
    }

    @Nullable
    private static String resolveModuleApkPath() {
        String apkPath = sModuleApkPath;
        if (apkPath != null) {
            return apkPath;
        }
        try {
            apkPath = NativeLoader.class.getProtectionDomain()
                    .getCodeSource().getLocation().getPath();
            if (apkPath != null && apkPath.startsWith("file:")) {
                apkPath = apkPath.substring("file:".length());
            }
        } catch (Throwable ignored) {
            apkPath = null;
        }
        return apkPath;
    }

    /**
     * Probes the host from native code, resolving symbols the engine will need.
     */
    @Nullable
    public static String probeHost(@NonNull Context context, @NonNull HostFingerprint fingerprint) {
        if (!ensureLoaded(context)) {
            return null;
        }
        try {
            String report = nativeProbeHost(
                    fingerprint.packageName, fingerprint.versionName, fingerprint.versionCode);
            Log.i(TAG, "CEM native probe: " + report);
            return report;
        } catch (Throwable t) {
            Log.e(TAG, "CEM native probe failed", t);
            return null;
        }
    }

    /**
     * Attempts to initialise the engine.
     *
     * <p>Refuses when the adapter has no engine path: that is the signal that no engine artifact
     * exists for this host build.
     */
    public static boolean load(@NonNull Context context,
                               @NonNull HostAdapter adapter,
                               @NonNull HostFingerprint fingerprint,
                               @NonNull HostCapabilityReport report) {
        String enginePath = adapter.engineLibraryPath();
        if (enginePath == null) {
            report.addGap("engine",
                    "adapter " + adapter.id() + " has no engine artifact for this host");
            Log.w(TAG, "CEM: no engine artifact for " + adapter.id());
            return false;
        }
        if (!ensureLoaded(context)) {
            report.addGap("native_loader", "libcem_loader.so failed to load");
            return false;
        }

        File dataDir = new File(context.getFilesDir(), "cem");
        File resourceDir = new File(context.getFilesDir(), "cem/resources");
        //noinspection ResultOfMethodCallIgnored
        dataDir.mkdirs();
        //noinspection ResultOfMethodCallIgnored
        resourceDir.mkdirs();

        // The adapter returns a path inside the module APK. dlopen cannot open
        // an asset, so extract it to private storage first and pass the absolute
        // path down. The extraction is keyed by the engine build id embedded in
        // the filename, so a module update replaces the stale copy.
        String absoluteEnginePath;
        try {
            absoluteEnginePath = extractEngine(context, enginePath, dataDir);
        } catch (Throwable t) {
            report.addGap("engine_extract", "cannot stage engine: " + t);
            Log.e(TAG, "CEM: cannot stage engine " + enginePath, t);
            return false;
        }

        try {
            String result = nativeInitialize(
                    fingerprint.packageName,
                    fingerprint.versionName,
                    fingerprint.versionCode,
                    fingerprint.chromiumTag,
                    absoluteEnginePath,
                    dataDir.getAbsolutePath(),
                    resourceDir.getAbsolutePath());
            sLastReport = result;
            Log.i(TAG, "CEM engine init: " + result);
            Map<String, String> parsed = parseReport(result);
            if ("0".equals(parsed.get("status"))) {
                return true;
            }
            report.addGap("engine_init", result);
            return false;
        } catch (Throwable t) {
            Log.e(TAG, "CEM engine init threw", t);
            report.addGap("engine_init", t.toString());
            return false;
        }
    }

    /**
     * Copies an engine shared object out of the module APK into private storage
     * and returns its absolute path.
     *
     * <p>{@code enginePath} is interpreted relative to the module APK root, e.g.
     * {@code lib/arm64-v8a/libcem_engine.so}. If the path is already absolute
     * and exists (useful for local testing), it is returned unchanged.
     *
     * <p>The copy is written to {@code <name>.tmp} and renamed into place, so a
     * process death mid-copy cannot leave a truncated library at the path the
     * next dlopen will use. A same-size existing copy is reused.
     */
    @NonNull
    private static String extractEngine(@NonNull Context context,
                                        @NonNull String enginePath,
                                        @NonNull File dataDir) throws Exception {
        File directly = new File(enginePath);
        if (directly.isAbsolute() && directly.exists()) {
            return directly.getAbsolutePath();
        }

        // Prefer the module path recorded by initZygote: context.getPackageCodePath()
        // is the HOST's APK inside an LSPosed process, not the module's.
        String apkPath = sModuleApkPath;
        if (apkPath == null) {
            // Fall back to the code-source location, which usually points at the
            // module APK even without the zygote hook.
            try {
                apkPath = NativeLoader.class.getProtectionDomain()
                        .getCodeSource().getLocation().getPath();
                if (apkPath != null && apkPath.startsWith("file:")) {
                    apkPath = apkPath.substring("file:".length());
                }
            } catch (Throwable ignored) {
                apkPath = null;
            }
        }
        if (apkPath == null) {
            throw new java.io.IOException("module APK path unknown: initZygote did not run");
        }
        java.util.zip.ZipFile apk = new java.util.zip.ZipFile(apkPath);
        try {
            java.util.zip.ZipEntry entry = apk.getEntry(enginePath);
            if (entry == null) {
                throw new java.io.FileNotFoundException(
                        enginePath + " is not packaged in " + apkPath);
            }
            File outDir = new File(dataDir, "native");
            //noinspection ResultOfMethodCallIgnored
            outDir.mkdirs();
            File out = new File(outDir, new File(enginePath).getName());
            // A verified-size copy from the same module APK version needs no
            // rewrite. Without this check every browser-process start copies
            // the engine (~120 MiB) for nothing.
            if (out.exists() && out.length() == entry.getSize()) {
                return out.getAbsolutePath();
            }
            // Write to a temporary file and rename into place. An interrupted
            // copy (process death during a module update) must never leave a
            // truncated libcem_engine.so at the path dlopen will use: a
            // partial .so fails to map or, worse, maps with a missing segment.
            File tmp = new File(outDir, out.getName() + ".tmp");
            try (java.io.InputStream in = apk.getInputStream(entry);
                 java.io.FileOutputStream fos = new java.io.FileOutputStream(tmp)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    fos.write(buf, 0, n);
                }
                fos.getFD().sync();
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.setReadable(true, true);
            //noinspection ResultOfMethodCallIgnored
            tmp.setExecutable(true, true);
            if (out.exists() && !out.delete()) {
                throw new java.io.IOException("cannot replace stale " + out);
            }
            if (!tmp.renameTo(out)) {
                throw new java.io.IOException("cannot rename " + tmp + " to " + out);
            }
            return out.getAbsolutePath();
        } finally {
            apk.close();
        }
    }

    public static boolean isInitialized(@NonNull Context context) {
        return ensureLoaded(context) && nativeIsInitialized();
    }

    public static void shutdown(@NonNull Context context) {
        if (ensureLoaded(context)) {
            nativeShutdown();
        }
    }

    @NonNull
    public static String lastReport(@NonNull Context context) {
        if (!ensureLoaded(context)) {
            return sLastReport;
        }
        try {
            sLastReport = nativeLastReport();
        } catch (Throwable ignored) {
            // keep previous report
        }
        return sLastReport;
    }

    private static Map<String, String> parseReport(String report) {
        Map<String, String> map = new HashMap<>();
        if (report == null) {
            return map;
        }
        for (String part : report.split(";")) {
            int eq = part.indexOf('=');
            if (eq > 0) {
                map.put(part.substring(0, eq), part.substring(eq + 1));
            }
        }
        return map;
    }

    /**
     * Installs an unpacked extension through the engine.
     *
     * <p>Must run on the host UI thread: the engine's UnpackedInstaller path checks
     * {@code BrowserThread::UI} and refuses otherwise. Callers should already be on the main
     * looper (the lifecycle hooks are), but this method does not re-post.
     *
     * @param browserContextPtr the host {@code Profile.getNativeBrowserContextPointer()} value
     * @param extensionPath absolute path to a directory containing {@code manifest.json}
     * @return an empty string on success, otherwise a human-readable error
     */
    @NonNull
    public static String installUnpackedExtension(long browserContextPtr,
                                                  @NonNull String extensionPath) {
        if (browserContextPtr == 0L) {
            return "browser context pointer is null (no profile resolved)";
        }
        return nativeInstallUnpacked(browserContextPtr, extensionPath);
    }

    /**
     * Lists installed extension ids for the profile, comma-separated.
     *
     * @return ids on success, or a string starting with {@code "error:"}
     */
    @NonNull
    public static String listExtensions(long browserContextPtr) {
        if (browserContextPtr == 0L) {
            return "error:browser context pointer is null (no profile resolved)";
        }
        return nativeListExtensions(browserContextPtr);
    }

    // Native entry points (loader/native/cem_loader_jni.cpp).
    private static native String nativeProbeHost(
            String packageName, String versionName, long versionCode);

    private static native String nativeInitialize(
            String packageName,
            String versionName,
            long versionCode,
            String chromiumTag,
            String enginePath,
            String dataDir,
            String resourceDir);

    private static native boolean nativeIsInitialized();

    private static native void nativeShutdown();

    private static native String nativeLastReport();

    private static native String nativeInstallUnpacked(
            long browserContextPtr, String extensionPath);

    private static native String nativeListExtensions(long browserContextPtr);
}
