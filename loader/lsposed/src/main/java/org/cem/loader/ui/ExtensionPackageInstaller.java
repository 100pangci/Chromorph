// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later
package org.cem.loader.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.cem.loader.R;
import org.cem.loader.capability.CapabilityIds;
import org.cem.loader.engine.HostAttachment;
import org.cem.loader.ipc.IpcException;
import org.cem.loader.ipc.IpcPeer;
import org.cem.loader.ipc.Wire;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/** Official Chrome owns the chooser, dialog window and all user decisions. */
final class ExtensionPackageInstaller {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private static final Set<Method> HOOKED = new HashSet<>();
    private static final int CHUNK = Wire.CRX_CHUNK;
    private static ExtensionPackageInstaller current;
    // The upstream installer can complete the file operation while the
    // separate permissions-increase confirmation is still on screen.
    private static ExtensionPackageInstaller approvedUpdate;
    private String updateId;
    private static AlertDialog visible;

    private final WeakReference<Activity> owner;
    private final Context resources;
    private final IpcPeer peer;
    private final long generation;
    private final int requestCode = 0x40000000 | new SecureRandom().nextInt(0x40000000);
    private boolean picking = true;
    private boolean declined;

    private ExtensionPackageInstaller(Activity activity, Context ui, IpcPeer peer) {
        owner = new WeakReference<>(activity);
        resources = ui;
        this.peer = peer;
        generation = peer.generation();
    }

    private boolean connected() {
        return peer == HostAttachment.peer() && peer.isActive() && peer.generation() == generation;
    }

    static void choose(Activity activity, Context ui) {
        IpcPeer peer = HostAttachment.peer();
        try {
            if (peer == null || !peer.isActive() || visible != null) throw new IOException();
            if (current != null && !current.picking && current.connected()) return;
            hookResult(activity.getClass());
            ExtensionPackageInstaller job = new ExtensionPackageInstaller(activity, ui, peer);
            approvedUpdate = null;
            current = job;
            Intent open = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    .setType("*/*");
            activity.startActivityForResult(open, job.requestCode);
        } catch (Throwable unavailable) {
            if (current != null && current.picking) current = null;
            Toast.makeText(activity, ui.getString(R.string.extension_package_error),
                    Toast.LENGTH_LONG).show();
        }
    }

