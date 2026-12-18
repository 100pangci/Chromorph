# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Build libcem_loader.so with the NDK, without a Chromium checkout.

The loader talks to the host only through dlopen/dlsym and to the engine only
through the C ABI in engine/exports/cem_engine_api.h, so it has no Chromium
dependency. That is what makes it shippable inside the LSPosed module APK: the
engine needs a full Chromium tree and a Linux build host, but the loader needs
neither.

Output: builds/native/jni/<abi>/libcem_loader.so, which build_module.py bundles.

    python tools/build/build_loader_native.py
    python tools/build/build_loader_native.py --abis arm64-v8a
"""

from __future__ import annotations

import argparse
import shutil
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402

SOURCE_DIR = cc.REPO_ROOT / "loader" / "native"
OUT_ROOT = cc.BUILDS_DIR / "native" / "jni"

SOURCES = [
    "host_symbols.cpp",
    "cem_loader.cpp",
    "cem_loader_jni.cpp",
]

# Android API level the loader targets. Matches the engine NDK setting in
# upstream.lock (ndk.api). Keep in sync with CEM_EXPECTED_CHROMIUM_TAG usage.
MIN_API = 31

VERSION_SCRIPT = SOURCE_DIR / "cem_loader.map"


def ndk_prebuilt() -> Path:
    ndk = cc.android_ndk_root()
    for abi in ("windows-x86_64", "linux-x86_64", "darwin-x86_64"):
        cand = ndk / "toolchains" / "llvm" / "prebuilt" / abi
        if cand.exists():
            return cand
    raise cc.CemError(f"no NDK prebuilt toolchain found under {ndk}")


def tool(name: str) -> Path:
    root = ndk_prebuilt() / "bin"
    exe = root / name
    if exe.exists():
        return exe
    exe = root / f"{name}.exe"
    if exe.exists():
        return exe
    raise cc.CemError(f"{name} not found in {root}")


def build_abi(abi: str) -> Path | None:
    target = {
        "arm64-v8a": "aarch64-linux-android",
        "armeabi-v7a": "armv7a-linux-androideabi",
        "x86_64": "x86_64-linux-android",
        "x86": "i686-linux-android",
    }.get(abi)
    if not target:
        cc.warn(f"{abi}: unsupported ABI, skipping")
        return None

    out_dir = OUT_ROOT / abi
    obj_dir = out_dir / "obj"
    if out_dir.exists():
        shutil.rmtree(out_dir)
    obj_dir.mkdir(parents=True, exist_ok=True)

    clang = tool("clang++")
    common = [
        "-std=c++20",
        "-fPIC",
        "-fvisibility=hidden",
        "-O2",
        "-Wall",
        "-Wextra",
        "-Wno-unused-parameter",
        f"--target={target}{MIN_API}",
        "-I", str(cc.REPO_ROOT),
    ]

    objects = []
    for src in SOURCES:
        obj = obj_dir / f"{Path(src).stem}.o"
        cmd = [str(clang), *common, "-c", str(SOURCE_DIR / src), "-o", str(obj)]
        proc = subprocess.run(cmd, capture_output=True, text=True, errors="replace")
        if proc.returncode != 0:
            cc.error(f"{abi}: {src} failed to compile")
            for line in (proc.stderr or "").splitlines()[:20]:
                print("   ", line)
            return None
        objects.append(obj)

    soname = out_dir / "libcem_loader.so"
    cmd = [
        str(clang), *common,
        "-shared",
        # Static libc++: the module is dlopen'd inside the *host* process, whose
        # linker namespace contains only the host's own libraries. Measured on
        # Chrome 158 (measured on the test device): a shared libc++ build fails with
        #   dlopen failed: library "libc++_shared.so" not found ... in namespace clns-10
        # because Chrome ships libc++ statically inside libchrome.so and the
        # module cannot inject a new namespace member. -static-libstdc++ links
        # the C++ runtime into the .so itself, so the only remaining DT_NEEDED
        # entries are system libraries that are always in the default namespace.
        "-static-libstdc++",
        "-Wl,--version-script=" + str(VERSION_SCRIPT),
        "-Wl,-soname,libcem_loader.so",
        "-Wl,--build-id=sha1",
        "-Wl,-z,max-page-size=16384",  # required for 16 KiB-page Android 15+
        "-o", str(soname),
        *[str(o) for o in objects],
    ]
    proc = subprocess.run(cmd, capture_output=True, text=True, errors="replace")
    if proc.returncode != 0:
        cc.error(f"{abi}: link failed")
        for line in (proc.stderr or "").splitlines()[:20]:
            print("   ", line)
        return None

    # Verify the exported symbol set matches the Java contract.
    nm = tool("llvm-nm")
    proc = subprocess.run([str(nm), "-D", "--defined-only", str(soname)],
                          capture_output=True, text=True, errors="replace")
    exported = {line.split()[-1] for line in proc.stdout.splitlines()
                if line.strip() and " T " in line}
    required = {
        "Java_org_cem_loader_nativebridge_NativeLoader_nativeProbeHost",
        "Java_org_cem_loader_nativebridge_NativeLoader_nativeInitialize",
        "Java_org_cem_loader_nativebridge_NativeLoader_nativeIsInitialized",
        "Java_org_cem_loader_nativebridge_NativeLoader_nativeShutdown",
        "Java_org_cem_loader_nativebridge_NativeLoader_nativeLastReport",
        "Java_org_cem_loader_nativebridge_NativeLoader_nativeInstallUnpacked",
        "Java_org_cem_loader_nativebridge_NativeLoader_nativeListExtensions",
    }
    missing = required - exported
    if missing:
        cc.error(f"{abi}: built .so is missing JNI exports: {sorted(missing)}")
        return None

    # Strip debug info; the APK carries the release artifact.
    strip = tool("llvm-strip")
    subprocess.run([str(strip), "--strip-unneeded", str(soname)], check=False,
                   capture_output=True)
    cc.ok(f"{abi}: {cc.rel(soname)} ({cc.human_size(soname.stat().st_size)}), "
          f"{len(exported)} exported symbols")
    return soname


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Build libcem_loader.so with the NDK")
    parser.add_argument("--abis", default="arm64-v8a,armeabi-v7a",
                        help="comma-separated ABIs (default: arm64-v8a,armeabi-v7a)")
    args = parser.parse_args(argv)

    if not VERSION_SCRIPT.exists():
        cc.error(f"version script missing: {VERSION_SCRIPT}")
        return 1

    failures = 0
    for abi in [a.strip() for a in args.abis.split(",") if a.strip()]:
        try:
            if build_abi(abi) is None:
                failures += 1
        except cc.CemError as exc:
            cc.error(str(exc))
            failures += 1
    if failures:
        cc.error(f"{failures} ABI(s) failed")
        return 1
    cc.ok(f"loader libraries under {cc.rel(OUT_ROOT)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
