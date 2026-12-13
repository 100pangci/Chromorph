// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

// Same package as the parser: the bytecode scan and the header validation are
// package-visible so this test can drive them on a synthetic image without
// widening the production API.
package org.cem.loader.host;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;

/**
 * Regression test for the runtime DEX parser.
 *
 * <p>Two halves, because they catch different failures:
 *
 * <ul>
 *   <li><b>synthetic dex</b> — a hand-built image drives the header
 *       validation and the mux-bytecode scan through every {@code const} form,
 *       both {@code invoke-static} encodings, bad registers, duplicate
 *       candidates, truncated instructions and implausible counts. This half
 *       needs no device and no pulled APK, so it runs everywhere.
 *   <li><b>real pulled APK</b> — asserts the measured switch maps on the
 *       checked-in official 158 and ChromePublic 159 builds. This half skips
 *       when the APKs are absent, because they are not in the repository.
 * </ul>
 *
 * <p>Run by tests/run_tests.py; exit code 0 iff every assertion holds.
 */
public final class HostDexTest {

    /**
     * Measured switch maps for the checked-in builds, as
     * {@code (bare file name) -> "incognito=N,destroyed=M"}.
     *
     * <p>Every number was read with dexdump from these exact files. The entry
     * exists so the parser is asserted against ground truth, not against
     * itself: a parser change that starts returning a different number for the
     * same file fails here.
     */
    private static final java.util.Map<String, String> KNOWN = new java.util.HashMap<>();

    /**
     * Whole-APK J/N method counts, matching artifacts.lock's measured.jn_methods
     * (340 for official 158 base.apk, 337 for ChromePublic 159). The per-dex
     * count for split_chrome.apk is 313; the lock's 340 is over base.apk, so the
     * two numbers are only comparable per APK.
     */
    private static final java.util.Map<String, Integer> KNOWN_JN = new java.util.HashMap<>();

    static {
        KNOWN.put("split_chrome.apk", "incognito=133,destroyed=130");      // official 158
        KNOWN.put("ChromePublic_arm64.apk", "incognito=-1,destroyed=128");  // ChromePublic 159
        // Titanium 158 is the third measured build and the one whose numbers
        // appear in docs/STATUS.md; without an entry here that row was only
        // prose. Its file name carries a build timestamp, so it is matched by
        // the version prefix below instead of a literal key.
        KNOWN.put("titanium-158-prefix", "incognito=-1,destroyed=132");
        KNOWN_JN.put("base.apk", 340);              // official 158, per artifacts.lock
        KNOWN_JN.put("ChromePublic_arm64.apk", 337); // ChromePublic 159, per artifacts.lock
    }

    /** Resolves a build expectation for an APK path, tolerating renamed pulls. */
    private static String expectationFor(String path) {
        String name = tag(path);
        String exact = KNOWN.get(name);
        if (exact != null) {
            return exact;
        }
        if (name.startsWith("158.0.8127.107-") || name.startsWith("Titanium_")) {
            return KNOWN.get("titanium-158-prefix");
        }
        return null;
    }

    private static int failures;

    public static void main(String[] args) {
        runSyntheticSuite();
        if (args.length < 1) {
            System.err.println("[SKIP] no APK arguments: real-APK assertions not run");
        } else {
            runRealApkSuite(args);
        }
        if (failures > 0) {
            System.err.println(failures + " assertion(s) failed");
            System.exit(1);
        }
        System.out.println("OK");
    }

    // ======================================================================
    // Synthetic dex
    // ======================================================================

    /** Type descriptors, in type_ids order. */
    private static final String[] TYPES = {
        "Lcom/example/Caller;",   // 0: the class whose method holds the call
        "LJ/N;",                  // 1: JNI Zero's mux class
        "Lcom/example/Page;",     // 2: the NativePage-shaped interface
        "V",                      // 3: void return descriptor
    };
    private static final String[] TYPE_NAMES = {"ZJ", "C", "reload", "download"};

    private static final int MUX_ZJ = 0;     // method_id #0
    private static final int MUX_C = 1;      // method_id #1
    private static final int CALLER = 2;     // method_id #2
    private static final int PAGE_RELOAD = 3;    // method_id #3
    private static final int PAGE_DOWNLOAD = 4;  // method_id #4

