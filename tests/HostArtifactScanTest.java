// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Pure JVM tests. Optional APK mode only reports static discovery, never live access. */
public final class HostArtifactScanTest {
    private static final String CALLER =
            "Lorg/chromium/content/browser/webcontents/WebContentsImpl;";

    private static int lookup(List<HostDex> dexes, String method) {
        return HostArtifactScan.muxSwitch(dexes, CALLER, method, "()Z", "ZJ", "(IJ)Z");
    }

    private static String status(int result) {
        if (result == HostDex.AMBIGUOUS) return "AMBIGUOUS";
        return result >= 0 ? "UNIQUE" : "UNAVAILABLE";
    }

    private static int instances(List<HostDex> dexes, String owner, String name, String descriptor) {
        int owners = 0, matches = 0;
        for (HostDex dex : dexes) {
            owners += dex.classDefinitionCount(owner);
            for (String[] method : dex.declaredMethods(owner)) {
                int flags = Integer.parseInt(method[2]);
                if (!java.lang.reflect.Modifier.isStatic(flags)
                        && !java.lang.reflect.Modifier.isAbstract(flags)
                        && (name == null || name.equals(method[0]))
                        && (descriptor == null ? method[1].startsWith("()") : descriptor.equals(method[1]))) {
                    matches++;
                }
            }
        }
        return owners == 1 ? matches : -1;
    }

    /** Count shape-only frame identity accessor/reverse-lookup pairs. */
    private static int frameIdentityPairs(List<HostDex> dexes, String frame,
                                          String contents, String frameReturn) {
        Set<String> idTypes = new HashSet<>();
        for (HostDex dex : dexes) {
            for (String[] method : dex.declaredMethods(frame)) {
                int flags = Integer.parseInt(method[2]);
                String descriptor = method[1];
                if (!java.lang.reflect.Modifier.isStatic(flags)
                        && !java.lang.reflect.Modifier.isAbstract(flags)
                        && descriptor.startsWith("()L")) {
                    idTypes.add(descriptor.substring(2));
                }
            }
        }
        int pairs = 0;
        for (String idType : idTypes) {
            String lookup = "(" + idType + ")" + frameReturn;
            if (instances(dexes, contents, null, lookup) == 1) pairs++;
        }
        return pairs;
    }

    private static void scan(String[] args) throws IOException {
        if (!"--scan".equals(args[0]) || args.length < 3) {
            throw new IllegalArgumentException("usage: --scan <process-abi> <apk> ...");
        }
        List<File> apks = new ArrayList<>();
        List<HostDex> dexes = new ArrayList<>();
        for (int i = 2; i < args.length; i++) {
            File apk = new File(args[i]);
            apks.add(apk);
            dexes.addAll(HostArtifactScan.readDexes(apk));
        }
        String id = HostArtifactScan.buildId(apks, args[1]);
        // Report observable signatures only. Neither RFH overload registers
        // a document-start script. An Origin return type cannot prove its use.
        String frame = "Lorg/chromium/content/browser/framehost/RenderFrameHostImpl;";
        String execute = "executeJavaScriptInIsolatedWorld";
        String callback = "Lorg/chromium/content_public/browser/JavaScriptCallback;)V";
        int accessors = instances(dexes, CALLER, "getNativePointer", "()J");
        boolean namedMain = instances(dexes, CALLER, "getMainFrame", null) == 1
                && instances(dexes, frame, "getMainFrame", null) == 1;
        int frameReturnShapes = instances(dexes, frame, null,
                "()Lorg/chromium/content_public/browser/RenderFrameHost;");
        int contentsReturnShapes = instances(dexes, CALLER, null,
                "()Lorg/chromium/content_public/browser/RenderFrameHost;");
        int identityPairs = frameIdentityPairs(dexes, frame, CALLER,
                "Lorg/chromium/content_public/browser/RenderFrameHost;");
        System.out.println("{\"native_build_id\":" + (id == null ? "null" : "\"" + id + "\"")
                + ",\"unique_pointer_accessor\":" + (accessors == 1)
                + ",\"both_named_main_frame_getters\":" + namedMain
                + ",\"rfh_frame_return_shapes\":" + frameReturnShapes
                + ",\"webcontents_frame_return_shapes\":" + contentsReturnShapes
                + ",\"generic_frame_identity_pairs\":" + identityPairs
                + ",\"generic_frame_lookup_supported\":"
                + (frameReturnShapes == 1 && contentsReturnShapes >= 1 && identityPairs == 1)
                + ",\"named_global_frame_id_getter\":"
                + (instances(dexes, frame, "getGlobalRenderFrameHostId", null) == 1)
                + ",\"rfh_string_callback_shapes\":"
                + instances(dexes, frame, null, "(Ljava/lang/String;" + callback)
                + ",\"rfh_execute_string_callback\":"
                + instances(dexes, frame, execute, "(Ljava/lang/String;" + callback)
                + ",\"rfh_execute_string_int_callback\":"
                + instances(dexes, frame, execute, "(Ljava/lang/String;I" + callback)
                + ",\"rfh_origin_return_shapes\":"
                + instances(dexes, frame, null, "()Lorg/chromium/url/Origin;")
                + ",\"dex_count\":" + dexes.size()
                + ",\"webcontents.isIncognito\":\"" + status(lookup(dexes, "isIncognito"))
                + "\",\"webcontents.isDestroyed\":\"" + status(lookup(dexes, "isDestroyed"))
                + "\"}");
    }

