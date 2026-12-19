// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.chromorph.extension_runtime;

import org.cem.loader.ipc.IpcException;
import org.cem.loader.ipc.Wire;
import org.cem.loader.ui.CrxUploadPacer;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.Random;

/** A stand-in for the installer observes bytes only. Native signature checks run on device. */
public final class CrxUploadTest {
    private final File root = Files.createTempDirectory("crx-test").toFile();
    private final byte[] bytes = new byte[12 * CrxUpload.CHUNK + 567];
    private final String digest;
    private int installs;

    private CrxUploadTest() throws Exception {
        new Random(42).nextBytes(bytes);
        digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    public static void main(String[] args) throws Exception {
        pacing();
        CrxUploadTest test = new CrxUploadTest();
        try {
            test.run();
            System.out.println("CRX transfer integrity, ordering and session isolation passed");
        } finally {
            Files.delete(test.root.toPath());
        }
    }

    private static void pacing() throws Exception {
        long[] time = {0};
        int[] calls = {0};
        CrxUploadPacer pacer = new CrxUploadPacer(ms -> time[0] += ms);
        for (int i = 0; i < 332; i++) {
            int expected = i;
            int actual = pacer.append(() -> {
                if (++calls[0] == 200) throw new IpcException(IpcException.Code.RATE_LIMITED, "");
                return expected;
            });
            if (actual != expected) throw new AssertionError("wrong chunk");
        }
        if (calls[0] != 333 || time[0] != 4320) throw new AssertionError("unpaced upload");
        for (IpcException.Code code : IpcException.Code.values()) {
            calls[0] = 0;
            try {
                pacer.append(() -> {
                    ++calls[0];
                    throw new IpcException(code, "");
                });
                throw new AssertionError("reported success on failure");
            } catch (IpcException expected) {
                // Only one retry remains across the entire upload.
                if (expected.code != code ||
                        calls[0] != (code == IpcException.Code.RATE_LIMITED ? 2 : 1)) {
                    throw new AssertionError("unexpected replay: " + code);
                }
            }
        }
    }

    private Map<String, Object> send(CrxUpload upload, Map<String, Object> op, boolean cancel)
            throws IpcException {
        return upload.handle(root, op, () -> cancel, false, path -> {
            try {
                if (!Arrays.equals(bytes, Files.readAllBytes(Path.of(path)))) {
                    throw new AssertionError("different installer input");
                }
                Files.delete(Path.of(path));
                ++installs;
                return Map.of("ok", true);
            } catch (java.io.IOException e) {
                throw new AssertionError(e);
            }
        });
    }

    private void reject(CrxUpload upload, Map<String, Object> op, IpcException.Code expected)
            throws Exception {
        try {
            send(upload, op, expected == IpcException.Code.CANCELLED);
            throw new AssertionError("accepted invalid transfer");
        } catch (IpcException failure) {
            if (failure.code != expected) throw failure;
        }
    }

    private Map<String, Object> begin(int size, String hash) {
        return Map.of("crx_upload", "begin", "size", size, "sha256", hash);
    }

    private Map<String, Object> append(Object id, int start) {
        byte[] slice = Arrays.copyOfRange(bytes, start, Math.min(bytes.length, start + CrxUpload.CHUNK));
        String encoded = Base64.getEncoder().encodeToString(slice);
        if (encoded.length() + 1024 >= Wire.MAX_PAYLOAD) throw new AssertionError("frame too large");
        return Map.of("crx_upload", "append", "upload_id", id, "data", encoded, "offset", start);
    }

    private void run() throws Exception {
        CrxUpload peer = new CrxUpload();
        IpcException.Code invalid = IpcException.Code.INVALID_ARGUMENT;
        Map<String, Object> valid = begin(bytes.length, digest);
        reject(peer, begin(0, digest), invalid);
        reject(peer, begin(CrxUpload.MAX_BYTES + 1, digest), invalid);
        long available = 3L * Wire.CRX_MENU_LIMIT;
        if (!Wire.fitsCrxStaging(Wire.CRX_MENU_LIMIT, available, true)
                || Wire.fitsCrxStaging(Wire.CRX_MENU_LIMIT, available, false)
                || Wire.fitsCrxStaging(Wire.CRX_MENU_LIMIT, available - 1, true)
                || Wire.fitsCrxStaging(Wire.CRX_MENU_LIMIT + 1L, available, true)
                || Wire.fitsCrxStaging(Long.MAX_VALUE, Long.MAX_VALUE, true)
                || Wire.fitsCrxStaging(0, available, true)) {
            throw new AssertionError("invalid staging budget");
        }
        reject(peer, begin(1, "bad"), invalid);
        reject(peer, Map.of("path", "/tmp", "crx_upload", "begin"), invalid);
        Object id = send(peer, valid, false).get("upload_id");
        reject(peer, valid, IpcException.Code.BACKPRESSURE);
        reject(new CrxUpload(), append(id, 0), invalid);
        send(peer, append(id, 0), false);
        reject(peer, append(id, 0), invalid);
        reject(peer, append(id, CrxUpload.CHUNK), invalid);
        id = send(peer, valid, false).get("upload_id");
        reject(peer, Map.of("crx_upload", "finish", "upload_id", id), invalid);
        id = send(peer, valid, false).get("upload_id");
        reject(peer, append(id, 0), IpcException.Code.CANCELLED);
        id = send(peer, valid, false).get("upload_id");
        send(peer, Map.of("crx_upload", "abort", "upload_id", id), false);
        for (String hash : new String[]{"0".repeat(64), digest}) {
            id = send(peer, begin(bytes.length, hash), false).get("upload_id");
            for (int i = 0; i < bytes.length; i += CrxUpload.CHUNK) {
                Map<String, Object> state = send(peer, append(id, i), false);
                if (!state.get("offset").equals(Math.min(i + CrxUpload.CHUNK, bytes.length))) {
                    throw new AssertionError("wrong offset");
                }
            }
            Map<String, Object> done = Map.of("crx_upload", "finish", "upload_id", id);
            if (hash.equals(digest)) send(peer, done, false);
            reject(peer, done, invalid);
        }
        if (installs != 1) throw new AssertionError("installer invoked incorrectly");
        send(peer, valid, false);
        peer.close();
        reject(peer, valid, IpcException.Code.SESSION_INVALID);
    }
}
