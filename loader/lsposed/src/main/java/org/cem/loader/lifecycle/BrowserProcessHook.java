// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.lifecycle;

import android.app.Application;
import android.util.Log;

import org.cem.loader.annotations.NonNull;

import de.robv.android.xposed.callbacks.XC_LoadPackage;

import org.cem.loader.compatibility.HostAdapter;
import org.cem.loader.compatibility.HostFingerprint;
import org.cem.loader.host.HostCapabilityReport;
import org.cem.loader.host.HostPageBridge;
import org.cem.loader.host.HostProbe;
import org.cem.loader.host.HostTabBridge;
import org.cem.loader.nativebridge.HostNativeProbe;
import org.cem.loader.engine.HostAttachment;

/**
 * Browser-process lifecycle grafting.
 *
 * <p>The engine must be initialised after Chromium's BrowserProcess exists but before the first
 * profile is used. Rather than naming one host method — which R8 renames between releases, as
 * measured on Chrome 158 where {@code ChromeBrowserInitializer} became {@code bm4} — this class
 * delegates name resolution to {@link HookTargets}, which anchors every hook to either a
 * JNI-locked name, a manifest-declared activity, or the live Application class. The same module
 * therefore keeps resolving a working hook on a newer Chrome without a code change.
 *
 * <p>Hooks are installed in two passes. The first runs at {@code Application.onCreate}; on Chrome
 * 158 only {@code base.apk} classes are resolvable then, so only the JNI anchor and the framework
 * Application fallback can attach. The second pass runs the first time the browser process
 * reports ready, when Chrome has attached its split APKs and manifest activity classes resolve;
 * it installs the activity-level hooks and re-probes the host so the capability report reflects
 * the fully loaded process rather than the early, partial one.
 *
 * <p>All hooks are installed defensively: a missing method is recorded as a gap and does not throw
 * into the host.
 */
public final class BrowserProcessHook {

    private static final String TAG = "CEM";

    /** Guards against concurrent or repeated load attempts from several lifecycle callbacks. */
    private static final Object STATE_LOCK = new Object();
    private static boolean sBrowserProcessReady;
    private static boolean sLoadAttempted;
    private static boolean sLoaded;
    private static boolean sLatePassScheduled;
    /** Latest native object-probe result; retried until it reports ok=1 (a live handle was read). */
    private static String sObjectProbe;
    /** Last probe result echoed to logcat; identical repeats in the retry loop stay quiet. */
    private static String sObjectProbeLogged;
    /**
     * Best probe result seen so far carrying an agreeing regular tab (java=0,ok=1). Kept
     * separately from {@link #sProbeIncognito} because a probe that only sees an incognito tab
     * returns a different string than one that only sees a regular tab; overwriting one with the
     * other would discard half the evidence and the both-polarity condition could never be met.
     */
    private static String sProbePlain;
    /** Best probe result seen so far carrying an agreeing incognito tab (java=1,ok=1). */
    private static String sProbeIncognito;
    /** True once a probe-watch chain has been started; prevents 300 concurrent chains. */
    private static boolean sProbeWatchStarted;

    private BrowserProcessHook() {}

    /**
     * Installs the hooks that are resolvable at application-creation time and arranges for the
     * late pass to run once the browser process is up.
     */
    public static void install(XC_LoadPackage.LoadPackageParam lpparam,
                               @NonNull HostAdapter adapter,
                               @NonNull HostFingerprint fingerprint,
                               @NonNull HostCapabilityReport report) {
        Application app = currentApplication();
        if (app == null) {
            report.addGap("browser_process_hook",
                    "Application instance unavailable; lifecycle hooks not installed");
            return;
        }

        // The grafted extension UI follows every manifest activity the lifecycle
        // hooks resolve. Registration precedes hook installation so the first
        // activity to initialise is already covered.
        HookTargets.setActivityObserver(
                activity -> org.cem.loader.ui.ExtensionToolbarInjector.onActivityReady(activity));

        HookTargets.Resolution early = HookTargets.installEarly(app, lpparam.classLoader,
                evidence -> onBrowserProcessReady(evidence, app, adapter, fingerprint, report,
                        lpparam));

        record(report, early, "browser_process_hook(early)");
        if (!early.ok()) {
            Log.w(TAG, "CEM: no early lifecycle hook could be installed; "
                    + "late pass will retry");
        } else {
            Log.i(TAG, "CEM early lifecycle hooks: " + early.hooks.size());
        }
    }