    private static void check(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }

    /** One real class_data definition per image, both method_ids in both images. */
    private static HostDex dex(boolean proxy, int number, boolean nativeMethod) {
        return dex(proxy, number, nativeMethod, "isIncognito");
    }

    private static HostDex dex(boolean proxy, int number, boolean nativeMethod, String name) {
        String[] strings = {"LJ/N;", CALLER, "I", "J", "Z", "ZJ", name, "ZIJ"};
        ByteBuffer b = ByteBuffer.allocate(640).order(ByteOrder.LITTLE_ENDIAN);
        b.put("dex\n035\0".getBytes(StandardCharsets.US_ASCII));
        int data = 400;
        b.position(0x38);
        b.putInt(strings.length).putInt(112);  // strings
        b.putInt(5).putInt(144);               // types
        b.putInt(2).putInt(164);               // proto_ids
        b.position(0x58);
        b.putInt(2).putInt(188);               // methods
        b.putInt(1).putInt(204);               // class_defs
        for (int i = 0; i < strings.length; i++) {
            b.putInt(112 + 4 * i, data);
            byte[] encoded = strings[i].getBytes(StandardCharsets.US_ASCII);
            b.position(data);
            b.put((byte) encoded.length).put(encoded).put((byte) 0);
            data = b.position();
        }
        b.position(144);
        for (int i = 0; i < 5; i++) b.putInt(i);
        b.putInt(7).putInt(4).putInt(236);     // (IJ)Z
        b.putInt(4).putInt(4).putInt(0);       // ()Z
        b.putShort((short) 0).putShort((short) 0).putInt(5);
        b.putShort((short) 1).putShort((short) 1).putInt(6);
        b.putInt(204, proxy ? 0 : 1);
        b.putInt(204 + 24, 244);
        b.position(236);
        b.putInt(2).putShort((short) 2).putShort((short) 3);
        // ULEB128 class data. Static native declaration or a virtual caller.
        if (proxy) {
            b.put(new byte[]{0, 0, 1, 0, 0});
            if (nativeMethod) b.put((byte) 0x89).put((byte) 2);
            else b.put((byte) 9);
            b.put((byte) 0);
        } else {
            b.put(new byte[]{0, 0, 0, 1, 1, 1, (byte) 0x80, 2});  // code_off = 256
            b.putShort(256, (short) 3).putShort(260, (short) 3);
            b.putInt(268, 5);
            b.position(272);
            b.putShort((short) 0x13).putShort((short) number);
            b.putShort((short) 0x3071).putShort((short) 0).putShort((short) 0x210);
        }
        return HostDex.fromBuffer(b);
    }

    private static void headerCases() throws IOException {
        ByteBuffer b = ByteBuffer.allocate(144).order(ByteOrder.LITTLE_ENDIAN);
        b.put("dex\n039\0".getBytes(StandardCharsets.US_ASCII));
        b.putInt(0x20, b.capacity()).putInt(0x24, 112).putInt(0x28, 0x12345678);
        check(HostArtifactScan.readSingleDex(new DataInputStream(
                new ByteArrayInputStream(b.array())), b.capacity()) != null, "standalone DEX");
        for (int offset : new int[]{0, 3, 4, 5, 6, 7, 0x20, 0x24, 0x28}) {
            byte[] changed = b.array().clone();
            changed[offset] = 1;
            if (offset == 5) {
                changed[5] = '4';
                changed[6] = '1';
            }
            try {
                HostArtifactScan.readSingleDex(new DataInputStream(
                        new ByteArrayInputStream(changed)), changed.length);
                throw new AssertionError("accepted bad header at " + offset);
            } catch (IOException expected) {
                // No partial result for malformed or unsupported input.
            }
        }
    }

