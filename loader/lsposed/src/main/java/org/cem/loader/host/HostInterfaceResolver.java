// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Log;

import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Builds a {@link HostInterfaceManifest} from the host's own dex files.
 *
 * <p>This is the "no hard-coded switch number" path. Every mux entry the
 * module needs is resolved by reading the caller's bytecode in the installed
 * APK, so:
 *
 * <ul>
 *   <li>a Chrome update that reorders JNI Zero aliases changes the constant in
 *       the dex and this resolver follows it automatically;
 *   <li>a host build that does not contain the caller at all yields "absent",
 *       and the caller must not proceed with a guessed number;
 *   <li>the manifest is bound to the APK digests and ABI it was derived from,
 *       so a stale manifest cannot be applied to a different install.
 * </ul>
 *
 * <p>Cost: one map of each split APK plus a linear scan of the target methods'
 * bytecode. Measured on Chrome 158: the dexes are ~13 MiB total; resolution
 * runs once per process on a background thread.
 *
 * <p>Threading: all public methods are synchronized on the instance; the
 * resolver is cheap enough that one instance per process is intended.
 */
public final class HostInterfaceResolver {

    private static final String TAG = "CEM";

    /**
     * Interfaces the module consumes. Each entry names:
     *
     * <ul>
     *   <li>{@code id} — stable name used in reports and the manifest;
     *   <li>{@code caller} — the Java class whose bytecode holds the switch
     *       constant (the host's own caller, never the J/N proxy class);
     *   <li>{@code mux} — the J/N method name to look for;
     *   <li>{@code descriptor} — the expected J/N descriptor, recorded so a
     *       caller/mux pair that resolves to a different signature is rejected;
     *   <li>{@code purpose} — what the module does with it.
     * </ul>
     *
     * <p>The caller class names are JNI-locked or manifest-locked:
     * {@code WebContentsImpl} is kept by JNI Zero's @CalledByNative rules. If
     * a future build obfuscates it away, resolution fails closed (absent), not
     * open.
     */
    private static final InterfaceSpec[] SPECS = {
            new InterfaceSpec(
                    "webcontents.isIncognito",
                    "Lorg/chromium/content/browser/webcontents/WebContentsImpl;",
                    "isIncognito",
                    "()Z",
                    "ZJ",
                    "(IJ)Z",
                    "read incognito state from a live WebContents"),
            new InterfaceSpec(
                    "webcontents.isDestroyed",
                    "Lorg/chromium/content/browser/webcontents/WebContentsImpl;",
                    "isDestroyed",
                    "()Z",
                    "ZJ",
                    "(IJ)Z",
                    "detect a destroyed WebContents before using its handle"),
    };

    /** One resolvable host interface. */
    public static final class InterfaceSpec {
        public final String id;
        public final String callerDescriptor;
        public final String callerMethod;
        /** Exact caller descriptor, so overloads are never confused. */
        public final String callerSignature;
        public final String mux;
        public final String descriptor;
        public final String purpose;

        InterfaceSpec(String id, String callerDescriptor, String callerMethod,
                      String callerSignature, String mux, String descriptor, String purpose) {
            this.id = id;
            this.callerDescriptor = callerDescriptor;
            this.callerMethod = callerMethod;
            this.callerSignature = callerSignature;
            this.mux = mux;
            this.descriptor = descriptor;
            this.purpose = purpose;
        }
    }

    /** Resolution outcome for one interface. */
    public static final class Resolved {
        public final String id;
        public final String mux;
        public final String descriptor;
        public final int switchNumber;
        public final String evidence;
        /** True only when the switch number came from the installed bytecode. */
        public final boolean resolved;
        /** True when more than one caller overload matched with different numbers. */
        public final boolean ambiguous;

        Resolved(String id, String mux, String descriptor, int switchNumber,
                 String evidence, boolean resolved) {
            this(id, mux, descriptor, switchNumber, evidence, resolved, false);
        }