    private static void runSyntheticSuite() {
        final int v0 = 0;
        final int v2 = 2;

        // Every const form that can carry a switch number, plus both invoke
        // encodings. A register number in a const instruction sits in the high
        // byte; the literal follows in the next code unit(s).
        expectSwitch("const/4 #3", 3,
                insns(const4(v3, 3), invoke35c(MUX_ZJ, v3)));
        expectSwitch("const/16 #133", 133,
                insns(const16(v2, 133), invoke35c(MUX_ZJ, v2)));
        expectSwitch("const (31i) #0x1ABCD", 0x1ABCD,
                insns(const31i(v0, 0x1ABCD), invoke35c(MUX_ZJ, v0)));
        expectSwitch("const (31i) #0x80000000", Integer.MIN_VALUE,
                insns(const31i(v0, Integer.MIN_VALUE), invoke35c(MUX_ZJ, v0)));
        expectSwitch("const/high16 #0x10000", 0x10000,
                insns(constHigh16(v0, 0x10000), invoke35c(MUX_ZJ, v0)));
        expectSwitch("const/high16 #-0x10000", -0x10000,
                insns(constHigh16(v0, -0x10000), invoke35c(MUX_ZJ, v0)));

        // 3rc form: AA|op BBBB CCCC.
        expectSwitch("const/16 #7, invoke-static/range", 7,
                insns(const16(v0, 7), invoke3rc(MUX_ZJ, v0)));

        // Not the mux class: must not match even though the name is right.
        expectNoSwitch("const #5 into another class",
                insns(const16(v0, 5), invoke35c(CALLER, v0)));
        // Right class, different mux name.
        expectNoSwitch("const #5 into another mux name",
                insns(const16(v0, 5), invoke35c(MUX_C, v0)));
        // Constant in a different register than the call's first argument.
        expectNoSwitch("const into v1, call takes v0",
                insns(const16(1, 5), invoke35c(MUX_ZJ, v0)));
        // A non-const instruction between the constant and the call.
        expectNoSwitch("gap between const and call",
                insns(const16(v0, 5), 0x0000, 0x0000, invoke35c(MUX_ZJ, v0)));
        // A zero-argument 3rc call must not adopt a constant that happens to be
        // in v0, which is what the argCount check exists to prevent.
        expectNoSwitch("zero-argument call adopts v0",
                insns(const16(v0, 5), invoke3rc0(MUX_ZJ)));
        // Truncated instruction: scan stops instead of reading past the method.
        expectNoSwitch("truncated const (31i)", new short[]{(short) 0x0314, 0x0000});
        // A match followed by an unassigned opcode keeps the match: every
        // width before it was exact, so the earlier decode is still sound.
        expectSwitch("match before unassigned opcode", 5,
                insns(const16(v0, 5), invoke35c(MUX_ZJ, v0), 0x003E));
        // A truncated final instruction after a match also keeps it.
        expectSwitch("match before truncated opcode", 5,
                insns(const16(v0, 5), invoke35c(MUX_ZJ, v0), 0x0314));

        // Two call sites that disagree: refused, not resolved by order.
        expectNoSwitch("conflicting call sites",
                insns(const16(v0, 5), invoke35c(MUX_ZJ, v0),
                        const16(v0, 6), invoke35c(MUX_ZJ, v0)));
        // Two identical call sites: one distinct value, so it is unambiguous.
        expectSwitch("duplicate identical call sites", 5,
                insns(const16(v0, 5), invoke35c(MUX_ZJ, v0),
                        const16(v0, 5), invoke35c(MUX_ZJ, v0)));

        checkInterfaceCalls();

        // Header validation: implausible counts. A huge count must be refused
        // before allocation, not blow up with OutOfMemoryError.
        checkHeaderRejection();
        checkCleanHeaderAccepted();
        checkMalformedMagic();
    }

