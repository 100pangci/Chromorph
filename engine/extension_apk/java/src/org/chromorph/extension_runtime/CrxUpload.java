// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.chromorph.extension_runtime;

import org.cem.loader.ipc.IpcException;
import org.cem.loader.ipc.IpcPeer;
import org.cem.loader.ipc.Wire;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * One bounded, sequential file transfer per authenticated IPC peer.
 * The checksum binds transport bytes only. The native CrxInstaller remains
 * responsible for all signature, manifest, permission and install decisions.
 */
final class CrxUpload {
    static final int CHUNK = Wire.CRX_CHUNK;
    static final int MAX_BYTES = Wire.CRX_LEGACY_LIMIT;
    private static final long TTL = TimeUnit.MINUTES.toNanos(2);

    interface Installer {
        Map<String, Object> install(String path) throws IpcException;
    }

    private boolean closed;
    private File file;
    private String id;
    private int size;
    private int position;
    private String expected;
    private MessageDigest digest;
    private long started;

    Map<String, Object> handle(File root, Map<String, Object> params,
                               IpcPeer.CancelToken token, boolean menu, Installer installer)
            throws IpcException {
        final File complete;
        synchronized (this) {
            if (closed) throw new IpcException(IpcException.Code.SESSION_INVALID,
                    "CRX transfer peer closed");
            if (file != null && System.nanoTime() - started >= TTL) discard();
            if (params.containsKey("path") || params.containsKey("crx")
                    || params.containsKey("zip")) throw invalid("mixed install formats");
            Object op = params.get("crx_upload");
            if ("begin".equals(op)) {
                if (file != null) throw new IpcException(IpcException.Code.BACKPRESSURE,
                        "one CRX transfer is already in progress");
                long length = integer(params.get("size"));
                Object sha = params.get("sha256");
                if (!Wire.fitsCrxStaging(length, root.getUsableSpace(), menu)
                        || !(sha instanceof String)
                        || !((String) sha).matches("[0-9a-f]{64}")) {
                    throw invalid("invalid CRX length or SHA-256");
                }
                try {
                    digest = MessageDigest.getInstance("SHA-256");
                    file = File.createTempFile("upload-", ".crx", root);
                } catch (IOException | NoSuchAlgorithmException e) {
                    throw new IpcException(IpcException.Code.INTERNAL,
                            "cannot initialize CRX transfer", e);
                }
                started = System.nanoTime();
                id = UUID.randomUUID().toString();
                expected = (String) sha;
                size = (int) length;
                position = 0;
                return progress();
            }
            if (file == null || !id.equals(params.get("upload_id"))) {
                throw invalid("unknown or expired CRX transfer");
            }
            try {
                if ("abort".equals(op)) {
                    discard();
                    return java.util.Collections.singletonMap("aborted", true);
                }
                if (token.isCancelled()) throw new IpcException(
                        IpcException.Code.CANCELLED, "cancelled CRX transfer");
                if ("append".equals(op)) {
                    if (integer(params.get("offset")) != position) {
                        throw invalid("out-of-order CRX chunk");
                    }
                    Object data = params.get("data");
                    if (!(data instanceof String) || ((String) data).length() > CHUNK / 3 * 4) {
                        throw invalid("invalid CRX chunk size");
                    }
                    byte[] bytes;
                    try {
                        bytes = Base64.getDecoder().decode((String) data);
                    } catch (IllegalArgumentException e) {
                        throw invalid("invalid CRX chunk encoding");
                    }
                    if (bytes.length != Math.min(CHUNK, size - position) || bytes.length == 0) {
                        throw invalid("invalid CRX chunk length");
                    }
                    try (FileOutputStream out = new FileOutputStream(file, true)) {
                        out.write(bytes);
                    }
                    digest.update(bytes);
                    position += bytes.length;
                    return progress();
                }
                if (!"finish".equals(op) || position != size || file.length() != size) {
                    throw invalid("incomplete CRX transfer");
                }
                StringBuilder hex = new StringBuilder(64);
                for (byte b : digest.digest()) {
                    hex.append(Character.forDigit((b >>> 4) & 15, 16));
                    hex.append(Character.forDigit(b & 15, 16));
                }
                if (!expected.contentEquals(hex)) throw invalid("CRX transfer digest mismatch");
                complete = file;
                file = null; // Ownership passes to installCrxFile, including asynchronous timeout.
            } catch (IOException e) {
                discard();
                throw new IpcException(IpcException.Code.INTERNAL, "cannot stage CRX chunk", e);
            } catch (IpcException e) {
                discard();
                throw e;
            }
        }
        // Do not hold the peer's teardown lock across native UI-thread work.
        return installer.install(complete.getAbsolutePath());
    }

    private static long integer(Object value) throws IpcException {
        if (!(value instanceof Long) && !(value instanceof Integer)) {
            throw invalid("CRX size and offsets must be integers");
        }
        return ((Number) value).longValue();
    }

    private static IpcException invalid(String reason) {
        return new IpcException(IpcException.Code.INVALID_ARGUMENT, reason);
    }

    private Map<String, Object> progress() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("upload_id", id);
        result.put("offset", position);
        result.put("chunk_size", CHUNK);
        return result;
    }

    private void discard() {
        if (file != null) {
            // Startup/next-install stale staging cleanup retries failed deletes.
            file.delete();
            file = null;
        }
    }

    synchronized void close() {
        closed = true;
        discard();
    }
}