    private static void dexCases() {
        HostDex declaration = dex(true, 0, true);
        HostDex first = dex(false, 7, false);
        HostDex changed = dex(false, 19, false);
        String method = "isIncognito";
        check(lookup(Arrays.asList(declaration, first), method) == 7, "base and split");
        check(lookup(Arrays.asList(declaration, dex(false, 0, false)), method) == 0,
                "first JNI Zero alias is zero");
        check(lookup(Arrays.asList(declaration, first, dex(false, 2, false, "other")), method)
                == HostDex.AMBIGUOUS, "shadowing class without matching caller");
        check(lookup(Arrays.asList(changed, declaration), method) == 19, "upgrade, reverse order");
        check(lookup(Arrays.asList(first), method) == -1, "reference is not a declaration");
        check(instances(Arrays.asList(first), CALLER, method, "()Z") == 1, "instance signature");
        check(instances(Arrays.asList(first), CALLER, null, "()Z") == 1, "shape only");
        check(instances(Arrays.asList(first), CALLER, method, null) == 1, "named getter");
        check(instances(Arrays.asList(first), CALLER, "other", null) == 0,
                "renamed getter is not a named getter");
        check(instances(Arrays.asList(first), CALLER, method, "()J") == 0, "wrong result");
        check(instances(Arrays.asList(first, first), CALLER, method, "()Z") == -1,
                "ambiguous instance owner");
        check(instances(Arrays.asList(declaration), "LJ/N;", "ZJ", "(IJ)Z") == 0,
                "exclude static methods");
        check(lookup(Arrays.asList(declaration), method) == -1, "missing caller");
        check(lookup(Arrays.asList(dex(true, 0, false), first), method) == -1, "not native");
        check(lookup(Arrays.asList(declaration, first), "isDestroyed") == -1, "different caller");
        check(lookup(Arrays.asList(declaration, first, changed), method) == HostDex.AMBIGUOUS,
                "late split conflict");
        check(lookup(Arrays.asList(changed, declaration, first), method) == HostDex.AMBIGUOUS,
                "conflict in reverse order");
        check(lookup(Arrays.asList(declaration, first, first), method) == HostDex.AMBIGUOUS,
                "two owners with the same switch");
        check(lookup(Arrays.asList(declaration, first, declaration), method) == HostDex.AMBIGUOUS,
                "duplicate proxy declaration");
    }

    private static byte[] elf(int machine, int id) {
        ByteBuffer b = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN);
        b.put(new byte[]{127, 'E', 'L', 'F', 2, 1, 1});
        b.putShort(16, (short) 3).putShort(18, (short) machine);
        b.putLong(32, 64).putShort(54, (short) 56).putShort(56, (short) 1);
        b.putInt(64, 4).putLong(72, 128).putLong(96, 20);  // PT_NOTE
        b.position(128);
        b.putInt(4).putInt(4).putInt(3).putInt(0x554e47).putInt(id);
        return b.array();
    }

    private static void entry(ZipOutputStream zip, String path, byte[] data) throws IOException {
        zip.putNextEntry(new ZipEntry(path));
        zip.write(data);
        zip.closeEntry();
    }

    private static void nativeCases() throws IOException {
        byte[] arm = elf(183, 0x12345678);
        String abi = "arm64-v8a";
        ByteArrayInputStream shortReads = new ByteArrayInputStream(arm) {
            @Override public int read(byte[] b, int off, int len) {
                return super.read(b, off, Math.min(len, 7));
            }
        };
        check("78563412".equals(HostArtifactScan.readBuildId(shortReads, arm.length, abi)),
                "read prefix across short reads");
        check(HostArtifactScan.readBuildId(new ByteArrayInputStream(arm), arm.length, "x86_64")
                == null, "wrong machine under correct path");
        try {
            HostArtifactScan.readBuildId(new ByteArrayInputStream(arm), arm.length + 1, abi);
            throw new AssertionError("truncated native entry");
        } catch (EOFException expected) {
            // Unknown tail must not count as a complete read.
        }
        Path apk = Files.createTempFile("chromorph-abi-", ".apk");
        try {
            try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(apk))) {
                entry(out, "lib/x86_64/libchrome.so", elf(62, 42));
                entry(out, "lib/arm64-v8a/libchrome.so", arm);
                entry(out, "classes.dex", new byte[10]);
            }
            File file = apk.toFile();
            check("78563412".equals(HostArtifactScan.buildId(Arrays.asList(file), abi)),
                    "only matching ABI");
            check("2a000000".equals(HostArtifactScan.buildId(Arrays.asList(file), "x86_64")),
                    "other ABI");
            check(HostArtifactScan.buildId(Arrays.asList(file), "x86") == null, "no such ABI");
            check(HostArtifactScan.buildId(Arrays.asList(file, file), abi) == null,
                    "duplicate matching library");
            try {
                HostArtifactScan.readDexes(file);
                throw new AssertionError("skipped corrupt split DEX");
            } catch (IOException expected) {
                // No other split is allowed to mask this failure.
            }
        } finally {
            Files.deleteIfExists(apk);
        }
    }

    public static void main(String[] args) throws IOException {
        if (args.length > 0) {
            scan(args);
            return;
        }
        headerCases();
        dexCases();
        nativeCases();
        System.out.println("OK: split DEX ownership, platform ABI and complete native reads");
    }
}