    /**
     * The invoke-interface scanner behind NativePageSemantics. It must report
     * which obfuscated same-shape slots the caller class actually invokes, and
     * it must not count invoke-static lookalikes (different dispatch).
     */
    private static void checkInterfaceCalls() {
        HostDex dex = buildDex(insns(
                invokeInterface35c(PAGE_RELOAD), invokeInterface3rc(PAGE_DOWNLOAD)));
        if (dex == null) {
            fail("interface calls", "synthetic dex did not parse");
            return;
        }
        List<HostDex.InterfaceCallSite> sites = dex.interfaceCalls(
                "Lcom/example/Caller;", "Lcom/example/Page;");
        if (sites.size() != 2) {
            fail("interface calls", "expected 2 sites, got " + sites.size());
        } else {
            boolean reload = false;
            boolean download = false;
            for (HostDex.InterfaceCallSite site : sites) {
                if (!"()V".equals(site.calleeSignature)) {
                    fail("interface calls", "wrong signature " + site.calleeSignature);
                }
                reload |= "reload".equals(site.calleeName);
                download |= "download".equals(site.calleeName);
            }
            if (!reload || !download) {
                fail("interface calls", "reload/download not both reported");
            } else {
                println("[ok] interface calls -> reload, download");
            }
        }
        // A different callee interface selects nothing.
        if (!dex.interfaceCalls("Lcom/example/Caller;", "LJ/N;").isEmpty()) {
            fail("interface calls", "callee filter admitted a different interface");
        } else {
            println("[ok] interface callee filter");
        }
        // invoke-static (0x71) to the same method id is not an interface call.
        HostDex staticDex = buildDex(insns((Object) invoke35c(PAGE_RELOAD)));
        if (staticDex == null
                || !staticDex.interfaceCalls("Lcom/example/Caller;",
                        "Lcom/example/Page;").isEmpty()) {
            fail("interface calls", "invoke-static was counted as invoke-interface");
        } else {
            println("[ok] invoke-static excluded");
        }
    }

    private static final int v3 = 3;

    private static void expectSwitch(String what, int want, short[] code) {
        HostDex dex = buildDex(code);
        if (dex == null) {
            fail(what, "synthetic dex did not parse");
            return;
        }
        int got = dex.scanCode(codeOff(), TYPE_NAMES[MUX_ZJ], 1);
        if (got != want) {
            fail(what, "expected switch " + want + ", got " + got);
        } else {
            println("[ok] " + what + " -> " + got);
        }
    }

    private static void expectNoSwitch(String what, short[] code) {
        HostDex dex = buildDex(code);
        if (dex == null) {
            fail(what, "synthetic dex did not parse");
            return;
        }
        int got = dex.scanCode(codeOff(), TYPE_NAMES[MUX_ZJ], 1);
        if (got != -1) {
            fail(what, "expected not found (-1), got " + got);
        } else {
            println("[ok] " + what + " -> -1");
        }
    }

    /** The code_item offset {@link #buildImage} writes at. */
    private static int codeOff() {
        return CODE_ITEM_OFF;
    }

    private static void checkHeaderRejection() {
        // Build a valid image, then corrupt the string count.
        ByteBuffer image = buildImage(insns(const4(v3, 3), invoke35c(MUX_ZJ, v3)));
        image.putInt(0x38, Integer.MAX_VALUE);
        expectRejected("string count 2^31-1", image);

        ByteBuffer image2 = buildImage(insns(const4(v3, 3), invoke35c(MUX_ZJ, v3)));
        image2.putInt(0x58, -5);
        expectRejected("negative method count", image2);
    }

    private static void checkCleanHeaderAccepted() {
        ByteBuffer image = buildImage(insns(const4(v3, 3), invoke35c(MUX_ZJ, v3)));
        if (HostDex.fromBuffer(image) == null) {
            fail("clean header", "a well-formed synthetic dex was rejected");
        } else {
            println("[ok] clean header accepted");
        }
    }

    private static void checkMalformedMagic() {
        ByteBuffer image = buildImage(insns(const4(v3, 3), invoke35c(MUX_ZJ, v3)));
        image.put(0, (byte) 'x');
        expectRejected("bad magic", image);
    }

    private static void expectRejected(String what, ByteBuffer image) {
        HostDex dex = HostDex.fromBuffer(image);
        if (dex != null) {
            fail("header: " + what, "malformed dex was accepted");
        } else {
            println("[ok] header: " + what + " rejected");
        }
    }

    // -- code_item assembly ------------------------------------------------

