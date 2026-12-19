// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.nativebridge;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Arrays;
import java.util.Comparator;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Exercises real ZIP streams and replacement of an earlier installation. */
public final class ModuleNativeLibraryTest {
    private static final String ABI = "arm64-v8a";

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("cem-native-");
        try {
            Path dir = Files.createDirectories(root.resolve("cem/native"));
            Path target = dir.resolve("libcem_loader-" + ABI + ".so");
            Path apk = root.resolve("module.apk");
            byte[] bytes = new byte[100000];
            Arrays.fill(bytes, (byte) 37);
            Files.write(target, new byte[]{1});  // writable file from an older build
            writeApk(apk, bytes);
            File lib = ModuleNativeLibrary.LOADER.extract(root.toFile(), apk.toString(), ABI);
            require(lib.toPath().equals(target) && Arrays.equals(bytes, Files.readAllBytes(target)));
            readOnly(lib);
            File probe = ModuleNativeLibrary.HOST_PROBE.extract(root.toFile(), apk.toString(), ABI);
            require(!lib.equals(probe) && probe.length() == 3);
            readOnly(probe);

            // The Android filesystem can atomically replace read-only targets.
            // Windows refuses replacement or deletion of read-only files.
            if (File.separatorChar == '/') {
                bytes[0]++;
                writeApk(apk, bytes);
                readOnly(ModuleNativeLibrary.LOADER.extract(root.toFile(), apk.toString(), ABI));
                require(Arrays.equals(bytes, Files.readAllBytes(target)));

                // A stored entry stays readable after payload corruption. Check
                // the CRC rejection after the extractor has written its temp file.
                byte[] damaged = Files.readAllBytes(apk);
                damaged[damaged.length / 2] ^= 1;
                Files.write(apk, damaged);
                require(reject(root, apk, ABI).getMessage().contains("corrupt"));
            }
            reject(root, apk, "x86");
            reject(root, apk, "../arm64-v8a");
            writeApk(apk, new byte[0]);
            reject(root, apk, ABI);
            require(Arrays.equals(bytes, Files.readAllBytes(target)));
            try (var files = Files.list(dir)) {
                require(files.count() == 2);
            }
            System.out.println("Both libraries read-only; replacement and rejected inputs OK");
        } finally {
            try (var files = Files.walk(root)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toArray(Path[]::new)) {
                    if (File.separatorChar != '/') file.toFile().setWritable(true);
                    Files.delete(file);
                }
            }
        }
    }

    private static void writeApk(Path apk, byte[] bytes) throws IOException {
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(apk))) {
            ZipEntry loader = new ZipEntry("lib/" + ABI + "/libcem_loader.so");
            CRC32 crc = new CRC32();
            crc.update(bytes);
            loader.setMethod(ZipEntry.STORED);
            loader.setSize(bytes.length);
            loader.setCrc(crc.getValue());
            out.putNextEntry(loader);
            out.write(bytes);
            out.putNextEntry(new ZipEntry("lib/" + ABI + "/libcem_host_probe.so"));
            out.write(new byte[]{2, 3, 4});
        }
    }

    private static IOException reject(Path root, Path apk, String abi) {
        try {
            ModuleNativeLibrary.LOADER.extract(root.toFile(), apk.toString(), abi);
            throw new AssertionError("accepted invalid native library entry");
        } catch (IOException expected) {
            return expected;
        }
    }

    private static void readOnly(File file) throws IOException {
        require(file.isFile() && file.canRead());
        if (File.separatorChar == '/') {
            for (PosixFilePermission mode : Files.getPosixFilePermissions(file.toPath())) {
                require(!mode.name().endsWith("_WRITE"));
            }
        } else {
            require(!file.canWrite());
        }
    }

    private static void require(boolean condition) {
        if (!condition) throw new AssertionError("native staging contract failed");
    }
}
