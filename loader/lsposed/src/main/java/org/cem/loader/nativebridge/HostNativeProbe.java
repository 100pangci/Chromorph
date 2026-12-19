// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.nativebridge;

import android.util.Log;

import org.cem.loader.capability.CapabilityIds;
import org.cem.loader.compatibility.HostFingerprint;
import org.cem.loader.engine.HostAttachment;
import org.cem.loader.host.HostCapabilityReport;
import org.cem.loader.host.HostInterfaceManifest;
import org.cem.loader.host.HostInterfaceResolver;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Reaches a real host object from native code, using only the host's own JNI entries.
 *
 * <p>This is the minimal drop of the native-graft feasibility question. It answers three things
 * with measured evidence rather than inference:
 *
 * <ol>
 *   <li><b>Object access</b>: can native code read a live {@code WebContents} through the {@code
 *       long} handle the host already passes to its own JNI entries?
 *   <li><b>ABI</b>: does the {@code J/N} mux entry the host dispatches through actually select the
 *       function its Java signature claims?
 *   <li><b>Lifetime</b>: is the handle still valid after the Java object is released, and how do we
 *       know before touching it?
 * </ol>
 *
 * <p>What it does not do: it does not construct an engine, register an extension, or call any
 * address that the process did not already resolve. The native side asks the JVM for {@code
 * J/N.ZJ(IJ)Z} (so the VM itself validates the descriptor), lets the VM call it, then reads the
 * function pointer the VM registered for that method, verifies the pointer lies in executable
 * memory, calls it, and requires the direct result to equal the VM-mediated one. An inferred
 * address from the orderfile or the unwind tables is never invoked; see {@code
 * docs/NATIVE_GRAFT.md}.
 *
 * <p>The probe is deliberately fail-quiet: any missing prerequisite is reported as a gap and the
 * browser keeps working. A diagnostic that can crash the host is worse than no diagnostic.
 */
public final class HostNativeProbe {
    private static final String TAG = "CEM";

    private static volatile boolean sLoaded;
    private static Throwable sLoadError;
    private static String sLoadedPath;
    /** The host Application's classloader; split-APK classes are invisible to LSPosed's. */
    private static volatile ClassLoader sHostLoader;
    /** The Application's Context.getClassLoader(); may differ from the class's own loader. */
    private static volatile ClassLoader sContextLoader;

    private HostNativeProbe() {}

    /** Load the probe from the same module APK and ABI as the loader. */
    public static synchronized boolean ensureLoaded(android.content.Context context) {
        if (sLoaded) {
            return true;
        }
        if (sLoadError != null) {
            return false;
        }
        try {
            sLoadedPath = ModuleNativeLibrary.HOST_PROBE.load(context.getFilesDir(),
                    NativeLoader.moduleApkPath(), NativeLoader.primaryAbi());
            sLoaded = true;
            Log.i(TAG, "CEM host probe loaded from " + sLoadedPath);
            return true;
        } catch (Throwable t) {
            sLoadError = t;
            Log.w(TAG, "CEM host probe unavailable: " + t);
            return false;
        }
    }