    /**
     * Concatenates code units into one instruction stream. The call sites mix
     * literal units with an encoded invoke, so a short[] chunk is accepted
     * anywhere a unit is.
     */
    private static short[] insns(Object... parts) {
        java.util.ArrayList<Integer> units = new java.util.ArrayList<>();
        for (Object part : parts) {
            if (part instanceof Integer[]) {
                for (Integer s : (Integer[]) part) {
                    units.add(s);
                }
            } else if (part instanceof short[]) {
                for (short s : (short[]) part) {
                    units.add((int) s);
                }
            } else {
                units.add((Integer) part);
            }
        }
        short[] out = new short[units.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = (short) (int) units.get(i);
        }
        return out;
    }

    /**
     * 35c invoke-static, "A|G|op BBBB F|E|D|C": the argument word count is
     * the high nibble of unit0, the method index is unit1, and unit2's low
     * nibble is the first argument register.
     */
    private static Integer[] invoke35c(int methodIdx, int... regs) {
        int c = regs.length > 0 ? regs[0] : 0;
        int unit0 = (regs.length << 12) | 0x71;
        int unit2 = c & 0xF;
        return new Integer[]{unit0, methodIdx, unit2};
    }

    /** 3rc invoke-static/range with one register: AA|op BBBB CCCC. */
    private static Integer[] invoke3rc(int methodIdx, int firstReg) {
        return new Integer[]{(0x01 << 8) | 0x77, methodIdx, firstReg};
    }

    /** 3rc invoke-static/range with no registers: AA = 0. */
    private static Integer[] invoke3rc0(int methodIdx) {
        return new Integer[]{(0x00 << 8) | 0x77, methodIdx, 0x0000};
    }

    /** 35c invoke-interface with no arguments: A|G|op = 0x0072. */
    private static Integer[] invokeInterface35c(int methodIdx) {
        return new Integer[]{0x0072, methodIdx, 0x0000};
    }

    /** 3rc invoke-interface/range with no arguments: AA|op = 0x0078. */
    private static Integer[] invokeInterface3rc(int methodIdx) {
        return new Integer[]{0x0078, methodIdx, 0x0000};
    }

    /** const/4 (11n): unit = B(15..12) | A(11..8) | opcode. */
    private static Integer[] const4(int reg, int literal) {
        return new Integer[]{((literal & 0xF) << 12) | (reg << 8) | 0x12};
    }

    /** const/16 (21s): unit0 = A(15..8) | op; unit1 = literal. */
    private static Integer[] const16(int reg, int literal) {
        return new Integer[]{(reg << 8) | 0x13, literal & 0xFFFF};
    }

    /** const (31i): unit0 = A(15..8) | op; then two literal units, LE. */
    private static Integer[] const31i(int reg, int literal) {
        return new Integer[]{(reg << 8) | 0x14, literal & 0xFFFF, (literal >>> 16) & 0xFFFF};
    }

    /** const/high16 (21h): unit0 = A(15..8) | op; unit1 = high 16 bits. */
    private static Integer[] constHigh16(int reg, int literal) {
        int hi = (literal >> 16) & 0xFFFF;
        return new Integer[]{(reg << 8) | 0x15, hi};
    }

    // -- synthetic image builder -------------------------------------------

    /**
     * Builds the smallest dex image that HostDex will parse:
     *
     * <pre>
     *   header (112 bytes)
     *   string_ids  : 9 entries (caller, J/N, ZJ, C, method name "caller",
     *                 Page, reload, download, V)
     *   type_ids    : 4 entries
     *   proto_ids   : 3 entries (ZJ()Z, C()V, ()V)
     *   method_ids  : 7 entries
     *   class_defs  : 1 (Caller)
     *   class_data  : one direct method with the given code
     *   code_item   : at offset 1024, stable across every image
     * </pre>
     *
     * <p>Offsets are fixed rather than computed so the test can name the
     * code_item offset without threading a result back out. The Page entries
     * exist only so the invoke-interface call-site scan can be exercised: the
     * interface is never declared as a class, exactly like an obfuscated host
     * interface reached through a typed field.
     */
    private static final int CODE_ITEM_OFF = 1024;

    private static HostDex buildDex(short[] code) {
        return HostDex.fromBuffer(buildImage(code));
    }

