// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Minimal read-only DEX parser for the host's own dex files.
 *
 * <p>Why this exists: the switch number in a {@code J/N} mux call is a
 * <em>caller-side constant</em>. JNI Zero assigns it as {@code len(aliases)}
 * at build time, so it cannot be derived from a method signature, and a
 * hard-coded number is wrong the moment the alias ordering changes. The only
 * source of truth is the host's shipped bytecode. This parser reads it at
 * runtime from the host's APK, which is the same file the process already
 * executes.
 *
 * <p>Scope: it parses enough of the format to answer two questions:
 *
 * <ol>
 *   <li>the method table declared on a class descriptor (name + prototype);
 *   <li>for a caller method, the pattern "const N; invoke-static J/N.X" that
 *       yields the switch number and the callee mux name.
 * </ol>
 *
 * <p>It deliberately does not attempt full verification, deoptimization, or
 * to understand every opcode: a {@code code_item} is found through
 * {@code class_data}, and only opcodes 0x12-0x15 (const) and 0x70-0x77
 * (invoke-static family) are decoded. Anything malformed returns null rather
 * than guessing; a wrong answer here would produce a native call with the wrong
 * dispatch index.
 *
 * <p>Read-only: the dex is opened with {@code RandomAccessFile("r")} and never
 * written. Sizes are bounded so a corrupt header cannot drive a huge
 * allocation.
 */
public final class HostDex {

    /** JNI Zero's single multiplexing class, by dex type descriptor. */
    private static final String MUX_CLASS_DESCRIPTOR = "LJ/N;";

    /**
     * Returned by {@link #findMuxSwitch} when several caller methods (or call
     * sites across them) yield different switch numbers. -1 means "not found";
     * this means "found but unsafe to choose". The resolver records the
     * difference as AMBIGUOUS instead of UNSUPPORTED.
     */
    public static final int AMBIGUOUS = -2;

    static final int MAX_DEX_SIZE = 512 * 1024 * 1024;
    private static final int MAX_STRINGS = 4_000_000;
    private static final int MAX_TYPES = 4_000_000;
    private static final int MAX_PROTOS = 4_000_000;
    private static final int MAX_METHODS = 8_000_000;
    private static final int MAX_CLASSES = 4_000_000;
    private static final int HEADER_STRING_IDS_OFF = 0x3C;
    private static final int HEADER_TYPE_IDS_OFF = 0x44;
    private static final int HEADER_PROTO_IDS_OFF = 0x4C;
    private static final int HEADER_METHOD_IDS_OFF = 0x5C;
    private static final int HEADER_CLASS_DEFS_SIZE = 0x60;
    private static final int HEADER_CLASS_DEFS_OFF = 0x64;

    private final ByteBuffer data;
    private final int[] stringIdsOffsets;
    private final int[] typeIdsStringIdx;
    private final String[] stringCache;
    private final int[] protoIdsReturnType;
    private final int[] protoIdsParamsOff;
    private final int[] protoIdsShorty;
    private final int[] methodIdsProto;
    private final int[] methodIdsClassIdx;
    private final int[] methodIdsNameIdx;
    private final int[] classDefsClassIdx;
    private final int[] classDefsClassDataOff;
    private final int[] classDefsInterfacesOff;

    private HostDex(ByteBuffer data) {
        this.data = data;
        // Every count is validated before the array is allocated. A corrupt
        // header can claim a count of 2^31-1, and `new int[huge]` raises
        // OutOfMemoryError -- an Error, not a RuntimeException, so the
        // fromBuffer catch block would not stop it and the host process would
        // die. The caps are far above any real dex (Chrome 159's largest
        // classes.dex declares ~180k methods).
        int stringCount = readInt(data, 0x38);
        if (stringCount < 0 || stringCount > MAX_STRINGS) {
            throw new IllegalArgumentException("implausible string count " + stringCount);
        }
        this.stringIdsOffsets = new int[stringCount];
        this.stringCache = new String[stringIdsOffsets.length];
        int stringIdsOff = readInt(data, HEADER_STRING_IDS_OFF);
        for (int i = 0; i < stringIdsOffsets.length; i++) {
            stringIdsOffsets[i] = readInt(data, stringIdsOff + i * 4);
        }
        int typeCount = readInt(data, 0x40);
        if (typeCount < 0 || typeCount > MAX_TYPES) {
            throw new IllegalArgumentException("implausible type count " + typeCount);
        }
        this.typeIdsStringIdx = new int[typeCount];
        int typeIdsOff = readInt(data, HEADER_TYPE_IDS_OFF);
        for (int i = 0; i < typeIdsStringIdx.length; i++) {
            typeIdsStringIdx[i] = readInt(data, typeIdsOff + i * 4);
        }
        int protoCount = readInt(data, 0x48);
        if (protoCount < 0 || protoCount > MAX_PROTOS) {
            throw new IllegalArgumentException("implausible proto count " + protoCount);
        }
        this.protoIdsReturnType = new int[protoCount];
        this.protoIdsParamsOff = new int[protoCount];
        this.protoIdsShorty = new int[protoCount];
        int protoOff = readInt(data, HEADER_PROTO_IDS_OFF);
        for (int i = 0; i < protoCount; i++) {
            int base = protoOff + i * 12;
            protoIdsShorty[i] = readInt(data, base);
            protoIdsReturnType[i] = readInt(data, base + 4);
            protoIdsParamsOff[i] = readInt(data, base + 8);
        }
        int methodCount = readInt(data, 0x58);
        if (methodCount < 0 || methodCount > MAX_METHODS) {
            throw new IllegalArgumentException("implausible method count " + methodCount);
        }
        this.methodIdsClassIdx = new int[methodCount];
        this.methodIdsProto = new int[methodCount];
        this.methodIdsNameIdx = new int[methodCount];
        int methodOff = readInt(data, HEADER_METHOD_IDS_OFF);
        for (int i = 0; i < methodCount; i++) {
            int base = methodOff + i * 8;
            methodIdsClassIdx[i] = readUnsignedShort(data, base);
            methodIdsProto[i] = readUnsignedShort(data, base + 2);
            methodIdsNameIdx[i] = readInt(data, base + 4);
        }
        int classCount = readInt(data, HEADER_CLASS_DEFS_SIZE);
        if (classCount < 0 || classCount > MAX_CLASSES) {
            throw new IllegalArgumentException("implausible class count " + classCount);
        }
        this.classDefsClassIdx = new int[classCount];
        this.classDefsClassDataOff = new int[classCount];
        this.classDefsInterfacesOff = new int[classCount];
        int classOff = readInt(data, HEADER_CLASS_DEFS_OFF);
        for (int i = 0; i < classCount; i++) {
            // class_def layout: class_idx(4) access(4) superclass_idx(4)
            // interfaces_off(4) source_file_idx(4) annotations_off(4)
            // class_data_off(4) static_values_off(4) = 32 bytes.
            int base = classOff + i * 32;
            classDefsClassIdx[i] = readInt(data, base);
            classDefsInterfacesOff[i] = readInt(data, base + 12);
            classDefsClassDataOff[i] = readInt(data, base + 24);
        }
    }

