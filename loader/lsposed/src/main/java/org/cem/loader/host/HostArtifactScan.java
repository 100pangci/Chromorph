// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Offline and production checks of a single installed APK set. No Android calls. */
final class HostArtifactScan {
    private static final int ELF_PREFIX_LIMIT = 64 * 1024;
    private static final int DEX_HEADER_SIZE = 112;

    private HostArtifactScan() {}

    /**
     * A config split can have no DEX. A skipped or duplicate code entry could
     * conceal a second caller, so never combine a partial scan with other splits.
     */
    static List<HostDex> readDexes(File apk) throws IOException {
        Set<String> names = new HashSet<>();
        List<HostDex> dexes = new ArrayList<>();
        try (ZipFile zip = new ZipFile(apk)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!name.startsWith("classes") || !name.endsWith(".dex")) continue;
                if (!names.add(name)) {
                    throw new IOException("duplicate DEX entry");
                }
                try (DataInputStream in = new DataInputStream(zip.getInputStream(entry))) {
                    dexes.add(readSingleDex(in, entry.getSize()));
                }
            }
        }
        return dexes;
    }

    /**
     * Only accept standalone little-endian DEX images. Container DEX 041
     * can carry multiple logical files that the legacy parser would miss.
     * Check the same bytes we subsequently parse, before allocating the body.
     */
    static HostDex readSingleDex(DataInputStream in, long size) throws IOException {
        if (size <= DEX_HEADER_SIZE || size > HostDex.MAX_DEX_SIZE) {
            throw new IOException("invalid DEX size");
        }
        byte[] prefix = new byte[DEX_HEADER_SIZE];
        in.readFully(prefix);
        ByteBuffer header = ByteBuffer.wrap(prefix).order(ByteOrder.LITTLE_ENDIAN);
        String magic = new String(prefix, 0, 8, StandardCharsets.US_ASCII);
        switch (magic) {
            case "dex\n035\0":
            case "dex\n037\0":
            case "dex\n038\0":
            case "dex\n039\0":
            case "dex\n040\0":
                break;
            default:
                throw new IOException("unsupported DEX magic");
        }
        if (header.getInt(0x20) != size || header.getInt(0x24) != DEX_HEADER_SIZE ||
                header.getInt(0x28) != 0x12345678) {
            throw new IOException("unsupported DEX layout");
        }
        byte[] image = Arrays.copyOf(prefix, (int) size);
        in.readFully(image, prefix.length, image.length - prefix.length);
        HostDex dex = HostDex.fromBuffer(ByteBuffer.wrap(image));
        if (dex == null) throw new IOException("invalid DEX tables");
        return dex;
    }

    /**
     * The method_ids table also contains references. Require a unique actual
     * native declaration and a unique caller definition across *all* splits.
     * Even two callers with equal literals have ambiguous class ownership.
     */
    static int muxSwitch(List<HostDex> dexes, String callerClass, String callerName,
                         String callerSignature, String mux, String muxSignature) {
        HostDex caller = null;
        boolean declared = false;
        int callerOwners = 0;
        int proxyOwners = 0;
        for (HostDex dex : dexes) {
            callerOwners += dex.classDefinitionCount(callerClass);
            proxyOwners += dex.classDefinitionCount("LJ/N;");
            if (callerOwners > 1 || proxyOwners > 1) {
                return HostDex.AMBIGUOUS;
            }
            for (String[] method : dex.declaredMethods("LJ/N;")) {
                if (!mux.equals(method[0]) || !muxSignature.equals(method[1])) {
                    continue;
                }
                if (declared) {
                    return HostDex.AMBIGUOUS;
                }
                int flags = Integer.parseInt(method[2]);
                if (!Modifier.isStatic(flags) || !Modifier.isNative(flags)) {
                    return -1;
                }
                declared = true;
            }
            for (String[] method : dex.declaredMethods(callerClass)) {
                if (callerName.equals(method[0]) && callerSignature.equals(method[1])) {
                    if (caller != null) {
                        return HostDex.AMBIGUOUS;
                    }
                    caller = dex;
                }
            }
        }
        if (!declared || caller == null) {
            return -1;
        }
        return caller.findMuxSwitch(callerClass, callerName, callerSignature, mux, muxSignature);
    }

    /** No other ABI and no duplicate owner may supply this process's build ID. */
    static String buildId(List<File> apks, String abi) {
        String path = "lib/" + abi + "/libchrome.so";
        String found = null;
        for (File apk : apks) {
            try (ZipFile zip = new ZipFile(apk)) {
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    if (!path.equals(entry.getName())) {
                        continue;
                    }
                    if (found != null || entry.getSize() <= 0) {
                        return null;
                    }
                    try (InputStream in = zip.getInputStream(entry)) {
                        found = readBuildId(in, entry.getSize(), abi);
                    }
                    if (found == null || found.isEmpty()) {
                        return null;
                    }
                }
            } catch (IOException | RuntimeException unavailable) {
                // An unreadable split cannot be ruled out as another owner.
                return null;
            }
        }
        return found;
    }

    static String readBuildId(InputStream stream, long size, String abi) throws IOException {
        if (size < 64 || abi == null) {
            return null;
        }
        byte[] head = new byte[(int) Math.min(size, ELF_PREFIX_LIMIT)];
        new DataInputStream(stream).readFully(head);
        // Validate ELF class and machine, not just the archive path.
        int machine = (head[18] & 0xff) | ((head[19] & 0xff) << 8);
        boolean matches;
        switch (abi) {
            case "arm64-v8a": matches = head[4] == 2 && machine == 183; break;
            case "armeabi-v7a": matches = head[4] == 1 && machine == 40; break;
            case "x86_64": matches = head[4] == 2 && machine == 62; break;
            case "x86": matches = head[4] == 1 && machine == 3; break;
            default: return null;
        }
        return matches ? ElfNotes.buildId(head, head.length) : null;
    }
}