    /**
     * Runs on every resolved lifecycle event. The first event after process start performs the
     * late hook pass and the engine load; later events are no-ops.
     */
    private static void onBrowserProcessReady(@NonNull String evidence,
                                              @NonNull Application app,
                                              @NonNull HostAdapter adapter,
                                              @NonNull HostFingerprint fingerprint,
                                              @NonNull HostCapabilityReport report,
                                              @NonNull XC_LoadPackage.LoadPackageParam lpparam) {
        synchronized (STATE_LOCK) {
            if (sBrowserProcessReady) {
                return;
            }
            sBrowserProcessReady = true;
        }
        Log.i(TAG, "CEM browser process ready (" + evidence + ")");

        // This callback runs inside the activity's onCreate, before the toolbar
        // inflates. The toolbar computes its first UrlBarData during that
        // inflation, so the page classification must be in place before this
        // method returns; the posted late pass runs too late for that first
        // computation. Installing the split-hosted bridges here is idempotent
        // and the late pass still retries when the split APK is not attached.
        try {
            if (HostTabBridge.install(lpparam.classLoader, report)) {
                org.cem.loader.ui.ExtensionsTabGraft.install(lpparam.classLoader, report);
            }
        } catch (Throwable t) {
            Log.d(TAG, "CEM early split pass not resolvable yet: " + t);
        }

        // Split APKs may not be attached yet at this instant (measured on Chrome
        // 158: browserStartupComplete fires ~7 ms before ChromeTabbedActivity
        // becomes resolvable). Re-probe and retry the manifest-derived hooks on
        // the main looper until either succeeds or the deadline passes; all of
        // it is on the UI thread, where PackageManager-driven class resolution
        // and the host's own SplitCompat attach both run.
        boolean scheduleLate;
        synchronized (STATE_LOCK) {
            scheduleLate = !sLatePassScheduled;
            sLatePassScheduled = true;
        }
        if (scheduleLate) {
            scheduleLatePass(app, fingerprint, report, lpparam, 0);
        }

        synchronized (STATE_LOCK) {
            if (sLoadAttempted) {
                return;
            }
            sLoadAttempted = true;
        }
        // The engine is a separate process. Starting the attachment means
        // resolving the host's complete artifact identity, running the
        // capability providers, and (when a pinned engine host is installed)
        // negotiating an IPC session. It must not block this hook: APK hashing
        // and dex scanning are linear in host size.
        Log.i(TAG, "CEM starting host attachment");
        HostAttachment.start(app, fingerprint, lpparam.classLoader, report);
        synchronized (STATE_LOCK) {
            sLoaded = true;
        }
    }

    /** Number of late-pass attempts before giving up on split-hosted classes. */
    private static final int LATE_PASS_MAX_ATTEMPTS = 300;
    /**
     * Delay between late-pass attempts. 300 x 100 ms bounds the retry window at 30 s.
     *
     * <p>The window used to be 4 s, which was measured to be too short on a cold
     * start: Chrome's first-run flow plus the first tab can take longer than that,
     * so the probe exhausted its attempts before any WebContents existed and
     * reported "no live instance" -- a timing artefact, not a host fact. The loop
     * still exits as soon as the manifest hooks are installed and both incognito
     * polarities have been observed, so a warm start does not pay the full 30 s.
     */
    private static final long LATE_PASS_INTERVAL_MS = 100;