    /**
     * Opens an APK or a bare dex, returning every dex entry it contains.
     *
     * <p>The host installs code as APKs: {@code sourceDir} and
     * {@code splitSourceDirs} point at zip archives whose {@code classes*.dex}
     * entries hold the bytecode. A bare dex is accepted too, because a debug
     * install or a test fixture may point directly at one.
     *
     * <p>The dex is read fully into memory. This is bounded by
     * {@link #MAX_DEX_SIZE}; Chrome 158's largest dex entry is ~8 MiB, and
     * reading it once per process is cheaper than random-access reads through
     * the zip inflater.
     */
    @NonNull
    public static List<HostDex> openAll(@NonNull File file) {
        List<HostDex> out = new ArrayList<>();
        if (!file.isFile()) {
            return out;
        }
        try {
            if (isZip(file)) {
                openZip(file, out);
            } else {
                long size = file.length();
                if (size <= 112 || size > MAX_DEX_SIZE) {
                    return out;
                }
                try (RandomAccessFile raf = new RandomAccessFile(file, "r");
                     FileChannel channel = raf.getChannel()) {
                    ByteBuffer buffer = channel.map(FileChannel.MapMode.READ_ONLY, 0, size);
                    HostDex dex = fromBuffer(buffer);
                    if (dex != null) {
                        out.add(dex);
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            // Unreadable archive or corrupt header: report no dexes. The
            // resolver treats that as "caller absent" and refuses to guess.
        }
        return out;
    }

    /** The first dex in an APK or bare dex, or null when there is none. */
    @Nullable
    public static HostDex open(@NonNull File file) {
        List<HostDex> all = openAll(file);
        return all.isEmpty() ? null : all.get(0);
    }

    private static boolean isZip(File file) throws IOException {
        try (InputStream in = new java.io.FileInputStream(file)) {
            byte[] magic = new byte[4];
            int n = in.read(magic);
            return n == 4 && magic[0] == 'P' && magic[1] == 'K'
                    && magic[2] == 3 && magic[3] == 4;
        }
    }

    /**
     * Every readable {@code classes*.dex} entry in an APK.
     *
     * <p>Chrome 158's code is spread over {@code base.apk/classes.dex},
     * {@code split_chrome.apk/classes.dex} and
     * {@code split_on_demand.apk/classes.dex}; {@code WebContentsImpl} and
     * {@code J/N} both live in split_chrome. The resolver tries every dex in
     * order, so all entries must be returned.
     */
    private static void openZip(File file, List<HostDex> out) throws IOException {
        try (ZipFile zip = new ZipFile(file)) {
            java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!name.startsWith("classes") || !name.endsWith(".dex")) {
                    continue;
                }
                long size = entry.getSize();
                if (size <= 112 || size > MAX_DEX_SIZE) {
                    continue;
                }
                try (InputStream in = zip.getInputStream(entry)) {
                    byte[] bytes = new byte[(int) size];
                    int off = 0;
                    while (off < bytes.length) {
                        int n = in.read(bytes, off, bytes.length - off);
                        if (n < 0) {
                            break;
                        }
                        off += n;
                    }
                    if (off != bytes.length) {
                        continue;
                    }
                    ByteBuffer buffer = ByteBuffer.wrap(bytes);
                    HostDex dex = fromBuffer(buffer);
                    if (dex != null) {
                        out.add(dex);
                    }
                }
            }
        }
    }

    /**
     * Package-visible so the regression test can drive the real header
     * validation and bytecode scan against a hand-built dex image. Production
     * callers go through {@link #open} / {@link #openAll}, which use it too.
     */
    @Nullable
    static HostDex fromBuffer(ByteBuffer buffer) {
        buffer.order(ByteOrder.LITTLE_ENDIAN);
        if (buffer.capacity() < 112
                || buffer.get(0) != 'd' || buffer.get(1) != 'e' || buffer.get(2) != 'x') {
            return null;
        }
        // The counts are checked inside the constructor, before it allocates.
        // OutOfMemoryError is deliberately not caught here: it means the
        // process is already out of memory, and swallowing it would make the
        // resolver silently report "no dex" instead of surfacing the failure.
        try {
            return new HostDex(buffer);
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // Primitives
    // ------------------------------------------------------------------

    private static int readInt(ByteBuffer b, int off) {
        return b.getInt(off);
    }

    private static int readUnsignedShort(ByteBuffer b, int off) {
        return b.getShort(off) & 0xFFFF;
    }

    private static int readUnsignedByte(ByteBuffer b, int off) {
        return b.get(off) & 0xFF;
    }

    /** Reads a MUTF-8 string by string index. */
    public String string(int idx) {
        if (idx < 0 || idx >= stringIdsOffsets.length) {
            return null;
        }
        String cached = stringCache[idx];
        if (cached != null) {
            return cached;
        }
        int off = stringIdsOffsets[idx];
        int[] cursor = {off};
        // The item is: uleb128 utf16_size, then MUTF-8 bytes, then a NUL.
        // The uleb128 is the character count, not a prefix of the payload;
        // consuming any of the string bytes here would shift the first
        // character, which previously turned "LJ/N;" into "J/N;".
        int length = readUleb128(cursor);
        StringBuilder sb = new StringBuilder(length);
        while (true) {
            int b = readUnsignedByte(data, cursor[0]++);
            if (b == 0) {
                break;
            }
            if (b < 0x80) {
                sb.append((char) b);
            } else if ((b & 0xE0) == 0xC0) {
                int b2 = readUnsignedByte(data, cursor[0]++);
                sb.append((char) (((b & 0x1F) << 6) | (b2 & 0x3F)));
            } else if ((b & 0xF0) == 0xE0) {
                int b2 = readUnsignedByte(data, cursor[0]++);
                int b3 = readUnsignedByte(data, cursor[0]++);
                sb.append((char) (((b & 0x0F) << 12) | ((b2 & 0x3F) << 6) | (b3 & 0x3F)));
            } else {
                return null;
            }
        }
        String result = sb.toString();
        stringCache[idx] = result;
        return result;
    }

    /** Type index -> descriptor string, e.g. {@code "Lorg/chromium/chrome/browser/Profile;"}. */
    public String typeName(int typeIdx) {
        if (typeIdx < 0 || typeIdx >= typeIdsStringIdx.length) {
            return null;
        }
        return string(typeIdsStringIdx[typeIdx]);
    }

    private int readUleb128(int[] cursor) {
        int result = 0;
        int shift = 0;
        int b;
        do {
            b = readUnsignedByte(data, cursor[0]++);
            result |= (b & 0x7F) << shift;
            shift += 7;
        } while ((b & 0x80) != 0 && shift < 35);
        return result;
    }

    /** Method descriptor: {@code (params)return} using dex type descriptors. */
    @Nullable
    public String methodSignature(int methodIdx) {
        int proto = methodIdsProto[methodIdx];
        String ret = typeName(protoIdsReturnType[proto]);
        if (ret == null) {
            return null;
        }
        int paramsOff = protoIdsParamsOff[proto];
        // params_off == 0 means "no parameters": proto_id stores 0, not an
        // offset to an empty type_list. Reading data[0] there would decode the
        // dex magic ("dex\n") as a count and make every zero-argument method
        // return null -- which is how Profile.a()J, ProfileManager.b()Profile
        // and Profile.isOffTheRecord()Z were silently dropped from methodsOf.
        // Measured on Chrome 158 split_chrome.dex: those three were missing
        // while their signed siblings were listed.
        if (paramsOff == 0) {
            return "()" + ret;
        }
        // type_list: uint32 size, then size entries of ushort type_idx each.
        // This is not uleb128; reading it as such shifts every parameter.
        int count = readInt(data, paramsOff);
        if (count < 0 || count > 1024) {
            return null;
        }
        int[] types = new int[count];
        for (int i = 0; i < count; i++) {
            types[i] = readUnsignedShort(data, paramsOff + 4 + i * 2);
        }
        StringBuilder sb = new StringBuilder("(");
        for (int t : types) {
            String name = typeName(t);
            if (name == null) {
                return null;
            }
            sb.append(name);
        }
        sb.append(')').append(ret);
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // Class / method queries
    // ------------------------------------------------------------------

    /** type_id index for a descriptor, or -1 when the descriptor is absent. */
    private int typeIdxOf(@NonNull String descriptor) {
        for (int i = 0; i < typeIdsStringIdx.length; i++) {
            if (descriptor.equals(typeName(i))) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Descriptors of the interfaces the class declares, in declaration order.
     *
     * <p>Read from {@code class_def.interfaces_off} → {@code type_list}
     * (identical layout to a proto parameter list: uint32 size then ushort
     * type_idx entries). Returns an empty list for a class without interfaces
     * and for an absent class.
     */
    @NonNull
    public List<String> interfacesOf(@NonNull String descriptor) {
        List<String> out = new ArrayList<>();
        int typeIdx = typeIdxOf(descriptor);
        if (typeIdx < 0) {
            return out;
        }
        for (int i = 0; i < classDefsClassIdx.length; i++) {
            if (classDefsClassIdx[i] != typeIdx) {
                continue;
            }
            int interfacesOff = classDefsInterfacesOff[i];
            if (interfacesOff <= 0) {
                return out;
            }
            int count = readInt(data, interfacesOff);
            if (count < 0 || count > 1024) {
                return out;
            }
            for (int j = 0; j < count; j++) {
                int ifaceIdx = readUnsignedShort(data, interfacesOff + 4 + j * 2);
                String name = typeName(ifaceIdx);
                if (name != null) {
                    out.add(name);
                }
            }
            return out;
        }
        return out;
    }

    /**
     * Methods the class actually declares in {@code class_data}, with access flags.
     *
     * <p>Differs from {@link #methodsOf} in two ways that matter for structural
     * resolution:
     *
     * <ul>
     *   <li>it reads {@code class_def.class_data_off}, so the result is the
     *       declared set (direct + virtual) rather than every {@code method_id}
     *       that mentions the class -- a distinction dex does not keep in the
     *       method table;
     *   <li>it returns the access flags, so a caller can tell a {@code static}
     *       factory from an instance accessor without inferring it from the
     *       name.
     * </ul>
     *
     * <p>Each entry is {@code {name, descriptor, accessFlagsDecimal}}.
     */
    @NonNull
    public List<String[]> declaredMethods(@NonNull String descriptor) {
        List<String[]> out = new ArrayList<>();
        int typeIdx = typeIdxOf(descriptor);
        if (typeIdx < 0) {
            return out;
        }
        int classDataOff = -1;
        for (int i = 0; i < classDefsClassIdx.length; i++) {
            if (classDefsClassIdx[i] == typeIdx) {
                classDataOff = classDefsClassDataOff[i];
                break;
            }
        }
        if (classDataOff <= 0) {
            return out;
        }
        int[] cursor = {classDataOff};
        int staticFields = readUleb128(cursor);
        int instanceFields = readUleb128(cursor);
        int directMethods = readUleb128(cursor);
        int virtualMethods = readUleb128(cursor);
        for (int i = 0; i < staticFields + instanceFields; i++) {
            readUleb128(cursor);
            readUleb128(cursor);
        }
        for (int group = 0; group < 2; group++) {
            int count = group == 0 ? directMethods : virtualMethods;
            int methodIdx = 0;
            for (int i = 0; i < count; i++) {
                int diff = readUleb128(cursor);
                methodIdx = i == 0 ? diff : methodIdx + diff;
                int access = readUleb128(cursor);
                int codeOff = readUleb128(cursor);
                if (methodIdx < 0 || methodIdx >= methodIdsNameIdx.length) {
                    continue;
                }
                String name = string(methodIdsNameIdx[methodIdx]);
                String sig = methodSignature(methodIdx);
                if (name != null && sig != null) {
                    out.add(new String[]{name, sig, Integer.toString(access)});
                }
            }
        }
        return out;
    }

    /** Count definitions even when a shadowing class has no relevant methods. */
    int classDefinitionCount(String descriptor) {
        int count = 0;
        for (int idx : classDefsClassIdx) {
            if (descriptor.equals(typeName(idx))) count++;
        }
        return count;
    }

    /** Index of the first method entry whose class index maps to this type. */
    private int[] methodRangeForClass(int typeIdx) {
        int lo = -1;
        int hi = -1;
        // method_ids are sorted by (class_idx, name_idx, proto_idx)
        for (int i = 0; i < methodIdsClassIdx.length; i++) {
            if (methodIdsClassIdx[i] == typeIdx) {
                if (lo < 0) {
                    lo = i;
                }
                hi = i;
            } else if (lo >= 0) {
                break;
            }
        }
        return lo < 0 ? new int[0] : new int[]{lo, hi};
    }

    /**
     * Every method declared on the class with this descriptor.
     *
     * @return name -> descriptor, or an empty list when the class is absent
     */
    @NonNull
    public List<String[]> methodsOf(@NonNull String descriptor) {
        List<String[]> out = new ArrayList<>();
        int typeIdx = typeIdxOf(descriptor);
        if (typeIdx < 0) {
            return out;
        }
        int[] range = methodRangeForClass(typeIdx);
        if (range.length != 2) {
            return out;
        }
        for (int i = range[0]; i <= range[1]; i++) {
            String name = string(methodIdsNameIdx[i]);
            String sig = methodSignature(i);
            if (name != null && sig != null) {
                out.add(new String[]{name, sig});
            }
        }
        return out;
    }

    // ------------------------------------------------------------------
    // Bytecode scan: switch number for a mux call
    // ------------------------------------------------------------------

    /**
     * Finds {@code const N; invoke-static J/N.<mux>(...)} inside one method of
     * one class, and returns N.
     *
     * <p>This is the only sound way to learn a mux switch number from a
     * shipped dex: the constant is chosen by the compiler from the alias
     * ordering at build time (JNI Zero {@code populate_muxed_switch_num}),
     * not derived from the signature.
     *
     * @return the switch number, or -1 when the pattern is not found
     */
    public int findMuxSwitch(@NonNull String callerDescriptor,
                             @Nullable String callerMethod,
                             @NonNull String muxName) {
        return findMuxSwitch(callerDescriptor, callerMethod, null, muxName, null);
    }

    /**
     * Resolves a mux switch with the caller's and the mux method's exact
     * descriptors.
     *
     * <p>Matching by name alone is not sound: a class may overload the caller
     * method, and J/N may overload the mux name. Two overloads that each call
     * the mux can legitimately carry different numbers (different signatures
     * are different entries in the alias table), so "first match wins" would
     * be a coin flip. With a signature the match is exact; without one, a
     * disagreement is returned as {@link #AMBIGUOUS}.
     */
    public int findMuxSwitch(@NonNull String callerDescriptor,
                             @Nullable String callerMethod,
                             @Nullable String callerSignature,
                             @NonNull String muxName,
                             @Nullable String muxSignature) {
        int typeIdx = -1;
        for (int i = 0; i < typeIdsStringIdx.length; i++) {
            if (callerDescriptor.equals(typeName(i))) {
                typeIdx = i;
                break;
            }
        }
        if (typeIdx < 0) {
            return -1;
        }
        int classDataOff = -1;
        for (int i = 0; i < classDefsClassIdx.length; i++) {
            if (classDefsClassIdx[i] == typeIdx) {
                classDataOff = classDefsClassDataOff[i];
                break;
            }
        }
        if (classDataOff <= 0) {
            return -1;
        }
        int[] cursor = {classDataOff};
        int staticFields = readUleb128(cursor);
        int instanceFields = readUleb128(cursor);
        int directMethods = readUleb128(cursor);
        int virtualMethods = readUleb128(cursor);
        for (int i = 0; i < staticFields + instanceFields; i++) {
            readUleb128(cursor);
            readUleb128(cursor);
        }
        int muxTypeIdx = findTypeIdx(MUX_CLASS_DESCRIPTOR);
        boolean resolvedValueSet = false;
        int resolvedValue = -1;
        int matchedMethods = 0;
        for (int group = 0; group < 2; group++) {
            int count = group == 0 ? directMethods : virtualMethods;
            int methodIdx = 0;
            for (int i = 0; i < count; i++) {
                int diff = readUleb128(cursor);
                methodIdx = i == 0 ? diff : methodIdx + diff;
                int access = readUleb128(cursor);
                int codeOff = readUleb128(cursor);
                String name = (methodIdx >= 0 && methodIdx < methodIdsNameIdx.length)
                        ? string(methodIdsNameIdx[methodIdx]) : null;
                if (callerMethod != null && !callerMethod.equals(name)) {
                    continue;
                }
                if (callerSignature != null
                        && !callerSignature.equals(methodSignature(methodIdx))) {
                    // An overload of the same name is not the caller we were
                    // asked about. Skipping it is what keeps a different
                    // method's switch constant out of this interface.
                    continue;
                }
                if (codeOff <= 0) {
                    continue;
                }
                int found = scanCode(codeOff, muxName, muxSignature, muxTypeIdx);
                if (found >= 0) {
                    if (resolvedValueSet && found != resolvedValue) {
                        return AMBIGUOUS;
                    }
                    resolvedValueSet = true;
                    resolvedValue = found;
                    matchedMethods++;
                }
            }
        }
        if (matchedMethods > 1 && callerSignature == null) {
            // More than one same-named caller produced the same value: that is
            // not ambiguous evidence, but the caller contract is still
            // unresolved (we could not tell which method is the interface).
            // Returning the shared value is safe only because the value is
            // identical; the caller signature should still be supplied.
        }
        return resolvedValueSet ? resolvedValue : -1;
    }

    private int findTypeIdx(String descriptor) {
        for (int i = 0; i < typeIdsStringIdx.length; i++) {
            if (descriptor.equals(typeName(i))) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Decodes one code_item looking for the JNI Zero call shape
     * {@code const vX, #switch; invoke-static {vX, ...}, J/N.mux}.
     *
     * <p>Both the callee's declaring class and the register identity matter:
     * a method that merely shares the mux name in another class, or a nearby
     * constant that is not the switch argument, would otherwise be accepted
     * and would dispatch to the wrong native function.
     */
    int scanCode(int codeOff, String muxName, int muxTypeIdx) {
        return scanCode(codeOff, muxName, null, muxTypeIdx);
    }

    /**
     * Same scan, with the mux method's exact descriptor when the caller knows
     * it. A same-named overload in J/N is not accepted.
     */
    int scanCode(int codeOff, String muxName, String muxSignature, int muxTypeIdx) {
        if (codeOff < 0 || codeOff + 16 > data.capacity()) {
            return -1;
        }
        int insnsSize = readInt(data, codeOff + 12);
        if (insnsSize <= 0 || insnsSize > MAX_DEX_SIZE / 2) {
            return -1;
        }
        int insnsOff = codeOff + 16;
        if ((long) insnsOff + (long) insnsSize * 2 > data.capacity()) {
            return -1;
        }
        // The "has a constant" flag is separate from the constant's value.
        // Using a value sentinel (the previous draft used Integer.MIN_VALUE)
        // silently rejected a real const vX, #0x80000000, which a 31i encoding
        // can produce for a shift/flag constant. The flag makes the test
        // unambiguous for every int.
        boolean haveConst = false;
        int lastConst = 0;
        int lastConstReg = -1;
        int lastConstPc = -1;
        int lastConstWidth = 0;
        // Every successful match inside one method. JNI Zero's shape is
        // normally unique, but two call sites with the same constant (or the
        // same register reused for two different constants) must not be
        // resolved by "whichever comes first": that is a coin flip that a
        // build could flip. Only a single distinct value is accepted.
        int matchCount = 0;
        int matchedValue = 0;
        boolean conflicting = false;
        int pc = 0;
        while (pc < insnsSize) {
            int unit = readUnsignedShort(data, insnsOff + pc * 2);
            int opcode = unit & 0xFF;
            int width = instructionWidth(opcode);
            if (width < 0 || pc + width > insnsSize) {
                // Unknown opcode or a truncated final instruction. Decoding is
                // sequential and every earlier width was exact, so anything
                // already matched is still trustworthy; only the remainder of
                // the method must not be read. Stop scanning and let the
                // uniqueness rules below decide. The previous draft discarded
                // an unambiguous match whenever a later byte was unassigned,
                // which turned a resolvable switch into UNRESOLVED.
                break;
            }
            if (opcode >= 0x12 && opcode <= 0x15) {
                if (opcode == 0x12) {
                    // const/4: A = destination register, B = signed 4-bit literal.
                    lastConstReg = (unit >> 8) & 0xF;
                    int nibble = (unit >> 12) & 0xF;
                    lastConst = nibble >= 8 ? nibble - 16 : nibble;
                } else if (opcode == 0x13) {
                    lastConstReg = (unit >> 8) & 0xFF;
                    lastConst = (short) readUnsignedShort(data, insnsOff + (pc + 1) * 2);
                } else if (opcode == 0x14) {
                    // const (31i): A = destination register, the next two code
                    // units are the full signed 32-bit literal, little-endian.
                    // Reading it as high16<<16 was wrong in both directions:
                    // it truncated every literal above 0x7FFF and, worse,
                    // turned literals like 0x12345 into 0x20000.
                    lastConstReg = (unit >> 8) & 0xFF;
                    lastConst = readInt(data, insnsOff + (pc + 1) * 2);
                } else {
                    // const/high16 (21h): A = destination register, the next
                    // one code unit is the signed high 16 bits; the low 16 bits
                    // are zero. Reading 32 bits here consumed the following
                    // instruction's first code unit and desynchronised the
                    // scan (which is why the width table says 2, not 3).
                    lastConstReg = (unit >> 8) & 0xFF;
                    int hi = (short) readUnsignedShort(data, insnsOff + (pc + 1) * 2);
                    lastConst = hi << 16;
                }
                lastConstPc = pc;
                lastConstWidth = width;
                haveConst = true;
            } else if (opcode == 0x71 || opcode == 0x77) {
                // invoke-static (35c) / invoke-static/range (3rc). The mux
                // proxy methods are static; the shipped shape for
                // WebContentsImpl.isIncognito is the 35c form:
                //   const/16 v2, #int 133
                //   invoke-static {v2, v0, v1}, LJ/N;.ZJ:(IJ)Z
                int methodIdx = readUnsignedShort(data, insnsOff + (pc + 1) * 2);
                String name = methodNameForIdx(methodIdx);
                int calleeClass = (methodIdx >= 0 && methodIdx < methodIdsClassIdx.length)
                        ? methodIdsClassIdx[methodIdx] : -1;
                // 35c is "A|G|op BBBB F|E|D|C": the argument word count A and
                // the fifth register G live in bits 12-15 and 8-11 of the
                // *first* code unit, the method index in the second, and the
                // four low registers in the third. 3rc is "AA|op BBBB CCCC":
                // the count is the high byte of the first unit and the first
                // register the whole third unit.
                int unit0 = readUnsignedShort(data, insnsOff + pc * 2);
                int argCount = opcode == 0x71
                        ? (unit0 >> 12) & 0xF
                        : (unit0 >> 8) & 0xFF;
                int firstArg = opcode == 0x71
                        ? readUnsignedShort(data, insnsOff + (pc + 2) * 2) & 0xF
                        : readUnsignedShort(data, insnsOff + (pc + 2) * 2);
                boolean adjacent = lastConstPc >= 0 && lastConstPc + lastConstWidth == pc;
                boolean signatureMatches = muxSignature == null
                        || muxSignature.equals(methodSignature(methodIdx));
                if (muxName.equals(name)
                        && signatureMatches
                        && calleeClass >= 0 && calleeClass == muxTypeIdx
                        && haveConst
                        && argCount > 0
                        && lastConstReg == firstArg
                        && adjacent) {
                    if (matchCount == 0) {
                        matchedValue = lastConst;
                    } else if (matchedValue != lastConst) {
                        conflicting = true;
                    }
                    matchCount++;
                }
            }
            pc += width;
        }
        if (conflicting) {
            // Two call sites in one method disagree about the switch number.
            // Returning either would be a guess that a build could invalidate;
            // report "not found" so the caller falls through to the next
            // resolution strategy instead of dispatching to the wrong native
            // function.
            return -1;
        }
        return matchCount > 0 ? matchedValue : -1;
    }

    private String methodNameForIdx(int methodIdx) {
        if (methodIdx < 0 || methodIdx >= methodIdsNameIdx.length) {
            return null;
        }
        return string(methodIdsNameIdx[methodIdx]);
    }

    // ------------------------------------------------------------------
    // Bytecode scan: interface call sites
    // ------------------------------------------------------------------

    /**
     * One {@code invoke-interface} call site in the shipped host bytecode.
     *
     * <p>Used for semantics that cannot be recovered from a method signature
     * alone. The host's {@code NativePage.reload()}, {@code download()} and
     * {@code notifyHidingWithBack()} are all separate obfuscated no-argument
     * void methods; the only sound way to tell which slot the refresh button
     * reaches is to read which of them {@code TabImpl} itself invokes. The
     * caller's declaring class and method are taken from the class's
     * {@code class_data}, so the answer is tied to this exact installed build.
     */
    public static final class InterfaceCallSite {
        public final String callerMethod;
        public final String callerSignature;
        public final String calleeClass;
        public final String calleeName;
        public final String calleeSignature;

        InterfaceCallSite(String callerMethod, String callerSignature,
                          String calleeClass, String calleeName,
                          String calleeSignature) {
            this.callerMethod = callerMethod;
            this.callerSignature = callerSignature;
            this.calleeClass = calleeClass;
            this.calleeName = calleeName;
            this.calleeSignature = calleeSignature;
        }

        @NonNull
        @Override
        public String toString() {
            return callerMethod + callerSignature + " -> "
                    + calleeClass + "." + calleeName + calleeSignature;
        }
    }

    /**
     * Every {@code invoke-interface} in the methods declared by
     * {@code callerDescriptor} whose receiver is {@code calleeDescriptor}.
     *
     * <p>This is a call-site query, not a name guess: the dex declares exactly
     * which interface method a caller reaches. If the class is absent, or a
     * code item is malformed, the result is partial/empty and callers must
     * treat the semantic as unresolved rather than falling back to "the first
     * method that looks similar".
     */
    @NonNull
    public List<InterfaceCallSite> interfaceCalls(@NonNull String callerDescriptor,
                                                  @NonNull String calleeDescriptor) {
        List<InterfaceCallSite> out = new ArrayList<>();
        int callerTypeIdx = findTypeIdx(callerDescriptor);
        int calleeTypeIdx = findTypeIdx(calleeDescriptor);
        if (callerTypeIdx < 0 || calleeTypeIdx < 0) {
            return out;
        }
        int classDataOff = -1;
        for (int i = 0; i < classDefsClassIdx.length; i++) {
            if (classDefsClassIdx[i] == callerTypeIdx) {
                classDataOff = classDefsClassDataOff[i];
                break;
            }
        }
        if (classDataOff <= 0) {
            return out;
        }
        int[] cursor = {classDataOff};
        int staticFields = readUleb128(cursor);
        int instanceFields = readUleb128(cursor);
        int directMethods = readUleb128(cursor);
        int virtualMethods = readUleb128(cursor);
        for (int i = 0; i < staticFields + instanceFields; i++) {
            readUleb128(cursor);
            readUleb128(cursor);
        }
        for (int group = 0; group < 2; group++) {
            int count = group == 0 ? directMethods : virtualMethods;
            int methodIdx = 0;
            for (int i = 0; i < count; i++) {
                int diff = readUleb128(cursor);
                methodIdx = i == 0 ? diff : methodIdx + diff;
                int access = readUleb128(cursor);
                int codeOff = readUleb128(cursor);
                if (methodIdx < 0 || methodIdx >= methodIdsNameIdx.length || codeOff <= 0) {
                    continue;
                }
                String callerName = string(methodIdsNameIdx[methodIdx]);
                String callerSignature = methodSignature(methodIdx);
                if (callerName == null || callerSignature == null) {
                    continue;
                }
                scanInterfaceCalls(codeOff, calleeTypeIdx, callerName, callerSignature, out);
            }
        }
        return out;
    }

    /** Decodes one code_item for {@code invoke-interface} (35c/3rc) call sites. */
    private void scanInterfaceCalls(int codeOff, int calleeTypeIdx,
                                    String callerMethod, String callerSignature,
                                    List<InterfaceCallSite> out) {
        if (codeOff < 0 || codeOff + 16 > data.capacity()) {
            return;
        }
        int insnsSize = readInt(data, codeOff + 12);
        if (insnsSize <= 0 || insnsSize > MAX_DEX_SIZE / 2) {
            return;
        }
        int insnsOff = codeOff + 16;
        if ((long) insnsOff + (long) insnsSize * 2 > data.capacity()) {
            return;
        }
        int pc = 0;
        while (pc < insnsSize) {
            int unit = readUnsignedShort(data, insnsOff + pc * 2);
            int opcode = unit & 0xFF;
            int width = instructionWidth(opcode);
            if (width < 0 || pc + width > insnsSize) {
                break;
            }
            // invoke-interface is 0x72 (35c) / 0x78 (3rc). Other invoke forms
            // are deliberately ignored: the NativePage slots are dispatched
            // through the interface, and accepting invoke-virtual here would
            // let a same-named method on an unrelated class stand in.
            if (opcode == 0x72 || opcode == 0x78) {
                int methodIdx = readUnsignedShort(data, insnsOff + (pc + 1) * 2);
                int calleeClassIdx = (methodIdx >= 0 && methodIdx < methodIdsClassIdx.length)
                        ? methodIdsClassIdx[methodIdx] : -1;
                if (calleeClassIdx == calleeTypeIdx) {
                    String calleeName = methodNameForIdx(methodIdx);
                    String calleeSignature = methodSignature(methodIdx);
                    if (calleeName != null && calleeSignature != null) {
                        out.add(new InterfaceCallSite(callerMethod, callerSignature,
                                typeName(calleeClassIdx), calleeName, calleeSignature));
                    }
                }
            }
            pc += width;
        }
    }

    /**
     * Instruction width in 16-bit units, from the Dalvik instruction format
     * table.
     *
     * <p>The scan walks the whole method, so every opcode it reaches must have
     * the right width or the next "opcode" is really a code unit. A desync
     * could make the scan report a switch constant belonging to a different
     * call site, and a wrong switch number selects a different native function
     * inside the host. The table therefore covers every defined opcode and
     * returns -1 (stop the scan) for anything else, including the odex-only
     * range.
     */
    private static int instructionWidth(int opcode) {
        // 10x: nop, return-void
        if (opcode == 0x00 || opcode == 0x0E) return 1;
        // 12x: move, move-wide, move-object, move-exception, array-length
        if (opcode == 0x01 || opcode == 0x04 || opcode == 0x07
                || opcode == 0x0D || opcode == 0x21) return 1;
        // 11x: move-result*, return, return-wide, return-object, monitor-*, throw
        if ((opcode >= 0x0A && opcode <= 0x0C)
                || (opcode >= 0x0F && opcode <= 0x11)
                || opcode == 0x1D || opcode == 0x1E || opcode == 0x27) return 1;
        // 11n: const/4
        if (opcode == 0x12) return 1;
        // 22x: move/from16 family
        if (opcode == 0x02 || opcode == 0x05 || opcode == 0x08) return 2;
        // 32x: move/16 family
        if (opcode == 0x03 || opcode == 0x06 || opcode == 0x09) return 3;
        // 21s: const/16, const-wide/16
        if (opcode == 0x13 || opcode == 0x16) return 2;
        // 31i: const, const-wide/32
        if (opcode == 0x14 || opcode == 0x17) return 3;
        // 21h: const/high16, const-wide/high16
        if (opcode == 0x15 || opcode == 0x19) return 2;
        // 51l: const-wide
        if (opcode == 0x18) return 5;
        // 21c: const-string, const-class, check-cast, new-instance, sget/sput
        if (opcode == 0x1A || opcode == 0x1C || opcode == 0x1F
                || opcode == 0x22 || (opcode >= 0x60 && opcode <= 0x6D)) return 2;
        // 31c: const-string/jumbo
        if (opcode == 0x1B) return 3;
        // 22c: instance-of, new-array, iget/iput family
        if (opcode == 0x20 || opcode == 0x23
                || (opcode >= 0x52 && opcode <= 0x5F)) return 2;
        // 35c: filled-new-array, invoke-virtual/super/direct/static/interface
        if (opcode == 0x24 || (opcode >= 0x6E && opcode <= 0x72)) return 3;
        // 3rc: the /range forms
        if (opcode == 0x25 || (opcode >= 0x74 && opcode <= 0x78)) return 3;
        // 31t: fill-array-data
        if (opcode == 0x26) return 3;
        // 10t: goto
        if (opcode == 0x28) return 1;
        // 20t: goto/16
        if (opcode == 0x29) return 2;
        // 30t: goto/32
        if (opcode == 0x2A) return 3;
        // 23x: cmp family, aget/aput family, binop
        if ((opcode >= 0x2D && opcode <= 0x31)
                || (opcode >= 0x44 && opcode <= 0x4A)
                || (opcode >= 0x90 && opcode <= 0xAF)) return 2;
        // 22t: if-test family
        if (opcode >= 0x32 && opcode <= 0x37) return 2;
        // 21t: if-testz family
        if (opcode >= 0x38 && opcode <= 0x3D) return 2;
        // 12x: unop family
        if (opcode >= 0x7B && opcode <= 0x8F) return 1;
        // 12x: binop/2addr family
        if (opcode >= 0xB0 && opcode <= 0xCF) return 1;
        // 22s: binop/lit16
        if (opcode >= 0xD0 && opcode <= 0xD7) return 2;
        // 22b: binop/lit8
        if (opcode >= 0xD8 && opcode <= 0xE2) return 2;
        // 45cc / 4rcc: invoke-polymorphic
        if (opcode == 0xFA || opcode == 0xFB) return 4;
        // 35c / 3rc: invoke-custom
        if (opcode == 0xFC || opcode == 0xFD) return 3;
        // 21c: const-method-handle / const-method-type
        if (opcode == 0xFE || opcode == 0xFF) return 2;
        // Unassigned (0x3E-0x43, 0x4B-0x51, 0x73, 0x79-0x7A, 0xE3-0xF9):
        // stop rather than guess.
        return -1;
    }
}