        Resolved(String id, String mux, String descriptor, int switchNumber,
                 String evidence, boolean resolved, boolean ambiguous) {
            this.id = id;
            this.mux = mux;
            this.descriptor = descriptor;
            this.switchNumber = switchNumber;
            this.evidence = evidence;
            this.resolved = resolved;
            this.ambiguous = ambiguous;
        }
    }

    private final Context context;
    private volatile HostInterfaceManifest manifest;

    public HostInterfaceResolver(@NonNull Context context) {
        this.context = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
    }

    /** The last successful manifest, or null before the first resolution. */
    @Nullable
    public HostInterfaceManifest manifest() {
        return manifest;
    }

    /**
     * Resolves every spec against the installed host.
     *
     * <p>Fail-closed: an interface that cannot be resolved is recorded as such
     * and its switch number is -1. Callers must check {@link Resolved#resolved}
     * before using a number; there is no fallback constant anywhere in this
     * class by design.
     */
    @NonNull
    public synchronized HostInterfaceManifest resolve() {
        List<File> apks = hostDexFiles();
        List<HostDex> dexes = new ArrayList<>();
        List<String> sources = new ArrayList<>();
        for (File apk : apks) {
            List<HostDex> fromApk = HostDex.openAll(apk);
            if (!fromApk.isEmpty()) {
                dexes.addAll(fromApk);
                sources.add(apk.getAbsolutePath());
            } else {
                // A split with no dex (config splits) is fine; a base without
                // one is a hard failure, recorded below as zero sources.
                Log.d(TAG, "CEM host dex unreadable (skipped): " + apk.getName());
            }
        }

        Map<String, Resolved> results = new LinkedHashMap<>();
        for (InterfaceSpec spec : SPECS) {
            results.put(spec.id, resolveOne(spec, dexes));
        }
        Digests digests = apkDigests(apks);
        HostInterfaceManifest built = new HostInterfaceManifest(
                packageName(), versionName(), versionCode(), primaryAbi(),
                digests.byApk, apks.size(), digests.failures, sources, results,
                hostBuildId());
        manifest = built;
        return built;
    }

    private Resolved resolveOne(InterfaceSpec spec, List<HostDex> dexes) {
        // The proxy declaration and the caller bytecode live in different
        // splits in real installs: Chrome 158 declares LJ/N; in
        // base.apk/classes.dex and the only caller,
        // WebContentsImpl.isIncognito, in split_chrome.apk/classes.dex.
        // Requiring one dex to hold both would never resolve on this host.
        boolean declared = false;
        for (HostDex dex : dexes) {
            if (declaresMux(dex, spec)) {
                declared = true;
                break;
            }
        }
        if (!declared) {
            return new Resolved(spec.id, spec.mux, spec.descriptor, -1,
                    "J/N does not declare " + spec.mux + spec.descriptor
                            + "; refusing to guess", false);
        }
        for (HostDex dex : dexes) {
            int switchNumber = dex.findMuxSwitch(spec.callerDescriptor, spec.callerMethod,
                    spec.callerSignature, spec.mux, spec.descriptor);
            if (switchNumber == HostDex.AMBIGUOUS) {
                return new Resolved(spec.id, spec.mux, spec.descriptor, -1,
                        "multiple caller overloads/mux sites disagree; "
                                + "candidate is ambiguous", false, true);
            }
            if (switchNumber >= 0) {
                return new Resolved(spec.id, spec.mux, spec.descriptor, switchNumber,
                        "const #int " + switchNumber + " before invoke-static "
                                + spec.mux + " in " + spec.callerMethod
                                + spec.callerSignature,
                        true);
            }
        }
        return new Resolved(spec.id, spec.mux, spec.descriptor, -1,
                "caller/mux pattern not found; refusing to guess", false);
    }

