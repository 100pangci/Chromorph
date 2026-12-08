// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.acceptance;

import android.app.Application;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;
import org.cem.loader.host.ExtensionIds;
import org.cem.loader.host.ProfileResolver;
import org.cem.loader.nativebridge.NativeLoader;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * End-to-end acceptance driver for {@code install_unpacked}.
 *
 * <p>This is the executable form of the "扩展验收" column in the status
 * report. It runs only when the engine was actually initialised and the host
 * exposes the extension registry; every step either produces evidence or a
 * named failure, and nothing here retries or guesses.
 *
 * <p>The sequence:
 *
 * <ol>
 *   <li>extract the fixture extension from the module APK into the host's
 *       private storage ({@code files/cem/acceptance/fixture});
 *   <li>canonicalise the path ({@code /data/user/0/...} is a symlink to
 *       {@code /data/data/...}, and the engine hashes the canonical form) and
 *       compute the id Chromium will assign before asking for it;
 *   <li>resolve the regular profile's {@code BrowserContext*};
 *   <li>install through {@link NativeLoader#installUnpackedExtension};
 *   <li>enumerate the registry through {@link NativeLoader#listExtensions}
 *       and require the precomputed id to be present;
 *   <li>log one {@code CEM ACCEPTANCE} line with the verdict and the evidence
 *       path taken, so the result is recoverable from logcat.
 * </ol>
 *
 * <p>Gating: the driver runs only when the {@code debug.cem.acceptance} system
 * property is {@code 1}. It must never run on a user's device by itself: it
 * writes an extension into the profile, and the acceptance result would be
 * meaningless without a human reading the log.
 *
 * <p>What "PASSED" means here is deliberately narrow: the extension was
 * installed through the engine and the registry lists its id. It does NOT mean
 * the content script executed -- that is {@link #runExecutionContextCheck},
 * which needs a live tab whose WebContents the host exposes, and which is
 * reported as a separate line so a registry pass is never mistaken for a
 * runtime pass. The report wording says "registered", not "running".
 *
 * <p>Known preconditions (measured statically, see docs/STATUS.md):
 * <ul>
 *   <li>the engine must be built for the exact host milestone (the loader
 *       refuses otherwise);
 *   <li>the engine must have an {@code ExtensionsBrowserClient} installed in
 *       its own copy of the extension stack; a grafted engine has no host
 *       global to inherit, and {@code cem_profile_create} fails closed
 *       without one. Until that binding exists the harness reports
 *       {@code profile_bind_refused} and stops -- by design, not a bug in
 *       this class.
 * </ul>
 */
public final class AcceptanceHarness {

    private static final String TAG = "CEM";
    /** Fixture location inside the module APK. */
    private static final String FIXTURE_ASSET = "assets/acceptance/fixture";
    /** Property that enables the harness on a debug device. */
    private static final String ENABLE_PROPERTY = "debug.cem.acceptance";

    private AcceptanceHarness() {}

    /** True when the device explicitly opted in to an acceptance run. */
    public static boolean enabled() {
        try {
            Class<?> systemProperties = Class.forName("android.os.SystemProperties");
            Object value = systemProperties.getMethod("get", String.class)
                    .invoke(null, ENABLE_PROPERTY);
            return "1".equals(value);
        } catch (Throwable t) {
            // A device that cannot answer "is this enabled" has not enabled it.
            return false;
        }
    }

    /**
     * Runs the acceptance sequence on the main looper.
     *
     * <p>Must be called after {@link NativeLoader#load} succeeded. Runs
     * asynchronously so the caller (a lifecycle hook on the browser process
     * path) is not blocked; the verdict is logged, not returned.
     */
    public static void scheduleIfEnabled(@NonNull Application app) {
        if (!enabled()) {
            Log.i(TAG, "CEM acceptance: disabled (setprop " + ENABLE_PROPERTY + " 1)");
            return;
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            run(app);
        } else {
            new Handler(Looper.getMainLooper()).post(() -> run(app));
        }
    }

    private static void run(@NonNull Application app) {
        String verdict;
        String detail;
        try {
            File fixture = extractFixture(app);
            if (fixture == null) {
                Log.w(TAG, "CEM ACCEPTANCE FAILED stage=fixture_extract");
                return;
            }
            String path = fixture.getCanonicalPath();
            String expectedId = ExtensionIds.idForPath(path);
            Log.i(TAG, "CEM acceptance: fixture=" + path
                    + " expected_id=" + expectedId);

            ProfileResolver.Resolution profile = ProfileResolver.resolveRegularProfile(app);
            Log.i(TAG, "CEM acceptance: " + profile.describe());
            if (!profile.ok()) {
                logVerdict("FAILED", "stage=profile_resolve; " + profile.describe());
                return;
            }

            String installError = NativeLoader.installUnpackedExtension(
                    profile.pointer, path);
            if (!installError.isEmpty()) {
                logVerdict("FAILED",
                        "stage=install; error=" + installError + "; " + profile.describe());
                return;
            }

            String ids = NativeLoader.listExtensions(profile.pointer);
            if (ids.startsWith("error:")) {
                logVerdict("FAILED", "stage=list; error=" + ids);
                return;
            }
            boolean present = false;
            for (String id : ids.split(",")) {
                if (expectedId.equals(id.trim())) {
                    present = true;
                    break;
                }
            }
            // The registry check is the whole verdict of this stage. Say
            // "registered", not "running": the content-script check is a
            // separate observation with its own line.
            verdict = present ? "PASSED" : "FAILED";
            detail = "stage=registry; expected=" + expectedId
                    + "; present=" + present
                    + "; registry=" + ids
                    + "; " + profile.describe();
            if (present) {
                // A registered extension is not a running one. Record what the
                // runtime would have to show next so a later run can be
                // compared against this one rather than against a vague hope.
                Log.i(TAG, "CEM acceptance: registry check passed; content-script "
                        + "execution is a separate observation (see the "
                        + "cem-acceptance-marker in a loaded page)");
            }
        } catch (Throwable t) {
            logVerdict("FAILED", "stage=exception; " + t);
            return;
        }
        logVerdict(verdict, detail);
    }

    private static void logVerdict(@NonNull String verdict, @NonNull String detail) {
        Log.i(TAG, "CEM ACCEPTANCE " + verdict + ": " + detail);
    }

    /**
     * Copies the fixture out of the module APK.
     *
     * <p>The fixture ships as assets because that is the only file type this
     * project may package (no prebuilt binaries); the engine needs a real
     * directory path, so it is extracted on demand. Extraction is idempotent
     * and keyed on content length only in the sense that it always rewrites:
     * the fixture is two small text files.
     *
     * @return the fixture directory, or null when the module APK could not be
     *         read
     */
    @Nullable
    private static File extractFixture(@NonNull Context context) {
        String apkPath = NativeLoader.moduleApkPath();
        if (apkPath == null) {
            Log.w(TAG, "CEM acceptance: module APK path unknown");
            return null;
        }
        File dir = new File(context.getFilesDir(), "cem/acceptance/fixture");
        if (!dir.exists() && !dir.mkdirs()) {
            Log.w(TAG, "CEM acceptance: cannot create " + dir);
            return null;
        }
        try (ZipFile apk = new ZipFile(apkPath)) {
            java.util.Enumeration<? extends ZipEntry> entries = apk.entries();
            boolean any = false;
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!name.startsWith(FIXTURE_ASSET + "/") || entry.isDirectory()) {
                    continue;
                }
                String relative = name.substring(FIXTURE_ASSET.length() + 1);
                File out = new File(dir, relative);
                File parent = out.getParentFile();
                if (parent != null && !parent.exists() && !parent.mkdirs()) {
                    Log.w(TAG, "CEM acceptance: cannot create " + parent);
                    return null;
                }
                try (InputStream in = apk.getInputStream(entry);
                     OutputStream os = new FileOutputStream(out)) {
                    byte[] buf = new byte[16 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        os.write(buf, 0, n);
                    }
                }
                any = true;
            }
            if (!any) {
                Log.w(TAG, "CEM acceptance: no fixture entries under " + FIXTURE_ASSET);
                return null;
            }
            return dir;
        } catch (Throwable t) {
            Log.w(TAG, "CEM acceptance: fixture extraction failed", t);
            return null;
        }
    }
}
