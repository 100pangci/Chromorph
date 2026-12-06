// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;

/**
 * Reads the GNU build-id out of an ELF header, without loading the library.
 *
 * <p>The build id is what ties a native artifact to the exact binary it was
 * built from; the APK digest ties the Java surface to the exact package. The
 * engine gate needs both (docs/NATIVE_GRAFT.md §4). This class reads the note
 * segment from a bounded prefix of the file, so it never maps a 200+ MiB
 * library just to learn sixteen bytes.
 *
 * <p>Endianness comes from the ELF header. Only 32/64-bit little-endian
 * Android ARM/x86 layouts are handled; anything else returns null.
 */
final class ElfNotes {

    private static final int EI_CLASS = 4;
    private static final int EI_DATA = 5;
    private static final int EI_NIDENT = 16;
    private static final int PT_NOTE = 4;
    private static final int NT_GNU_BUILD_ID = 3;
    private static final String GNU_MAGIC = "GNU";

    private ElfNotes() {}

    /**
     * Extracts a hex build-id from the first {@code length} bytes of a file.
     *
     * @return lower-case hex, or null when the buffer does not contain one
     */
    @Nullable
    static String buildId(@NonNull byte[] head, int length) {
        if (length < EI_NIDENT + 32) {
            return null;
        }
        if (head[0] != 0x7F || head[1] != 'E' || head[2] != 'L' || head[3] != 'F') {
            return null;
        }
        boolean is64 = head[EI_CLASS] == 2;
        boolean littleEndian = head[EI_DATA] == 1;
        if (!littleEndian) {
            return null;
        }
        long phoff;
        int phentsize;
        int phnum;
        if (is64) {
            phoff = readLong(head, 0x20);
            phentsize = readUnsignedShort(head, 0x36);
            phnum = readUnsignedShort(head, 0x38);
        } else {
            phoff = readInt(head, 0x1C) & 0xFFFFFFFFL;
            phentsize = readUnsignedShort(head, 0x2A);
            phnum = readUnsignedShort(head, 0x2C);
        }
        if (phoff <= 0 || phoff >= length || phentsize < (is64 ? 56 : 32) || phnum > 4096) {
            return null;
        }
        for (int i = 0; i < phnum; i++) {
            long entry = phoff + (long) i * phentsize;
            if (entry + phentsize > length) {
                return null;
            }
            int type = readInt(head, (int) entry);
            if (type != PT_NOTE) {
                continue;
            }
            long offset;
            long fileSize;
            if (is64) {
                offset = readLong(head, (int) entry + 8);
                fileSize = readLong(head, (int) entry + 32);
            } else {
                offset = readInt(head, (int) entry + 4) & 0xFFFFFFFFL;
                fileSize = readInt(head, (int) entry + 16) & 0xFFFFFFFFL;
            }
            if (offset < 0 || fileSize <= 0 || offset + fileSize > length) {
                continue;
            }
            String id = scanNotes(head, (int) offset, (int) fileSize, is64);
            if (id != null) {
                return id;
            }
        }
        return null;
    }

    private static String scanNotes(byte[] head, int offset, int size, boolean is64) {
        int end = offset + size;
        int cursor = offset;
        while (cursor + 12 <= end) {
            int nameSize = readInt(head, cursor);
            int descSize = readInt(head, cursor + 4);
            int type = readInt(head, cursor + 8);
            if (nameSize < 0 || descSize < 0) {
                return null;
            }
            int nameStart = cursor + 12;
            int descStart = align4(nameStart + nameSize);
            if (descStart + descSize > end) {
                return null;
            }
            if (type == NT_GNU_BUILD_ID && nameSize >= 3
                    && head[nameStart] == GNU_MAGIC.charAt(0)
                    && head[nameStart + 1] == GNU_MAGIC.charAt(1)
                    && head[nameStart + 2] == GNU_MAGIC.charAt(2)) {
                StringBuilder sb = new StringBuilder(descSize * 2);
                for (int i = 0; i < descSize; i++) {
                    int b = head[descStart + i] & 0xFF;
                    sb.append(Character.forDigit(b >> 4, 16));
                    sb.append(Character.forDigit(b & 0xF, 16));
                }
                return sb.toString();
            }
            cursor = align4(descStart + descSize);
        }
        return null;
    }

    private static int align4(int value) {
        return (value + 3) & ~3;
    }

    private static int readInt(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }

    private static int readUnsignedShort(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static long readLong(byte[] b, int off) {
        return (readInt(b, off) & 0xFFFFFFFFL)
                | ((long) readInt(b, off + 4) << 32);
    }
}