    /**
     * Runs the object-access experiment against the first live {@code WebContents} the host has.
     *
     * <p>Only the instance getter used by the host's JNI glue may supply a handle.
     * The handle is consumed immediately on the same thread and never reported.
     *
     * @return a one-line result for the log, or null when the probe could not run at all
     */
    public static String runObjectProbe(android.content.Context context,
                                        HostFingerprint fingerprint,
                                        HostCapabilityReport report) {
        // The UI watch runs even before the attachment executor has scanned
        // the installed APKs. Never scan them again or load a library here.
        HostInterfaceManifest verified = currentManifest();
        if (!sLoaded || verified == null || !verified.identityComplete()
                || !verified.packageName.equals(fingerprint.packageName)
                || !verified.versionName.equals(fingerprint.versionName)
                || verified.versionCode != fingerprint.versionCode
                || !verified.primaryAbi.equals(fingerprint.primaryAbi)) {
            return null;
        }
        // The Application object is the only reliable source of the split-aware loader in
        // an LSPosed process; record it once. `context` here is the host Application.
        if (context != null) {
            if (sHostLoader == null) {
                sHostLoader = context.getClass().getClassLoader();
            }
            if (sContextLoader == null) {
                sContextLoader = context.getClassLoader();
            }
        }
        java.util.List<Object> live = findLiveWebContents();
        if (live.isEmpty()) {
            report.put("native_object_access", HostCapabilityReport.State.ABSENT,
                    "no live WebContentsImpl instance reached the probe");
            return "native_object_access=ABSENT;no live WebContentsImpl";
        }
        for (HostInterfaceResolver.Resolved entry : verified.entries()) {
            report.put("host_interface/" + entry.id,
                    entry.resolved ? HostCapabilityReport.State.PRESENT
                            : HostCapabilityReport.State.ABSENT,
                    entry.evidence);
        }
        String id = "webcontents.isIncognito";
        int switchNum = verified.isResolved(id) ? verified.switchFor(id) : -1;
        // JNI Zero assigns multiplexed aliases starting at zero.
        if (switchNum < 0) {
            report.put("native_object_access", HostCapabilityReport.State.ABSENT,
                    "isIncognito switch number not resolved from the installed dex");
            return "native_object_access=ABSENT;switch-number-unknown";
        }

        Class<?> jnClass = findJnClass(live.get(0).getClass().getClassLoader());
        if (jnClass == null) {
            report.put("native_object_access", HostCapabilityReport.State.ABSENT,
                    "J/N class not reachable");
            return "native_object_access=ABSENT;jn-class-missing";
        }

        // Every live WebContents is probed, not just the newest one: a regular tab and an
        // incognito tab in the same process give both polarities of the same call, which is what
        // makes "value=0" a measurement rather than an absence of signal. A true/false pair that
        // matches the Java API on both is much stronger evidence than one agreeing boolean.
        StringBuilder all = new StringBuilder();
        int matched = 0;
        int total = 0;
        for (Object webContents : live) {
            long handle = HostProbeValues.nativePointer(webContents);
            if (handle == 0) {
                continue;
            }
            // Ground truth, read with nothing but the Java API: WebContents.isIncognito() keeps
            // its name in the release dex (measured: the interface method is not renamed while
            // the impl's is), and the Java path performs the host's own checkNotDestroyed() first.
            Boolean javaValue = HostProbeValues.javaValue(webContents, false);
            if (javaValue == null) {
                continue;
            }
            if (verified != currentManifest()) {
                return null;
            }
            String result = HostProbeValues.publicStatus(
                    nativeReadIsIncognito(jnClass, handle, switchNum));
            boolean ok = result.startsWith("ok=1;");
            boolean agreed = ok && result.contains("value=" + (javaValue ? "1" : "0"));
            if (agreed) {
                matched++;
            }
            total++;
            Log.i(TAG, "CEM object probe (" + webContents.getClass().getName()
                    + ", switch=" + switchNum
                    + ", java=" + javaValue + "): " + result);
            if (all.length() > 0) {
                all.append(" | ");
            }
            all.append("java=").append(javaValue ? "1" : "0").append(",").append(result);
        }
        if (total == 0) {
            report.put("native_object_access", HostCapabilityReport.State.ABSENT,
                    "no probed WebContents had a native handle");
            return "native_object_access=ABSENT;no-handle";
        }
        // Lifetime boundary. Chrome 158's liveness registry
        // (GetAllocatedWebContentsAndroids in web_contents_android.cc) is a
        // function-local static unordered_set (base::NoDestructor), and the 159
        // tree deletes it outright. Either way it has no exported symbol, so native
        // code cannot consult it without inference. The Java side can: while a WebContentsImpl is alive the host
        // keeps it reachable, and clearNativePtr() drops the handle at destruction. A weak
        // reference is therefore the *only* safe ownership primitive here, and this records
        // whether it would actually report death.
        //
        // It cannot be tested in one pass: the probe cannot free a tab it does not own. What
        // this records instead is that the primitive is wired (a weak ref was created and is
        // currently live); the late-pass loop re-checks it, and docs/NATIVE_GRAFT.md states
        // plainly that "handle still in use" must be gated on this weak reference rather
        // than on the raw pointer.
        org.cem.loader.host.HostReflectionProbe.run(context, report, live);
        String lifetime = checkLifetime(live.get(0));
        // put(), not add(): the late probe pass re-runs this after splits attach and
        // after a tab exists. Appending would leave the first (usually absent) verdict
        // as the one has() reports.
        String verdict = matched + "/" + total + " agreed; " + all + "; lifetime=" + lifetime;
        report.put("native_object_access",
                matched == total ? HostCapabilityReport.State.PRESENT
                        : HostCapabilityReport.State.ABSENT,
                verdict);
        return verdict;
    }

    /** One exercised JNI Zero mux read, for capability validation. */
    public static final class LiveRead {
        public final boolean available;
        public final boolean value;
        public final String detail;

        LiveRead(boolean available, boolean value, String detail) {
            this.available = available;
            this.value = value;
            this.detail = detail == null ? "" : detail;
        }