    // Hook the most-derived implementation of the Android framework callback.
    // Other results, including those from another Activity, are left untouched.
    private static void hookResult(Class<?> type) throws ReflectiveOperationException {
        while (Activity.class.isAssignableFrom(type)) {
            Method method;
            try {
                method = type.getDeclaredMethod("onActivityResult",
                        int.class, int.class, Intent.class);
            } catch (NoSuchMethodException absent) {
                type = type.getSuperclass();
                continue;
            }
            if (HOOKED.contains(method)) return;
            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    ExtensionPackageInstaller job = current;
                    if (job == null || !job.picking || job.owner.get() != param.thisObject
                            || job.requestCode != (int) param.args[0]) return;
                    param.setResult(null);
                    job.picking = false;
                    Intent data = (Intent) param.args[2];
                    Uri uri = data == null ? null : data.getData();
                    if ((int) param.args[1] != Activity.RESULT_OK || uri == null
                            || !"content".equals(uri.getScheme()) || !job.connected()) {
                        current = null;
                        return;
                    }
                    Activity activity = (Activity) param.thisObject;
                    Context app = activity.getApplicationContext();
                    Toast.makeText(activity, job.resources.getString(R.string.extension_package_wait),
                            Toast.LENGTH_SHORT).show();
                    IO.execute(() -> job.transfer(app, uri));
                }
            });
            HOOKED.add(method);
            return;
        }
        throw new NoSuchMethodException();
    }

    private Map<String, Object> send(String op, String id, Map<String, Object> params)
            throws Exception {
        if (!connected()) throw new IOException();
        params.put("crx_upload", op);
        if (id != null) params.put("upload_id", id);
        return peer.requestBlocking(CapabilityIds.ENGINE_EXTENSION_INSTALL, params,
                "finish".equals(op) ? 36000 : 6000);
    }

    private void transfer(Context app, Uri uri) {
        File file = null;
        String id = null;
        String version = null;
        String stage = "read";
        try {
            // Read the provider once. The bytes hashed here are the only bytes uploaded.
            file = File.createTempFile("extension-", ".tmp", app.getCacheDir());
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[CHUNK];
            int size = 0;
            try (InputStream input = app.getContentResolver().openInputStream(uri);
                 FileOutputStream out = new FileOutputStream(file)) {
                if (input == null) throw new IOException();
                for (int n; (n = input.read(buffer)) != -1; ) {
                    if (n <= 0 || !connected()) throw new IOException();
                    if (size + n > Wire.CRX_LEGACY_LIMIT
                            && !Wire.fitsCrxStaging(
                                    (long) size + n, file.getUsableSpace(), true)) {
                        throw new IOException("CRX staging limit");
                    }
                    digest.update(buffer, 0, n);
                    out.write(buffer, 0, n);
                    size += n;
                }
            }
            Map<String, Object> begin = new LinkedHashMap<>();
            begin.put("size", size);
            StringBuilder hash = new StringBuilder();
            for (byte b : digest.digest()) {
                hash.append(Character.forDigit((b >>> 4) & 15, 16));
                hash.append(Character.forDigit(b & 15, 16));
            }
            begin.put("sha256", hash.toString());
            stage = "begin";
            Map<String, Object> ack = send("begin", null, begin);
            id = (String) ack.get("upload_id");
            if (id == null || ((Number) ack.get("chunk_size")).intValue() != CHUNK) {
                throw new IOException();
            }
            stage = "append";
            final String transferId = id;
            CrxUploadPacer pacer = new CrxUploadPacer(Thread::sleep);
            try (FileInputStream input = new FileInputStream(file)) {
                for (int pos = 0; pos < size; ) {
                    int count = Math.min(buffer.length, size - pos);
                    for (int used = 0; used < count; ) {
                        int n = input.read(buffer, used, count - used);
                        if (n <= 0) throw new IOException();
                        used += n;
                    }
                    Map<String, Object> part = new LinkedHashMap<>();
                    part.put("offset", pos);
                    part.put("data", Base64.getEncoder().encodeToString(
                            count == CHUNK ? buffer : java.util.Arrays.copyOf(buffer, count)));
                    ack = pacer.append(() -> send("append", transferId, part));
                    pos += count;
                    if (!id.equals(ack.get("upload_id"))
                            || ((Number) ack.get("offset")).intValue() != pos) throw new IOException();
                }
            }
            stage = "finish";
            Map<String, Object> result = send("finish", id, new LinkedHashMap<>());
            id = null;
            if (Boolean.TRUE.equals(result.get("ok")) && connected()) {
                version = (String) result.get("version");
            }
        } catch (Exception failure) {
            // Never log the filename, provider URI, payload or remote details.
            android.util.Log.w("CEM", "Extension upload failed: " + stage + " " +
                    (failure instanceof IpcException ? ((IpcException) failure).code
                            : failure.getClass().getSimpleName()));
        } finally {
            if (file != null) file.delete();
            if (id != null) {
                try { send("abort", id, new LinkedHashMap<>()); } catch (Exception ignored) {}
            }
            String installed = version;
            MAIN.post(() -> {
                if (current != this) return;
                current = null;
                String message = installed != null
                        ? resources.getString(R.string.extension_package_done, installed)
                        : resources.getString(declined ? R.string.extension_package_cancelled
                                                       : R.string.extension_package_error);
                Toast.makeText(app, message, Toast.LENGTH_LONG).show();
            });
        }
    }

    static void prompt(IpcPeer peer, Map<String, Object> message) {
        long generation = peer.generation();
        Object id = message.get("request_id");
        if (!(id instanceof String)) return;
        MAIN.post(() -> present(peer, generation, (String) id, message, 30));
    }

    private static void present(IpcPeer peer, long generation, String id,
                                Map<String, Object> message, int remaining) {
        try {
            Map<?, ?> data = (Map<?, ?>) message.get("prompt");
            // Activity results precede window focus when returning from DocumentsUI.
            ExtensionPackageInstaller job = current;
            Activity activity = job == null ? null : job.owner.get();
            if (remaining > 0 && activity != null && !job.picking && job.connected()
                    && !"remove".equals(data.get("kind")) && !activity.hasWindowFocus()
                    && !activity.isFinishing() && !activity.isDestroyed()) {
                MAIN.postDelayed(() -> present(peer, generation, id, message, remaining - 1), 100);
                return;
            }
            show(peer, generation, id, data);
        } catch (RuntimeException invalid) {
            android.util.Log.w("CEM", "Extension prompt unavailable: " +
                    invalid.getClass().getSimpleName());
            answer(peer, generation, id, false);
        }
    }

    private static void answer(IpcPeer peer, long generation, String id, boolean accepted) {
        if (peer != HostAttachment.peer() || generation != peer.generation()) return;
        android.util.Log.i("CEM", "Extension prompt decision: " + accepted);
        Map<String, Object> reply = new LinkedHashMap<>();
        reply.put("request_id", id);
        reply.put("accepted", accepted);
        try {
            peer.request(CapabilityIds.ENGINE_EXTENSIONS_CONFIRM, reply, 3000,
                    new IpcPeer.Callback() {
                        @Override public void onResponse(Map<String, Object> result) {}
                        @Override public void onFailure(org.cem.loader.ipc.IpcException failure) {
                            android.util.Log.w("CEM", "Extension confirmation unavailable");
                        }
                    });
        } catch (org.cem.loader.ipc.IpcException disconnected) {
            android.util.Log.w("CEM", "Extension confirmation disconnected");
        }
    }

    private static void show(IpcPeer peer, long generation, String id, Map<?, ?> data) {
        Activity activity = ExtensionToolbarInjector.currentActivity();
        if (activity == null || !activity.hasWindowFocus() || visible != null
                || peer != HostAttachment.peer() || generation != peer.generation()) {
            answer(peer, generation, id, false);
            return;
        }
        String kind = (String) data.get("kind");
        boolean management = "remove".equals(kind) || "grant".equals(kind);
        boolean reenable = "reenable".equals(kind);
        ExtensionsTabPage manager = management ? ExtensionsTabGraft.visibleManager() : null;
        ExtensionPackageInstaller job = reenable ? approvedUpdate : current;
        if (management ? manager == null : job == null || job.picking || !job.connected()
                || job.owner.get() != activity) {
            answer(peer, generation, id, false);
            return;
        }
        int title;
        int button;
        switch (kind) {
            case "install":
                title = R.string.extension_package_install_title;
                button = R.string.extension_package_install;
                break;
            case "update":
                title = R.string.extension_package_update_title;
                button = R.string.extension_package_update;
                break;
            case "grant":
            case "reenable":
                title = R.string.extension_package_reenable_title;
                button = R.string.extension_package_reenable;
                break;
            case "remove":
                title = R.string.extension_package_remove_title;
                button = R.string.extension_package_remove;
                break;
            default:
                throw new IllegalArgumentException();
        }
        Context ui = ExtensionToolbarInjector.moduleContext(activity);
        LayoutInflater inflater = ModuleResourceContext.inflater(ui);
        View body = inflater.inflate(R.layout.extension_install_dialog, null, false);
        LinearLayout items = body.findViewById(R.id.permissions_container);
        TextView heading = body.findViewById(R.id.permissions_heading);
        List<?> extensions = (List<?>) data.get("items");
        if (extensions.isEmpty() || (!"remove".equals(kind) && extensions.size() != 1)) {
            throw new IllegalArgumentException();
        }
        String target = (String) ((Map<?, ?>) extensions.get(0)).get("id");
        if (target == null || (reenable && !target.equals(job.updateId))) {
            throw new IllegalArgumentException();
        }
        StringBuilder text = new StringBuilder();
        for (Object raw : extensions) {
            Map<?, ?> item = (Map<?, ?>) raw;
            String name = ((String) item.get("name")).replaceAll("[\\p{Cc}\\p{Cf}]", " ");
            if (text.length() > 0) text.append("\n\n");
            text.append(name).append("  ").append((String) item.get("version"))
                    .append("\n").append((String) item.get("id"));
            List<?> warnings = (List<?>) item.get("warnings");
            if (!warnings.isEmpty()) {
                text.append("\n\n").append(ui.getString(R.string.extension_package_permissions));
            }
            for (Object warning : warnings) {
                View row = inflater.inflate(R.layout.extension_install_dialog_permission_item,
                        items, false);
                ((TextView) row.findViewById(R.id.permission_item_text)).setText("• " + warning);
                items.addView(row);
            }
        }
        if ("update".equals(kind)) {
            text.append("\n\n").append(ui.getString(R.string.extension_package_update_warning));
        }
        heading.setText(text);
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(ui.getString(title)).setView(body)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(ui.getString(button), null).create();
        boolean[] approved = {false};
        dialog.setOnDismissListener(ignored -> {
            if (visible != dialog) return;
            visible = null;
            if (!management && !approved[0]) job.declined = true;
            if (approved[0] && "update".equals(kind)) {
                job.updateId = target;
                approvedUpdate = job;
            }
            if (reenable) approvedUpdate = null;
            answer(peer, generation, id, approved[0]);
        });
        dialog.show();
        android.util.Log.i("CEM", "Extension prompt displayed: " + kind);
        visible = dialog;
        View accept = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        accept.setFilterTouchesWhenObscured(true);
        accept.setEnabled(false);
        accept.postDelayed(() -> accept.setEnabled(true), 600);
        accept.setOnClickListener(v -> {
            approved[0] = activity == ExtensionToolbarInjector.currentActivity()
                    && dialog.getWindow().getDecorView().hasWindowFocus()
                    && (management ? manager == ExtensionsTabGraft.visibleManager()
                                   : (reenable ? approvedUpdate : current) == job && job.connected());
            dialog.dismiss();
        });
        MAIN.postDelayed(() -> {
            if (visible == dialog) dialog.dismiss();
        }, 20000);
    }
}
