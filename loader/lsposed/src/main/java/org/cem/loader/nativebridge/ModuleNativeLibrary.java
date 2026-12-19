// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.nativebridge;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** The two JNI libraries shipped by the LSPosed module, outside Chrome's library path. */
enum ModuleNativeLibrary {
    LOADER("libcem_loader"),
    HOST_PROBE("libcem_host_probe");

    private final String stem;

    ModuleNativeLibrary(String stem) {
        this.stem = stem;
    }

    String load(File filesDir, String apkPath, String abi) throws IOException {
        File library = extract(filesDir, apkPath, abi);
        if (!library.canRead() || library.canWrite()) {
            throw new IOException("expected a read-only " + stem);
        }
        System.load(library.getAbsolutePath());
        return library.getAbsolutePath();
    }

    File extract(File filesDir, String apkPath, String abi) throws IOException {
        if (filesDir == null || apkPath == null || !new File(apkPath).isAbsolute()) {
            throw new IOException("module APK or private files directory unavailable");
        }
        if (abi == null || !abi.matches("[A-Za-z0-9_-]+")) {
            throw new IOException("invalid module ABI");
        }
        try (ZipFile apk = new ZipFile(apkPath)) {
            ZipEntry entry = apk.getEntry("lib/" + abi + "/" + stem + ".so");
            if (entry == null && this == HOST_PROBE && "arm64-v8a".equals(abi)) {
                entry = apk.getEntry("lib/arm64/" + stem + ".so");
            }
            if (entry == null || entry.getSize() <= 0) {
                throw new IOException("missing or empty " + stem + " for " + abi);
            }

            Path dir = Files.createDirectories(new File(filesDir, "cem/native").toPath());
            Path target = dir.resolve(stem + "-" + abi + ".so");
            // Never truncate an existing (possibly mapped) library. Remove write
            // permission before copying the first byte, using only the open fd.
            Path tmp = Files.createTempFile(dir, stem, ".tmp");
            try {
                CRC32 crc = new CRC32();
                try (InputStream in = apk.getInputStream(entry);
                     OutputStream out = Files.newOutputStream(tmp, StandardOpenOption.WRITE,
                             LinkOption.NOFOLLOW_LINKS)) {
                    if (!tmp.toFile().setReadOnly()) {
                        throw new IOException("cannot make " + stem + " read-only");
                    }
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        out.write(buf, 0, n);
                        crc.update(buf, 0, n);
                    }
                }
                if (Files.size(tmp) != entry.getSize() || crc.getValue() != entry.getCrc()) {
                    throw new IOException("incomplete or corrupt " + stem);
                }
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
                return target.toFile();
            } finally {
                Files.deleteIfExists(tmp);
            }
        }
    }
}