        static LiveRead unavailable(String reason) {
            return new LiveRead(false, false, reason);
        }
    }

    /**
     * Exercises one capability's real {@code J/N} entry against a live
     * WebContents and returns the observed boolean.
     *
     * <p>Resolution alone proves a switch number exists; this call is what the
     * capability registry needs before it may record AVAILABLE. The public
     * Java API and native result must agree for the same object. The call
     * itself runs on the main looper because the host's Java accessors assert
     * that thread; callers on the attachment executor block for a bounded
     * three seconds rather than touching host objects off-thread.
     */
    public static LiveRead probeLive(final android.content.Context context,
                                     final HostInterfaceManifest verified,
                                     final String capabilityId) {
        if (verified == null || verified != currentManifest() || !verified.identityComplete()) {
            return LiveRead.unavailable("host interfaces not verified");
        }
        if (context == null) {
            return LiveRead.unavailable("no host context");
        }
        if (!ensureLoaded(context)) {
            return LiveRead.unavailable("host probe library unavailable");
        }
        if (sHostLoader == null) {
            sHostLoader = context.getClass().getClassLoader();
        }
        if (sContextLoader == null) {
            sContextLoader = context.getClassLoader();
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            return readLive(verified, capabilityId);
        }
        final LiveRead[] out = new LiveRead[1];
        final CountDownLatch latch = new CountDownLatch(1);
        new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                try {
                    out[0] = readLive(verified, capabilityId);
                } catch (Throwable t) {
                    out[0] = LiveRead.unavailable("main-thread probe failed: " + t);
                } finally {
                    latch.countDown();
                }
            }
        });
        try {
            if (!latch.await(3, TimeUnit.SECONDS)) {
                return LiveRead.unavailable("main-thread probe timed out");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return LiveRead.unavailable("interrupted while probing");
        }
        return out[0] == null ? LiveRead.unavailable("no probe result") : out[0];
    }

    private static LiveRead readLive(HostInterfaceManifest verified, String capabilityId) {
        boolean destroyed = CapabilityIds.WEB_CONTENTS_IS_DESTROYED.equals(capabilityId);
        if (verified != currentManifest() || (!destroyed
                && !CapabilityIds.WEB_CONTENTS_IS_INCOGNITO.equals(capabilityId))) {
            return LiveRead.unavailable("expired host interfaces or unknown capability");
        }
        String manifestId = destroyed ? "webcontents.isDestroyed" : "webcontents.isIncognito";
        java.util.List<Object> live = findLiveWebContents();
        if (live.isEmpty()) {
            return LiveRead.unavailable("no live WebContents");
        }
        int switchNum = verified.isResolved(manifestId) ? verified.switchFor(manifestId) : -1;
        if (switchNum < 0) {
            return LiveRead.unavailable("switch not resolved for " + manifestId);
        }
        Class<?> jnClass = findJnClass(live.get(0).getClass().getClassLoader());
        if (jnClass == null) {
            return LiveRead.unavailable("J/N class not reachable");
        }
        String last = "no handle";
        for (Object webContents : live) {
            long handle = HostProbeValues.nativePointer(webContents);
            if (handle == 0) {
                continue;
            }
            Boolean javaValue = HostProbeValues.javaValue(webContents, destroyed);
            if (javaValue == null || verified != currentManifest()) {
                continue;
            }
            String result = HostProbeValues.publicStatus(
                    nativeReadIsIncognito(jnClass, handle, switchNum));
            last = result;
            boolean ok = result.startsWith("ok=1;");
            boolean nativeValue = result.contains("value=1");
            boolean agreed = ok && javaValue == nativeValue;
            Log.i(TAG, "CEM live capability probe " + manifestId + " (switch=" + switchNum
                    + ", java=" + javaValue + "): " + result);
            if (agreed) {
                return new LiveRead(true, nativeValue,
                        "switch=" + switchNum + "; java=" + javaValue
                                + "; " + result);
            }
        }
        return LiveRead.unavailable("no agreeing live call: " + last);
    }

    /**
     * Reports whether the weak-reference ownership primitive is wired.
     *
     * <p>This is deliberately not a crash test. Dereferencing a destroyed handle would fault
     * inside the host, and the only reason to do that is to learn a fact the host's source
     * already states: {@code WebContentsAndroid::~WebContentsAndroid} erases the pointer from its
     * registry and calls {@code clearNativePtr} on the Java object. The correct rule is therefore
     * "hold the Java object weakly and stop using the handle once it is collected", which is what
     * this primitive proves is available.
     */
    private static String checkLifetime(Object anchor) {
        if (anchor == null) {
            return "unavailable(no anchor)";
        }
        try {
            java.lang.ref.WeakReference<Object> weak =
                    new java.lang.ref.WeakReference<>(anchor);
            Object back = weak.get();
            if (back != anchor) {
                return "broken";
            }
            // WeakReference.get() returning the same instance while the host still holds it is
            // the observable half. The other half (get() returning null after collection) cannot
            // be forced without giving up the last strong reference, which would let the host
            // collect a tab that is still in use.
            return "wired(strong-ref-kept)";
        } catch (Throwable t) {
            return "error:" + t;
        }
    }

    /**
     * Finds a live {@code WebContentsImpl} through the host's own bookkeeping map.
     *
     * <p>{@code WebContentsImpl} keeps every live instance in a static {@code LongSparseArray}
     * keyed by the native pointer. Reading that map is the host's own accounting, not a scan, so
     * whatever it returns is guaranteed to be a live object by construction.
     */
    private static java.util.List<Object> findLiveWebContents() {
        // WebContentsImpl lives in split_chrome.apk. The LSPosed parameter classloader only
        // binds base.apk (measured on 158: ClassNotFoundException for Profile,
        // ChromeTabbedActivity and this class), so the Application's own loader must be
        // consulted -- the same trap HookTargets.splitAwareLoader() exists for.
        //
        // Measured on the test device: even the Application's loader reported the class as
        // missing here while HookTargets was resolving ChromeTabbedActivity through it in the
        // same pass. The difference is *when* the split paths are appended: SplitCompat
        // mutates the PathClassLoader's path list, but a loader cached earlier by
        // LSPosed/an inner class may be a different instance. So probe every candidate rather
        // than trusting the first: Application class, its base context, the thread context
        // loader, and the module's own loader.
        java.util.List<ClassLoader> candidates = new java.util.ArrayList<>();
        if (sHostLoader != null) candidates.add(sHostLoader);
        if (sContextLoader != null) candidates.add(sContextLoader);
        ClassLoader threadLoader = Thread.currentThread().getContextClassLoader();
        if (threadLoader != null) candidates.add(threadLoader);
        candidates.add(HostNativeProbe.class.getClassLoader());

        Class<?> impl = null;
        for (ClassLoader loader : candidates) {
            if (loader == null) continue;
            try {
                Class<?> candidate = Class.forName(
                        "org.chromium.content.browser.webcontents.WebContentsImpl", false, loader);
                if (impl != null && impl != candidate) {
                    return java.util.Collections.emptyList();
                }
                impl = candidate;
            } catch (Throwable ignored) {
                // The next split-aware loader may have the class.
            }
        }
        java.util.List<Object> found = new java.util.ArrayList<>();
        if (impl == null) {
            return found;
        }
        try {
            for (Field field : impl.getDeclaredFields()) {
                if (!java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                if (!field.getType().getName().equals("android.util.LongSparseArray")) {
                    continue;
                }
                field.setAccessible(true);
                Object array = field.get(null);
                if (array == null) {
                    continue;
                }
                int size = (Integer) array.getClass().getMethod("size").invoke(array);
                Method valueAt = array.getClass().getMethod("valueAt", int.class);
                for (int i = 0; i < size; i++) {
                    Object value = valueAt.invoke(array, i);
                    if (value != null && impl.isInstance(value)) {
                        found.add(value);
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "CEM host probe: WebContents lookup failed: " + t);
        }
        return found;
    }

    /**
     * Finds {@code J/N}, the JNI Zero proxy class, in the host's own classloader.
     *
     * <p>Only the class object is passed to native code; the VM resolves the method there. If the
     * proxy class moved, this returns null and the native experiment is skipped.
     */
    private static Class<?> findJnClass(ClassLoader loader) {
        if (loader == null) {
            return null;
        }
        // Resolve exactly as the identified WebContents caller would. A
        // different loader may own another proxy with the same descriptor.
        try {
            return Class.forName("J.N", false, loader);
        } catch (Throwable unavailable) {
            return null;
        }
    }

    /** Only the verified attachment may publish a host interface manifest. */
    @org.cem.loader.annotations.Nullable
    public static HostInterfaceManifest currentManifest() {
        return HostAttachment.manifest();
    }

    public static String describeLoad() {
        return sLoaded ? sLoadedPath : ("unavailable: " + sLoadError);
    }

    private static native String nativeReadIsIncognito(
            Class<?> jnClass, long nativeHandle, int switchNum);

    private static native boolean nativeSymbolExported(String symbol);
}
