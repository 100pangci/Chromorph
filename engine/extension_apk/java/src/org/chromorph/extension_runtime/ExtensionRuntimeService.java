// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromorph.extension_runtime;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;
import android.view.Surface;

import org.cem.enginehost.EngineIpcService;
import org.cem.enginehost.EngineRuntime;
import org.cem.loader.capability.CapabilityIds;
import org.cem.loader.ipc.IpcPeer;
import org.cem.loader.ipc.IpcException;
import org.cem.loader.ipc.Json;
import org.chromium.base.CommandLine;
import org.chromium.base.library_loader.LibraryProcessType;
import org.chromium.content_public.browser.BrowserStartupController;
import org.chromium.content_public.browser.WebContents;
import org.chromium.ui.base.WindowAndroid;
import org.jni_zero.CalledByNative;
import org.jni_zero.JniType;
import org.jni_zero.JNINamespace;
import org.jni_zero.NativeMethods;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Service-only process anchor for the Chromium extension subsystem.
 *
 * <p>It boots the content browser process in-process, starts the native
 * extension runtime, and exposes the Phase 7 IPC service through
 * {@link EngineIpcService}. There is deliberately no Activity: official Chrome
 * remains the only complete browser.
 *
 * <p>Two start paths exist and share one native runtime:
 *
 * <ul>
 *   <li><b>Production</b>: official Chrome binds with
 *       {@link ExtensionRuntimeInfo#ACTION}. The service starts the native
 *       runtime with no bootstrap extension; extensions are managed through
 *       the real registry.
 *   <li><b>Smoke</b>: {@code am start-foreground-service} may request the G3
 *       sample, and {@code chromorph_g4=true} adds the G4 service-worker /
 *       storage / static-DNR sample. This path exists only for device
 *       acceptance and never runs on the production bind path.
 * </ul>
 */
@JNINamespace("org::chromorph::extension_runtime")
public class ExtensionRuntimeService extends EngineIpcService {
    private static final String TAG = "ChromorphExtRuntime";
    private static final String CHANNEL_ID = "chromorph_extension_runtime";
    private static final String CHANNEL_NAME = "Chromorph extension runtime";
    private static final int NOTIFICATION_ID = 1;
    private static final String SMOKE_EXTENSION_DIR = "g3_smoke";
    private static final String G4_EXTENSION_DIR = "g4_smoke";
    private static final String EXTRA_G4 = "chromorph_g4";

    private boolean mBrowserStarted;
    private boolean mNativeStartRequested;
    private NativeExtensionEngineRuntime mExtensionRuntime;

    // Native enters the service process through @CalledByNative statics, which
    // cannot receive `this`; the service is a singleton in its process.
    private static volatile ExtensionRuntimeService sInstance;
    // The extension registry can wake a worker during onBind, before
    // Chrome has completed the first authenticated IPC handshake.
    private final long mInitialTabDeadline = android.os.SystemClock.uptimeMillis() + 5000;
    private boolean mTabHostSeen;

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
    }

    // ResourceBundle is initialized by content startup, before nativeStart.
    // Wait for the first bind/start intent so the host locale is known.
    private void ensureBrowserStarted(Intent intent) {
        if (mBrowserStarted) return;
        applyHostConfiguration(intent);
        java.util.Locale locale = java.util.Locale.getDefault();
        String language = "en-US";
        if ("zh".equals(locale.getLanguage())) {
            String region = locale.getCountry();
            boolean traditional = "Hant".equals(locale.getScript())
                    || (locale.getScript().isEmpty()
                        && ("TW".equals(region) || "HK".equals(region) || "MO".equals(region)));
            language = traditional ? "zh-TW" : "zh-CN";
        }
        CommandLine.getInstance().appendSwitchWithValue("lang", language);
        try {
            BrowserStartupController.getInstance()
                    .startBrowserProcessesSync(
                            LibraryProcessType.PROCESS_BROWSER,
                            /* singleProcess= */ false,
                            /* startGpuProcess= */ false);
            mBrowserStarted = true;
        } catch (Throwable t) {
            Log.e(TAG, "Content browser startup failed", t);
        }
    }

    @Override
    protected EngineRuntime createRuntime() {
        mExtensionRuntime = NativeExtensionEngineRuntime.create(this);
        return mExtensionRuntime;
    }

    @Override
    protected IpcPeer.Handler createSessionHandler(IpcPeer peer) {
        IpcPeer.Handler next = mExtensionRuntime.withCrxUpload(peer, super.createSessionHandler(peer));
        return (method, params, token) -> {
            if (CapabilityIds.ENGINE_EXTENSIONS_CONFIRM.equals(method)) {
                Object id = params.get("request_id");
                if (!(id instanceof String) || !(params.get("accepted") instanceof Boolean)
                        || peer != authenticatedPeer("com.android.chrome") || token.isCancelled()) {
                    throw new IpcException(IpcException.Code.AUTH_DENIED, "invalid prompt reply");
                }
                long generation = peer.generation();
                new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                    if (sInstance != this || peer != mPromptPeer || generation != mPromptGeneration
                            || peer != authenticatedPeer("com.android.chrome")
                            || !id.equals(mPromptId)) return;
                    mPromptPeer = null;
                    mPromptId = null;
                    ExtensionRuntimeServiceJni.get().nativeResolvePrompt((String) id,
                            Boolean.TRUE.equals(params.get("accepted")));
                });
                return java.util.Collections.singletonMap("queued", true);
            }
            if (CapabilityIds.ENGINE_EXTENSION_INSTALL.equals(method)) {
                if (peer == authenticatedPeer("com.android.chrome")) {
                    if (!params.containsKey("crx_upload")) {
                        throw new IpcException(IpcException.Code.AUTH_DENIED,
                                "user installation requires a signed CRX upload");
                    }
                } else if (peer != authenticatedPeer("dev.cem.ipcdriver")) {
                    throw new IpcException(IpcException.Code.AUTH_DENIED, "invalid installer");
                }
            }
            if (params.containsKey("document_ticket")
                    && (peer != authenticatedPeer("com.android.chrome") || token.isCancelled())) {
                throw new IpcException(IpcException.Code.SESSION_INVALID, "no document host");
            }
            if (!"engine.content.exchange".equals(method)) return next.handle(method, params, token);
            if (peer != authenticatedPeer("com.android.chrome") || token.isCancelled()) {
                throw new IpcException(IpcException.Code.SESSION_INVALID, "no signed host session");
            }
            Map<String, Object> trusted = new LinkedHashMap<>(params);
            trusted.put("session", peer.sessionId());
            return mExtensionRuntime.exchangeContent(trusted, token, peer);
        };
    }

    @Override
    protected String engineBuildId() {
        return ExtensionRuntimeInfo.ENGINE_BUILD_ID;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // This path was started explicitly (the smoke harness uses
        // `am start-foreground-service`), so it is allowed to be a foreground
        // service. The production path is bind-only and does not need a
        // notification.
        try {
            startForeground(NOTIFICATION_ID, buildForegroundNotification());
        } catch (Throwable t) {
            // Android 12+ can refuse a foreground start from the background;
            // the bound service still runs and the native runtime does not
            // depend on the notification.
            Log.w(TAG, "Could not enter the foreground; continuing bound", t);
        }

        ensureBrowserStarted(intent);
        if (!mBrowserStarted) {
            Log.e(TAG, "Ignoring start request: content browser is not running");
            return START_STICKY;
        }
        if (mNativeStartRequested) {
            Log.i(TAG, "Ignoring duplicate start request: runtime is already running");
            return START_STICKY;
        }

        File extensionDir =
                new File(getDir("unpacked_extensions", MODE_PRIVATE), SMOKE_EXTENSION_DIR);
        try {
            writeSmokeExtension(extensionDir);
        } catch (IOException e) {
            Log.e(TAG, "Failed to materialize the smoke extension", e);
            return START_STICKY;
        }

        String g4Path = "";
        if (intent != null && intent.getBooleanExtra(EXTRA_G4, false)) {
            File g4ExtensionDir =
                    new File(getDir("unpacked_extensions", MODE_PRIVATE), G4_EXTENSION_DIR);
            try {
                writeG4Extension(g4ExtensionDir);
                g4Path = g4ExtensionDir.getAbsolutePath();
            } catch (IOException e) {
                Log.e(TAG, "Failed to materialize the G4 extension", e);
                return START_STICKY;
            }
        }

        startNativeRuntime(extensionDir.getAbsolutePath(), g4Path);
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        if (intent == null || !ExtensionRuntimeInfo.ACTION.equals(intent.getAction())) {
            Log.w(TAG, "Refusing bind without the extension runtime IPC action");
            return null;
        }
        ensureBrowserStarted(intent);
        if (!mBrowserStarted) {
            Log.e(TAG, "Refusing bind: content browser did not start");
            return null;
        }
        // Production path: no bootstrap extension. Extension state comes from
        // the real registry and later IPC installs, not from a smoke fixture.
        startNativeRuntime("", "");
        return super.onBind(intent);
    }

    /**
     * Applies official Chrome's UI language and light/dark choice to this
     * process before the native runtime and its WebUI resources are first
     * used.
     *
     * <p>The runtime is a separate APK, so Android's per-app locale and
     * AppCompat night mode (applied to Chrome's package/Activities) do not
     * reach it. This is the host-to-runtime configuration seam: the WebUI
     * reads locale through Chromium's {@code Locale.getDefault()/
     * LocaleList.getDefault()} and theme through the process
     * {@code Configuration}; no string is retranslated here. A missing extra
     * keeps the process's own system locale/theme.
     */
    private void applyHostConfiguration(Intent intent) {
        if (intent == null) {
            return;
        }
        try {
            String tag = intent.getStringExtra(ExtensionRuntimeInfo.EXTRA_LOCALE);
            boolean dark = intent.getBooleanExtra(
                    ExtensionRuntimeInfo.EXTRA_NIGHT_MODE, false);
            boolean hasLocale = tag != null && !tag.isEmpty();
            if (!hasLocale && !intent.hasExtra(ExtensionRuntimeInfo.EXTRA_NIGHT_MODE)) {
                return;
            }
            android.content.res.Configuration configuration =
                    new android.content.res.Configuration(getResources().getConfiguration());
            if (hasLocale) {
                java.util.Locale locale = java.util.Locale.forLanguageTag(tag);
                java.util.Locale.setDefault(locale);
                configuration.setLocale(locale);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    android.os.LocaleList.setDefault(
                            android.os.LocaleList.forLanguageTags(tag));
                }
            }
            if (intent.hasExtra(ExtensionRuntimeInfo.EXTRA_NIGHT_MODE)) {
                int night = dark
                        ? android.content.res.Configuration.UI_MODE_NIGHT_YES
                        : android.content.res.Configuration.UI_MODE_NIGHT_NO;
                configuration.uiMode =
                        (configuration.uiMode
                                & ~android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                        | night;
            }
            getResources().updateConfiguration(
                    configuration, getResources().getDisplayMetrics());
            Log.i(TAG, "Host configuration applied: locale="
                    + (hasLocale ? tag : "system") + " dark=" + dark);
        } catch (Throwable t) {
            Log.w(TAG, "Could not apply host locale/theme", t);
        }
    }

    /**
     * Starts the one native runtime this process owns. Must run on the UI
     * thread: the JNI entry point asserts the Chromium UI thread.
     */
    private void startNativeRuntime(String extensionDirectory, String g4Directory) {
        if (mNativeStartRequested) {
            return;
        }
        mNativeStartRequested = true;
        String status =
                ExtensionRuntimeServiceJni.get()
                        .nativeStart(extensionDirectory, g4Directory);
        Log.i(TAG, "nativeStart: " + status);
    }

    @Override
    public void onDestroy() {
        sInstance = null;
        ExtensionRuntimeServiceJni.get().nativeStop();
        Log.i(TAG, "nativeStop");
        super.onDestroy();
    }

    // UI thread only. A replacement Chrome session cannot answer an old request.
    private IpcPeer mPromptPeer;
    private long mPromptGeneration;
    private String mPromptId;

    static String installSession(IpcPeer peer) throws IpcException {
        ExtensionRuntimeService owner = sInstance;
        if (owner != null && peer == owner.authenticatedPeer("com.android.chrome")) {
            return peer.sessionId();
        }
        if (owner != null && peer == owner.authenticatedPeer("dev.cem.ipcdriver")) return "";
        throw new IpcException(IpcException.Code.SESSION_INVALID, "installer disconnected");
    }

    @CalledByNative
    private static void onToolbarChanged() {
        ExtensionRuntimeService owner = sInstance;
        if (owner == null) return;
        IpcPeer peer = owner.authenticatedPeer("com.android.chrome");
        if (peer == null) return;
        try {
            peer.publishEvent(CapabilityIds.EVENT_TOOLBAR_CHANGED, java.util.Collections.emptyMap());
        } catch (RuntimeException disconnected) {
            // A new session reads ExtensionPrefs during attachment.
            Log.w(TAG, "toolbar update unavailable");
        }
    }

    @CalledByNative
    private static boolean onExtensionPrompt(@JniType("std::string") String session,
            @JniType("std::string") String id, @JniType("std::string") String payload) {
        ExtensionRuntimeService owner = sInstance;
        if (owner == null || id.isEmpty()) return false;
        IpcPeer peer = owner.authenticatedPeer("com.android.chrome");
        if (peer == null || (!session.isEmpty() && !session.equals(peer.sessionId()))) {
            return false;
        }
        try {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("request_id", id);
            data.put("prompt", Json.parse(payload));
            owner.mPromptPeer = peer;
            owner.mPromptGeneration = peer.generation();
            owner.mPromptId = id;
            return peer.publishEvent(CapabilityIds.EVENT_EXTENSION_PROMPT, data);
        } catch (RuntimeException error) {
            return false;
        }
    }

    /**
     * Native half of the page history/identity seam. ChromorphPopup reports
     * every committed main-frame navigation of a remotely presented page
     * (the chrome://extensions management page and extension action popups):
     * the stable NavigationEntry unique id, the controller position, and
     * whether the commit was a same-document entry, an in-place replacement
     * (replaceState) or a reload. The event also carries the page's new
     * document generation so the host aligns IME/AX invalidation by value.
     *
     * <p>Official Chrome's tab aligns its own navigation entries to these ids;
     * URL equality is never used as entry identity. The event is dropped when
     * no host is subscribed; the page itself keeps working (the host simply
     * has no entry to mirror).
     */
    @CalledByNative
    private static void onPageNavigation(
            @JniType("std::string") String popupId,
            @JniType("std::string") String url,
            long entryId,
            int entryIndex,
            int entryCount,
            boolean sameDocument,
            boolean replaced,
            boolean reload) {
        ExtensionRuntimeService service = sInstance;
        if (service == null || popupId == null || popupId.isEmpty()
                || url == null || url.isEmpty()) {
            return;
        }
        // The runtime half of the identity contract: the page's document
        // generation advances before any later interaction request is served,
        // so a write produced against the previous document is rejected here
        // instead of running against the new one. The same commit is published
        // to the host, whose own generation advances to match.
        long documentGeneration = -1;
        try {
            if (service.mExtensionRuntime != null) {
                documentGeneration =
                        service.mExtensionRuntime.onPageDocumentCommitted(
                                popupId, sameDocument);
            }
        } catch (Throwable t) {
            Log.w(TAG, "page document generation update failed: " + t);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("popup_id", popupId);
        data.put("url", url);
        data.put("entry_id", entryId);
        data.put("entry_index", entryIndex);
        data.put("entry_count", entryCount);
        data.put("same_document", sameDocument);
        data.put("replaced", replaced);
        data.put("reload", reload);
        if (documentGeneration >= 0) {
            data.put("document_generation", documentGeneration);
        }
        service.publishEvent(
                CapabilityIds.EVENT_EXTENSIONS_PAGE_NAVIGATION, data);
    }

    /**
     * Publishes one structured interaction event for a remote page: IME
     * show/hide/restart requests and text/selection/composition changes.
     *
     * <p>The data comes from the page's real ImeAdapter wrapper
     * ({@link RemotePagePeer}); it is never synthesized from loader input.
     * Events are dropped when no host is subscribed, and the page keeps
     * working with its own adapter state.
     */
    static void publishPageInteraction(Map<String, Object> data) {
        ExtensionRuntimeService service = sInstance;
        if (service == null || data == null) {
            return;
        }
        service.publishEvent(
                CapabilityIds.EVENT_EXTENSIONS_PAGE_INTERACTION, data);
    }

    @Override
    protected void dump(FileDescriptor fd, PrintWriter writer, String[] args) {
        writer.println(ExtensionRuntimeServiceJni.get().nativeStatus());
    }

    private Notification buildForegroundNotification() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel =
                    new NotificationChannel(
                            CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW);
            manager.createNotificationChannel(channel);
            return new Notification.Builder(this, CHANNEL_ID)
                    .setContentTitle(CHANNEL_NAME)
                    .setContentText("Extension subsystem is running")
                    .setSmallIcon(android.R.drawable.stat_notify_sync)
                    .setOngoing(true)
                    .build();
        }
        return new Notification.Builder(this)
                .setContentTitle(CHANNEL_NAME)
                .setContentText("Extension subsystem is running")
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setOngoing(true)
                .build();
    }

    private static void writeSmokeExtension(File directory) throws IOException {
        if (!directory.exists() && !directory.mkdirs()) {
            throw new IOException("Cannot create " + directory);
        }
        File manifest = new File(directory, "manifest.json");
        String json =
                "{\n"
                        + "  \"manifest_version\": 3,\n"
                        + "  \"name\": \"Chromorph G3 Smoke\",\n"
                        + "  \"version\": \"1.0.0\",\n"
                        + "  \"description\": \"Minimal MV3 extension loaded by the Chromorph"
                        + " native extension runtime.\",\n"
                        + "  \"permissions\": [\"storage\"]\n"
                        + "}\n";
        writeFile(manifest, json);
    }

    private static void writeG4Extension(File directory) throws IOException {
        if (!directory.exists() && !directory.mkdirs()) {
            throw new IOException("Cannot create " + directory);
        }
        String manifest =
                "{\n"
                        + "  \"manifest_version\": 3,\n"
                        + "  \"name\": \"Chromorph G4 Runtime Probe\",\n"
                        + "  \"version\": \"1.0.0\",\n"
                        + "  \"description\": \"MV3 service worker with storage and static"
                        + " declarativeNetRequest rules for the native extension runtime.\",\n"
                        + "  \"background\": {\"service_worker\": \"background.js\"},\n"
                        + "  \"permissions\": [\"storage\", \"declarativeNetRequest\"],\n"
                        + "  \"declarative_net_request\": {\n"
                        + "    \"rule_resources\": [\n"
                        + "      {\"id\": \"g4_static_rules\", \"enabled\": true,"
                        + " \"path\": \"rules.json\"}\n"
                        + "    ]\n"
                        + "  }\n"
                        + "}\n";
        writeFile(new File(directory, "manifest.json"), manifest);

        String rules =
                "[\n"
                        + "  {\n"
                        + "    \"id\": 1,\n"
                        + "    \"priority\": 1,\n"
                        + "    \"action\": {\"type\": \"block\"},\n"
                        + "    \"condition\": {\n"
                        + "      \"urlFilter\": \"||g4-blocked.example/\",\n"
                        + "      \"resourceTypes\": [\"main_frame\"]\n"
                        + "    }\n"
                        + "  },\n"
                        + "  {\n"
                        + "    \"id\": 2,\n"
                        + "    \"priority\": 1,\n"
                        + "    \"action\": {\"type\": \"allow\"},\n"
                        + "    \"condition\": {\n"
                        + "      \"urlFilter\": \"||g4-allowed.example/\",\n"
                        + "      \"resourceTypes\": [\"main_frame\"]\n"
                        + "    }\n"
                        + "  }\n"
                        + "]\n";
        writeFile(new File(directory, "rules.json"), rules);

        String background =
                "// Chromorph G4 probe: exercises the MV3 service worker, storage.local\n"
                        + "// and declarativeNetRequest static rules from the native runtime.\n"
                        + "const RUN_KEY = \"g4_sw_starts\";\n"
                        + "const NONCE_KEY = \"g4_install_nonce\";\n"
                        + "\n"
                        + "async function probe(tag) {\n"
                        + "  const stored = await chrome.storage.local.get([RUN_KEY, NONCE_KEY]);\n"
                        + "  const starts = (stored[RUN_KEY] || 0) + 1;\n"
                        + "  const nonce = stored[NONCE_KEY] ||\n"
                        + "      `${Date.now().toString(36)}-${Math.random().toString(36).slice(2)}`;\n"
                        + "  await chrome.storage.local.set({[RUN_KEY]: starts, [NONCE_KEY]: nonce});\n"
                        + "  let rulesets = null;\n"
                        + "  try {\n"
                        + "    rulesets = await chrome.declarativeNetRequest.getEnabledRulesets();\n"
                        + "  } catch (e) {\n"
                        + "    rulesets = `error: ${e.message}`;\n"
                        + "  }\n"
                        + "  console.log(`CHROMORPH_G4 ${tag} starts=${starts} nonce=${nonce}"
                        + " rulesets=${JSON.stringify(rulesets)}`);\n"
                        + "}\n"
                        + "\n"
                        + "chrome.runtime.onInstalled.addListener((details) => probe(`installed:${details.reason}`));\n"
                        + "chrome.runtime.onStartup.addListener(() => probe(\"startup\"));\n"
                        + "probe(\"worker-start\");\n";
        writeFile(new File(directory, "background.js"), background);
    }

    private static void writeFile(File file, String contents) throws IOException {
        try (FileOutputStream stream = new FileOutputStream(file);
                OutputStreamWriter writer =
                        new OutputStreamWriter(stream, StandardCharsets.UTF_8)) {
            writer.write(contents);
        }
    }

    /** The acceptance driver is never a source of Chrome tab data. */
    @CalledByNative
    private static boolean requestHostTabs(long requestId, int framesFor) {
        Map<String, Object> params = new LinkedHashMap<>();
        if (framesFor >= 0) {
            params.put("framesFor", framesFor);
            // Old hosts reject additional fields. Never assume the primary
            // renderer owns a child when the two APKs disagree.
            params.put("frameProcesses", true);
        }
        return requestTabOperation(requestId, CapabilityIds.HOST_TAB_SNAPSHOT, params);
    }

    @CalledByNative
    private static boolean createHostTab(long requestId, @JniType("std::string") String ticket,
                                         int opener, int window, int position) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("ticket", ticket);
        params.put("opener", opener);
        params.put("window", window);
        // Older hosts reject additional grant fields. Never silently drop an index.
        if (position >= 0) params.put("index", position);
        return requestTabOperation(requestId, CapabilityIds.HOST_EXTENSION_TAB_CREATE, params);
    }

    private static boolean requestTabOperation(long requestId, String method,
                                               Map<String, Object> params) {
        ExtensionRuntimeService owner = sInstance;
        if (owner == null) return false;
        return owner.issueTabOperation(requestId, method, params, null, 0);
    }

    private boolean issueTabOperation(long requestId, String method, Map<String, Object> params,
                                      IpcPeer original, long originalGeneration) {
        IpcPeer host = authenticatedPeer("com.android.chrome");
        if (original != null && (host != original || host.generation() != originalGeneration)) {
            return false;
        }
        boolean startupRead = CapabilityIds.HOST_TAB_SNAPSHOT.equals(method) && params.isEmpty()
                && android.os.SystemClock.uptimeMillis() < mInitialTabDeadline;
        if (host == null) {
            if (!startupRead || mTabHostSeen) {
                Log.w(TAG, "No authenticated Chrome for tab operation");
                return false;
            }
            return retryInitialSnapshot(requestId, method, params, null, 0);
        }
        mTabHostSeen = true;
        ExtensionRuntimeService owner = this;
        long generation = host.generation();
        android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
        try {
            host.request(method, params, 2500,
                    new IpcPeer.Callback() {
                        @Override
                        public void onResponse(Map<String, Object> result) {
                            ui.post(() -> {
                                if (sInstance != owner) return;
                                boolean valid = host == owner.authenticatedPeer("com.android.chrome")
                                        && host.generation() == generation;
                                ExtensionRuntimeServiceJni.get().nativeHostTabs(requestId,
                                        valid && result != null ? Json.write(result) : "");
                            });
                        }

                        @Override
                        public void onFailure(IpcException error) {
                            Log.w(TAG, "Host tab operation unavailable: " + error.code);
                            if (startupRead && error.code == IpcException.Code.NOT_AVAILABLE
                                    && retryInitialSnapshot(requestId, method, params,
                                                            host, generation)) return;
                            onResponse(null);
                        }
                    });
            return true;
        } catch (IpcException error) {
            Log.w(TAG, "Cannot issue host tab operation: " + error.code);
            return false;
        }
    }

    private boolean retryInitialSnapshot(long requestId, String method, Map<String, Object> params,
                                         IpcPeer original, long generation) {
        return new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
            if (sInstance != this) return;
            if (android.os.SystemClock.uptimeMillis() >= mInitialTabDeadline
                    || !issueTabOperation(requestId, method, params, original, generation)) {
                ExtensionRuntimeServiceJni.get().nativeHostTabs(requestId, "");
            }
        }, 100);
    }

    @NativeMethods
    interface Natives {
        void nativeHostTabs(long requestId, @JniType("std::string") String result);

        @JniType("std::string")
        String nativeStart(
                @JniType("std::string") String extensionDirectory,
                @JniType("std::string") String g4ExtensionDirectory);

        @JniType("std::string")
        String nativeStatus();

        @JniType("std::string")
        String nativeListExtensions();

        @JniType("std::string")
        String nativeGetExtension(@JniType("std::string") String id);

        @JniType("std::string")
        String nativeManagementState();

        @JniType("std::string")
        String nativeInstallUnpacked(@JniType("std::string") String path);

        @JniType("std::string")
        String nativeInstallCrx(@JniType("std::string") String path,
                                @JniType("std::string") String session);

        void nativeResolvePrompt(@JniType("std::string") String id, boolean accepted);

        @JniType("std::string")
        String nativeUninstall(@JniType("std::string") String id);

        @JniType("std::string")
        String nativeSetEnabled(
                @JniType("std::string") String id, boolean enabled);

        @JniType("std::string")
        String nativeReload(@JniType("std::string") String id);

        @JniType("std::string")
        String nativeStorage(@JniType("std::string") String request);

        @JniType("std::string")
        String nativeAction(@JniType("std::string") String request);

        // The upstream extensions menu view model (ExtensionsMenuViewModel)
        // computed over the runtime's registry, permissions manager and action
        // manager. See engine.extensions.menu in NativeExtensionEngineRuntime.
        @JniType("std::string")
        String nativeExtensionMenu(@JniType("std::string") String request);

        @JniType("std::string")
        String nativeDispatchEvent(@JniType("std::string") String request);

        @JniType("std::string")
        String nativeBroadcastEvent(@JniType("std::string") String request);

        @JniType("std::string")
        String nativeRuntimeMessage(@JniType("std::string") String request);

        @JniType("std::string")
        String nativeContentExchange(@JniType("std::string") String request);

        @JniType("std::string")
        String nativeDnrEvaluate(@JniType("std::string") String request);

        @JniType("std::string")
        String nativePopupCreate(
                @JniType("std::string") String popupId,
                @JniType("std::string") String extensionId,
                @JniType("ui::WindowAndroid*") WindowAndroid windowAndroid);

        // Creates the chrome://extensions management page in this runtime.
        // It shares the popup WebContents+Compositor host (surface/input
        // transfer uses the same transactions) but has no extension id and
        // no document auto-resize.
        @JniType("std::string")
        String nativePopupCreatePage(
                @JniType("std::string") String popupId,
                @JniType("ui::WindowAndroid*") WindowAndroid windowAndroid,
                @JniType("std::string") String url,
                @JniType("std::string") String ticket);

        @JniType("content::WebContents*")
        WebContents nativePopupWebContents(@JniType("std::string") String popupId);

        boolean nativePopupLoad(@JniType("std::string") String popupId);

        // Navigates the management page WebContents to the route the host
        // selected. entryId is the runtime NavigationEntry unique id mapped
        // to the host entry, or a negative value when the URL is a new
        // document. Refused for action popups.
        boolean nativePopupNavigatePage(
                @JniType("std::string") String popupId,
                @JniType("std::string") String url,
                long entryId);

        // Reloads the management page's current navigation (the host tab's
        // refresh). Refused for action popups.
        boolean nativePopupReload(@JniType("std::string") String popupId);

        boolean nativePopupAttachSurface(
                @JniType("std::string") String popupId,
                Surface surface,
                int width,
                int height);

        boolean nativePopupDetachSurface(@JniType("std::string") String popupId);

        void nativePopupResize(
                @JniType("std::string") String popupId, int width, int height);

        @JniType("std::string")
        String nativePopupState(@JniType("std::string") String popupId);

        void nativePopupDestroy(@JniType("std::string") String popupId);

        void nativeStop();
    }
}