    /**
     * True when this dex's J/N proxy declares the mux name with the expected
     * descriptor. A name match on a different signature would make
     * GetStaticMethodID fail at call time; rejecting it here keeps the
     * manifest honest.
     */
    private boolean declaresMux(HostDex dex, InterfaceSpec spec) {
        List<String[]> jnMethods = dex.methodsOf("LJ/N;");
        for (String[] method : jnMethods) {
            if (spec.mux.equals(method[0]) && spec.descriptor.equals(method[1])) {
                return true;
            }
        }
        return false;
    }

    /**
     * Every dex-bearing file the host installed: base APK plus split APKs.
     *
     * <p>{@code ApplicationInfo.sourceDir} is the base; {@code splitSourceDirs}
     * covers the rest. Both are host-owned values read through the package
     * manager, not paths the module constructs.
     */
    @NonNull
    private List<File> hostDexFiles() {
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
        } catch (PackageManager.NameNotFoundException e) {
            Log.w(TAG, "CEM cannot read host ApplicationInfo", e);
        }
        return files;
    }

    /** Digest result including failures, which make the identity incomplete. */
    private static final class Digests {
        final Map<String, String> byApk = new LinkedHashMap<>();
        final List<String> failures = new ArrayList<>();
    }

    @NonNull
    private Digests apkDigests(@NonNull List<File> apks) {
        Digests result = new Digests();
        for (File apk : apks) {
            String digest = sha256(apk);
            if (digest != null) {
                result.byApk.put(apk.getName(), digest);
            } else {
                // Skipping a hash failure used to leave a manifest that looked
                // complete while one APK was unbound. Record it; identityComplete
                // then returns false and no session may use the manifest.
                result.failures.add(apk.getName());
            }
        }
        return result;
    }

    @Nullable
    private static String sha256(@NonNull File file) {
        try (InputStream in = new FileInputStream(file)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            int n;
            while ((n = in.read(buffer)) > 0) {
                md.update(buffer, 0, n);
            }
            return hex(md.digest());
        } catch (Exception e) {
            Log.w(TAG, "CEM cannot hash " + file.getName() + ": " + e);
            return null;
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

    private String packageName() {
        return context.getPackageName();
    }

    private String versionName() {
        try {
            return context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return "unknown";
        }
    }

    private long versionCode() {
        try {
            android.content.pm.PackageInfo info = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0);
            return Build.VERSION.SDK_INT >= 28
                    ? info.getLongVersionCode() : info.versionCode;
        } catch (PackageManager.NameNotFoundException e) {
            return -1;
        }
    }

    private String primaryAbi() {
        return ProcessAbi.resolve(context);
    }

    /**
     * Reads the Build ID of the host's native library out of the APK.
     *
     * <p>Not used for resolution, but recorded in the manifest: the engine
     * artifact must match both the APK digests and the native build, and a
     * manifest that carries only one of them can be applied to a mismatched
     * install.
     */
    @Nullable
    public String hostBuildId() {
        try {
            ApplicationInfo info = context.getPackageManager()
                    .getApplicationInfo(context.getPackageName(), 0);
            List<File> apks = new ArrayList<>();
            if (info.sourceDir != null) {
                apks.add(new File(info.sourceDir));
            }
            if (info.splitSourceDirs != null) {
                for (String split : info.splitSourceDirs) {
                    if (split != null) {
                        apks.add(new File(split));
                    }
                }
            }
            for (File apk : apks) {
                String id = buildIdFromApk(apk);
                if (id != null) {
                    return id;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "CEM cannot read host build id", e);
        }
        return null;
    }

    @Nullable
    private static String buildIdFromApk(@NonNull File apk) {
        try (ZipFile zip = new ZipFile(apk)) {
            java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!name.startsWith("lib/") || !name.endsWith("/libchrome.so")) {
                    continue;
                }
                try (InputStream in = zip.getInputStream(entry)) {
                    byte[] head = new byte[64 * 1024];
                    int read = in.read(head);
                    return ElfNotes.buildId(head, read);
                }
            }
        } catch (Exception e) {
            Log.d(TAG, "CEM no build id from " + apk.getName() + ": " + e);
        }
        return null;
    }
}