    /**
     * Runs the split-dependent part of the probe/hook installation, retrying on
     * the main looper while the host is still attaching its split APKs.
     *
     * <p>The engine load does not depend on this: it is kicked off from the first
     * lifecycle event. This pass only upgrades the capability report and adds the
     * activity-level hooks once their classes exist.
     */
    private static void scheduleLatePass(@NonNull Application app,
                                         @NonNull HostFingerprint fingerprint,
                                         @NonNull HostCapabilityReport report,
                                         @NonNull XC_LoadPackage.LoadPackageParam lpparam,
                                         int attempt) {
        long delay = attempt == 0 ? 0 : LATE_PASS_INTERVAL_MS;
        android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());
        handler.postDelayed(() -> {
            try {
                if (!HookTargets.manifestHooksInstalled()) {
                    HookTargets.Resolution late = HookTargets.hookManifestEntriesLate(
                            app, lpparam.classLoader, e -> Log.i(TAG, "CEM lifecycle: " + e));
                    for (String hook : late.hooks) {
                        report.add("browser_process_hook/" + hook,
                                HostCapabilityReport.State.PRESENT, "installed (late pass)");
                        Log.i(TAG, "CEM late lifecycle hook installed: " + hook);
                    }
                    for (String gap : late.gaps) {
                        if (attempt == LATE_PASS_MAX_ATTEMPTS - 1) {
                            Log.w(TAG, "CEM late hook gap: " + gap);
                        }
                    }
                }
                HostProbe.reprobe(app, fingerprint, lpparam.classLoader, report);
                // The tab/page bridges anchor on JNI-locked TabImpl and
                // WebContents surfaces that live in split_chrome.apk. Resolve
                // them in this late pass; a not-yet-visible class returns false
                // and the next attempt retries.
                HostTabBridge.install(lpparam.classLoader, report);
                HostPageBridge.install(lpparam.classLoader, report);
                // chrome://extensions is carried inside real Chrome tabs: hook the
                // TabDelegateFactory.createNativePage seam so the host's own
                // TabImpl.showNativePage()/title/navigation/thumbnail lifecycle
                // owns the runtime's page view. Runs after HostTabBridge so the
                // TabImpl probe results are cached.
                org.cem.loader.ui.ExtensionsTabGraft.install(lpparam.classLoader, report);
                if (attempt == 0) {
                    Log.i(TAG, "CEM post-split capability report: " + report.summary());
                    Log.i(TAG, report.describe());
                }
                boolean settled = HookTargets.manifestHooksInstalled();
                // The native object probe needs two things that arrive late: split-APK
                // classes (WebContentsImpl lives in split_chrome.apk) and a live WebContents
                // (created when an activity opens a tab). Both can be later than the first
                // pass, so the probe runs inside this same retry loop rather than once.
                // Measured on the test device: at attempt 0 the class was not resolvable yet.
                //
                // A match against a regular tab proves the false branch only. The loop keeps
                // running (at the cost of a cheap reflective read) until both polarities have
                // been observed in agreement, so opening an incognito tab during the window
                // upgrades the evidence from "one agreeing value" to "both branches agree".
                boolean probeOk = bothPolaritiesObserved();
                if (!probeOk) {
                    String fresh = HostNativeProbe.runObjectProbe(app, fingerprint, report);
                    if (fresh != null) {
                        recordProbeEvidence(fresh);
                        if (!fresh.equals(sObjectProbeLogged)) {
                            sObjectProbeLogged = fresh;
                            Log.i(TAG, "CEM native object probe (attempt " + attempt + "): "
                                    + fresh);
                        }
                        // A tab now exists: let the JNI/DEX providers validate
                        // their real contracts instead of stopping at RESOLVED.
                        org.cem.loader.engine.HostAttachment.refreshCapabilities();
                    }
                }
                boolean wantMore = !settled || !probeOk;
                if (wantMore && attempt + 1 < LATE_PASS_MAX_ATTEMPTS) {
                    scheduleLatePass(app, fingerprint, report, lpparam, attempt + 1);
                } else if (!settled) {
                    Log.w(TAG, "CEM gave up on activity-level hooks after "
                            + LATE_PASS_MAX_ATTEMPTS + " attempts; T1/T3 hooks stay active");
                } else if (!probeOk) {
                    // One polarity is still real evidence, so this is a coverage note, not a
                    // failure: the last probe string says which branch was seen. The watch
                    // below keeps trying past this point, because the missing branch is usually
                    // a tab the user has not opened yet.
                    Log.i(TAG, "CEM native object probe has not seen both incognito polarities "
                            + "within the startup window (" + LATE_PASS_MAX_ATTEMPTS
                            + " attempts); continuing on a slow watch; last=" + sObjectProbe);
                }
                // Keep watching after the startup window closes. Tabs are created in
                // response to user actions long after startup, and an incognito tab in
                // particular may never exist during the first 30 s. A slow periodic
                // probe costs one reflective map read every few seconds and is the
                // only way the both-polarity claim can ever be completed on a host
                // where the incognito tab is opened later.
                //
                // This deliberately does not require `settled`: on Chrome 157 the
                // activity-level (T2) hooks never resolve -- T2 scans 47 classes, loads
                // 45, and finds no finishNativeInitialization to hook -- so `settled`
                // stays false forever, and gating on it (measured once) meant the watch
                // never started even though the probe itself was working. The probe
                // depends only on WebContentsImpl and J/N from split_chrome.apk, both of
                // which resolve independently of the activity hooks.
                if (!probeOk && startProbeWatchOnce()) {
                    scheduleProbeWatch(app, fingerprint, report, 0);
                }
            } catch (Throwable t) {
                Log.e(TAG, "CEM late hook pass failed", t);
            }
        }, delay);
    }

    /** Slow periodic probe interval once the startup window has closed. */
    private static final long PROBE_WATCH_INTERVAL_MS = 5000;

    /**
     * Records one probe result, keeping the strongest evidence per polarity.
     *
     * <p>The probe string is one line summarising every tab it examined, e.g. {@code
     * "0/1 agreed; java=1,ok=1;stage=ok;value=0;...;native_object_access=ABSENT;..."}. A run that
     * saw only a regular tab cannot produce the incognito evidence and vice versa, so the two
     * polarities must be accumulated across runs. A probe that saw a tab but failed the native
     * call ({@code ok=0}) is not evidence of a branch and is deliberately not stored as one.
     */
    private static void recordProbeEvidence(@NonNull String fresh) {
        sObjectProbe = fresh;
        // One entry per probed tab, joined by " | ". Agreement means three things at once
        // for that same tab: the Java ground truth, ok=1 (the native call ran and the VM and
        // direct results matched), and value= equal to java=. Checking the three on the same
        // entry -- not on the whole string -- keeps a mismatch from counting as evidence.
        for (String entry : fresh.split(" \\| ")) {
            boolean ok = entry.contains("ok=1");
            if (!ok) {
                continue;
            }
            if (entry.contains("java=1") && entry.contains("value=1")) {
                sProbeIncognito = fresh;
            }
            if (entry.contains("java=0") && entry.contains("value=0")) {
                sProbePlain = fresh;
            }
        }
    }

    /** True when an agreeing regular-tab reading and an agreeing incognito reading both exist. */
    private static boolean bothPolaritiesObserved() {
        return sProbePlain != null && sProbeIncognito != null;
    }

    /** Starts the slow watch chain at most once, no matter how many late passes finish. */
    private static boolean startProbeWatchOnce() {
        synchronized (STATE_LOCK) {
            if (sProbeWatchStarted) {
                return false;
            }
            sProbeWatchStarted = true;
            return true;
        }
    }
    /** How many slow probes to run before stopping; 5 s x 120 = 10 minutes. */
    private static final int PROBE_WATCH_MAX = 120;

    /**
     * Re-runs the native object probe on a slow timer after startup.
     *
     * <p>This exists because of a measured miss: on Chrome 157 a cold start plus
     * opening a regular tab consumed the whole startup window, and the incognito
     * tab was opened one second after the loop had already given up. The probe
     * itself was fine -- the schedule was wrong. Watching periodically is what
     * makes "both polarities observed" an attainable claim instead of a race the
     * harness usually loses.
     *
     * <p>It stops as soon as both polarities agree, or after
     * {@link #PROBE_WATCH_MAX} probes. The cost is one reflective map read and at
     * most two native calls per interval.
     */
    private static void scheduleProbeWatch(@NonNull Application app,
                                           @NonNull HostFingerprint fingerprint,
                                           @NonNull HostCapabilityReport report,
                                           int tick) {
        if (tick >= PROBE_WATCH_MAX) {
            Log.w(TAG, "CEM probe watch expired without both polarities; last="
                    + sObjectProbe);
            return;
        }
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
            try {
                // Stop the moment the evidence is complete. Because evidence is merged
                // rather than overwritten, a later probe -- including one that finds no
                // tab at all -- can only add to what earlier probes saw.
                if (bothPolaritiesObserved()) {
                    Log.i(TAG, "CEM probe watch complete: plain=" + sProbePlain
                            + " incognito=" + sProbeIncognito);
                    return;
                }
                String fresh = HostNativeProbe.runObjectProbe(app, fingerprint, report);
                if (fresh != null) {
                    recordProbeEvidence(fresh);
                    org.cem.loader.engine.HostAttachment.refreshCapabilities();
                    if (bothPolaritiesObserved()) {
                        Log.i(TAG, "CEM probe watch completed both polarities: " + fresh);
                        return;
                    }
                }
                scheduleProbeWatch(app, fingerprint, report, tick + 1);
            } catch (Throwable t) {
                Log.e(TAG, "CEM probe watch failed", t);
            }
        }, PROBE_WATCH_INTERVAL_MS);
    }

    private static void record(@NonNull HostCapabilityReport report,
                               @NonNull HookTargets.Resolution resolution,
                               @NonNull String group) {
        for (String hook : resolution.hooks) {
            report.add(group + "/" + hook, HostCapabilityReport.State.PRESENT, "installed");
            Log.i(TAG, "CEM lifecycle hook installed: " + hook);
        }
        for (String gap : resolution.gaps) {
            report.addGap(group, gap);
            Log.d(TAG, "CEM lifecycle hook gap: " + gap);
        }
    }

    /** True when the engine load succeeded in this process. */
    public static boolean isLoaded() {
        synchronized (STATE_LOCK) {
            return sLoaded;
        }
    }

    private static Application currentApplication() {
        // android.app.ActivityThread.currentApplication() is the standard,
        // reflection-free way to reach the Application from a non-context
        // callback. It is loaded lazily so the class is resolved in the host.
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Object app = activityThread.getMethod("currentApplication").invoke(null);
            return app instanceof Application ? (Application) app : null;
        } catch (Throwable t) {
            Log.w(TAG, "CEM cannot reach Application: " + t);
            return null;
        }
    }
}