    private static ByteBuffer buildImage(short[] code) {
        ByteBuffer b = ByteBuffer.allocate(64 * 1024);
        b.order(ByteOrder.LITTLE_ENDIAN);

        // Magic + checksum/signature are not validated by HostDex; only the
        // 'dex' prefix is.
        b.put(0, (byte) 'd');
        b.put(1, (byte) 'e');
        b.put(2, (byte) 'x');
        b.put(3, (byte) '\n');

        String[] strings = {"Lcom/example/Caller;", "LJ/N;", "ZJ", "C", "caller",
                "Lcom/example/Page;", "reload", "download", "V"};
        int stringIdsOff = 112;
        int stringDataOff = stringIdsOff + strings.length * 4;
        int[] stringOffsets = new int[strings.length];
        int cursor = stringDataOff;
        for (int i = 0; i < strings.length; i++) {
            stringOffsets[i] = cursor;
            cursor += 1 + strings[i].length() + 1;  // uleb128 count + bytes + NUL
        }
        int typeIdsOff = cursor;
        int protoIdsOff = typeIdsOff + TYPES.length * 4;
        int methodIdsOff = protoIdsOff + 3 * 12;
        int classDefsOff = methodIdsOff + 5 * 8;
        int classDataOff = classDefsOff + 32;

        // header
        b.putInt(0x38, strings.length);      // string_ids_size
        b.putInt(0x3C, stringIdsOff);        // string_ids_off
        b.putInt(0x40, TYPES.length);        // type_ids_size
        b.putInt(0x44, typeIdsOff);          // type_ids_off
        b.putInt(0x48, 3);                   // proto_ids_size
        b.putInt(0x4C, protoIdsOff);         // proto_ids_off
        b.putInt(0x58, 5);                   // method_ids_size
        b.putInt(0x5C, methodIdsOff);        // method_ids_off
        b.putInt(0x60, 1);                   // class_defs_size
        b.putInt(0x64, classDefsOff);        // class_defs_off

        for (int i = 0; i < strings.length; i++) {
            b.putInt(stringIdsOff + i * 4, stringOffsets[i]);
        }
        for (int i = 0; i < strings.length; i++) {
            int off = stringOffsets[i];
            b.put(off, (byte) strings[i].length());   // 5..12 fits one uleb byte
            for (int j = 0; j < strings[i].length(); j++) {
                b.put(off + 1 + j, (byte) strings[i].charAt(j));
            }
            b.put(off + 1 + strings[i].length(), (byte) 0);
        }

        // type_ids: descriptor_idx
        b.putInt(typeIdsOff, 0);              // Caller -> string 0
        b.putInt(typeIdsOff + 4, 1);          // J/N   -> string 1
        b.putInt(typeIdsOff + 8, 5);          // Page  -> string 5
        b.putInt(typeIdsOff + 12, 8);         // V     -> string 8

        // proto_ids: shorty_idx, return_type_idx, parameters_off(0)
        b.putInt(protoIdsOff, 2);             // shorty "ZJ"
        b.putInt(protoIdsOff + 4, 1);         // returns J/N (unused by scan)
        b.putInt(protoIdsOff + 8, 0);
        b.putInt(protoIdsOff + 12, 3);        // shorty "C"
        b.putInt(protoIdsOff + 16, 0);        // returns Caller
        b.putInt(protoIdsOff + 20, 0);
        b.putInt(protoIdsOff + 24, 8);        // shorty "V"
        b.putInt(protoIdsOff + 28, 3);        // returns void
        b.putInt(protoIdsOff + 32, 0);

        // method_ids: class_idx(ushort), proto_idx(ushort), name_idx
        putMethod(b, methodIdsOff + 0, 1, 0, 2);    // J/N.ZJ
        putMethod(b, methodIdsOff + 8, 1, 1, 3);    // J/N.C
        putMethod(b, methodIdsOff + 16, 0, 1, 4);   // Caller.caller
        putMethod(b, methodIdsOff + 24, 2, 2, 6);   // Page.reload()V
        putMethod(b, methodIdsOff + 32, 2, 2, 7);   // Page.download()V

        // class_def: class_idx, access, superclass, interfaces_off,
        //            source_file, annotations, class_data_off, static_values
        b.putInt(classDefsOff, 0);
        b.putInt(classDefsOff + 24, classDataOff);

        // class_data: 0 fields, 1 direct method, 0 virtual
        int[] cur = {classDataOff};
        writeUleb(b, cur, 0);
        writeUleb(b, cur, 0);
        writeUleb(b, cur, 1);
        writeUleb(b, cur, 0);
        writeUleb(b, cur, CALLER);     // method_idx_diff (first => index)
        writeUleb(b, cur, 0x9);        // access: public static
        writeUleb(b, cur, CODE_ITEM_OFF);

        // code_item at the fixed offset
        b.putShort(CODE_ITEM_OFF, (short) 16);      // registers_size
        b.putShort(CODE_ITEM_OFF + 2, (short) 1);   // ins_size
        b.putShort(CODE_ITEM_OFF + 4, (short) 0);   // outs_size
        b.putShort(CODE_ITEM_OFF + 6, (short) 0);   // tries_size
        b.putInt(CODE_ITEM_OFF + 8, 0);             // debug_info_off
        b.putInt(CODE_ITEM_OFF + 12, code.length);  // insns_size
        for (int i = 0; i < code.length; i++) {
            b.putShort(CODE_ITEM_OFF + 16 + i * 2, code[i]);
        }
        return b;
    }

    private static void putMethod(ByteBuffer b, int off, int classIdx, int protoIdx, int nameIdx) {
        b.putShort(off, (short) classIdx);
        b.putShort(off + 2, (short) protoIdx);
        b.putInt(off + 4, nameIdx);
    }

    private static void writeUleb(ByteBuffer b, int[] cursor, int value) {
        int pos = cursor[0];
        do {
            int out = value & 0x7F;
            value >>>= 7;
            if (value != 0) {
                out |= 0x80;
            }
            b.put(pos++, (byte) out);
        } while (value != 0);
        cursor[0] = pos;
    }

    // ======================================================================
    // Real pulled APKs
    // ======================================================================

    private static void runRealApkSuite(String[] args) {
        boolean sawCaller = false;
        java.util.Map<String, Boolean> profileAccessorSeen = new java.util.HashMap<>();
        java.util.Map<String, Boolean> profileInterfaceSeen = new java.util.HashMap<>();
        for (String arg : args) {
            File apk = new File(arg);
            if (!apk.isFile()) {
                System.err.println("[SKIP] missing " + arg);
                continue;
            }
            List<HostDex> dexes = HostDex.openAll(apk);
            if (dexes.isEmpty()) {
                fail(arg, "no readable classes*.dex in the archive");
                continue;
            }
            boolean apkHasProfile = false;
            int apkIncognito = Integer.MIN_VALUE;
            int apkDestroyed = Integer.MIN_VALUE;
            // J/N methods are counted per APK, deduplicated across its dex
            // entries (ChromePublic 159 splits them over two). Counting per
            // dex would print 313 where the whole APK has 340 and read as a
            // contradiction of artifacts.lock.
            java.util.Set<String> apkJn = new java.util.HashSet<>();
            for (HostDex dex : dexes) {
                List<String[]> jn = dex.methodsOf("LJ/N;");
                for (String[] method : jn) {
                    apkJn.add(method[0] + " " + method[1]);
                }
                if (jn.isEmpty()) {
                    continue;
                }
                // The mux name must decode with its exact descriptor. The first
                // parser draft stripped the leading character of every string,
                // which silently turned LJ/N; into J/N; and made lookups empty.
                boolean sawZj = false;
                for (String[] method : jn) {
                    if (!"ZJ".equals(method[0])) {
                        continue;
                    }
                    sawZj = true;
                    expect(arg, "ZJ descriptor", "(IJ)Z", method[1]);
                }
                if (!sawZj) {
                    fail(arg, "J/N declares no ZJ mux (parser or build drift)");
                }

                // Zero-argument methods were silently dropped by the first
                // parser: proto_id.params_off is 0 for "no parameters", and the
                // draft read data[0] there (the dex magic), decoded a bogus
                // count and returned null -- so methodsOf() lost every such
                // method. Measured on Chrome 158: Profile.a()J (the
                // BrowserContextHandle accessor) and ProfileManager.b()Profile
                // (the regular-profile factory) were missing while their
                // signed siblings were listed. Both are prerequisites of the
                // install_unpacked acceptance path, so this is asserted here.
                //
                // The assertion is per APK, aggregated across its dexes: a
                // multidex APK (ChromePublic 159) splits Profile's methods over
                // two dex entries, so a single-dex check would be wrong.
                List<String[]> profiles = dex.methodsOf(
                        "Lorg/chromium/chrome/browser/profiles/Profile;");
                if (!profiles.isEmpty()) {
                    apkHasProfile = true;
                }
                for (String[] method : profiles) {
                    if (method[1] == null) {
                        fail(arg, "Profile." + method[0] + " has a null descriptor");
                    }
                    if ("()J".equals(method[1])) {
                        profileAccessorSeen.put(arg, true);
                    }
                }
                for (String iface : dex.interfacesOf(
                        "Lorg/chromium/chrome/browser/profiles/Profile;")) {
                    if ("Lorg/chromium/content_public/browser/BrowserContextHandle;"
                            .equals(iface)) {
                        profileInterfaceSeen.put(arg, true);
                    }
                }

                // The caller and the mux class can live in different dex
                // entries of one APK, so a negative answer here is only
                // meaningful per APK. Aggregate across the dexes, as the J/N
                // count and the Profile assertions already do.
                int incognito = dex.findMuxSwitch(
                        "Lorg/chromium/content/browser/webcontents/WebContentsImpl;",
                        "isIncognito", "ZJ");
                int destroyed = dex.findMuxSwitch(
                        "Lorg/chromium/content/browser/webcontents/WebContentsImpl;",
                        "isDestroyed", "ZJ");
                if (incognito >= 0) {
                    apkIncognito = incognito;
                }
                if (destroyed >= 0) {
                    apkDestroyed = destroyed;
                }
            }
            if (apkIncognito != Integer.MIN_VALUE || apkDestroyed != Integer.MIN_VALUE) {
                sawCaller = true;
            }
            // A build that has a measured expectation must produce exactly
            // those numbers, in both directions: testing only when already
            // non-negative let a named build pass with "not found".
            String expectation = expectationFor(arg);
            int incognito = apkIncognito == Integer.MIN_VALUE ? -1 : apkIncognito;
            int destroyed = apkDestroyed == Integer.MIN_VALUE ? -1 : apkDestroyed;
            if (expectation != null) {
                String got = "incognito=" + incognito + ",destroyed=" + destroyed;
                expect(tag(arg), "known switch map", expectation, got);
            }
            println("[" + tag(arg) + "] isIncognito=ZJ#" + incognito
                    + " isDestroyed=ZJ#" + destroyed
                    + " (" + apkJn.size() + " J/N methods)");
            // The J/N count is asserted whenever the build has a measured
            // number, including when the count is zero: an empty result is
            // exactly the multidex/parser failure the count exists to catch.
            Integer knownJn = KNOWN_JN.get(tag(arg));
            if (knownJn != null) {
                if (apkJn.isEmpty()) {
                    fail(tag(arg), "no J/N methods found; expected " + knownJn
                            + " (parser silently lost the whole class)");
                } else {
                    expect(tag(arg), "J/N method count (artifacts.lock)",
                            String.valueOf(knownJn), String.valueOf(apkJn.size()));
                }
            }
            if (apkHasProfile) {
                // Per-APK verdict, after every dex of this APK has been read.
                if (!profileAccessorSeen.containsKey(arg)) {
                    fail(arg, "Profile declares no ()J accessor across any dex; "
                            + "zero-argument methods are being dropped again");
                }
                if (!profileInterfaceSeen.containsKey(arg)) {
                    fail(arg, "Profile does not declare BrowserContextHandle "
                            + "in any dex; interfacesOf() is broken");
                }
            }
        }
        if (!sawCaller) {
            fail("all inputs", "no J/N caller dex found; nothing was actually "
                    + "verified (pass the split_chrome APK, not just base)");
        }
    }

    // ======================================================================
    // Reporting
    // ======================================================================

    private static String tag(String arg) {
        int slash = Math.max(arg.lastIndexOf('/'), arg.lastIndexOf('\\'));
        return slash < 0 ? arg : arg.substring(slash + 1);
    }

    private static void expect(String where, String what, String want, String got) {
        if (!want.equals(got)) {
            fail(where, what + ": expected " + want + ", got " + got);
        }
    }

    private static void fail(String where, String message) {
        failures++;
        System.err.println("[FAIL] " + where + ": " + message);
    }

    private static void println(String message) {
        System.out.println(message);
    }

    private HostDexTest() {}
}
