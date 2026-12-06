# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Compile-check the CEM native loader with the real NDK toolchain.

The loader has no Chromium dependency: it uses <jni.h> from the NDK and
dlfcn/link from the platform. That means it can be compiled for real, not
merely parsed against stubs -- and compiling for real catches everything a
stub-based check would hide (a stub JNIEnv with no GetStringUTFChars, for
example, accepted code that could never compile against the real jni.h).

The engine (engine/src/cem_engine.cc) is excluded: it needs the full Chromium
tree and is checked by build_engine.py on a Linux host.

This check uses -fsyntax-only (fast, no objects) across every supported ABI, so
an ABI-specific type or intrinsic error is caught before packaging.

    python tools/build/syntax_check_native.py
    python tools/build/syntax_check_native.py --verbose
"""

from __future__ import annotations

import argparse
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402

LOADER_DIR = cc.REPO_ROOT / "loader" / "native"
ENGINE_HEADER = cc.REPO_ROOT / "engine" / "exports"

CHECKABLE = [
    "host_symbols.cpp",
    "cem_loader.cpp",
    "cem_loader_jni.cpp",
]

TARGETS = {
    "arm64-v8a": "aarch64-linux-android31",
    "armeabi-v7a": "armv7a-linux-androideabi31",
}


def ndk_clang() -> Path:
    ndk = cc.android_ndk_root()
    for abi in ("windows-x86_64", "linux-x86_64", "darwin-x86_64"):
        candidate = ndk / "toolchains" / "llvm" / "prebuilt" / abi / "bin" / "clang++"
        if candidate.exists():
            return candidate
        exe = candidate.with_suffix(".exe")
        if exe.exists():
            return exe
    raise cc.CemError(f"clang++ not found under {ndk}")


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Compile-check the native loader")
    parser.add_argument("--verbose", action="store_true")
    args = parser.parse_args(argv)

    try:
        clang = ndk_clang()
    except cc.CemError as exc:
        cc.error(str(exc))
        return 1

    failures = 0
    for abi, target in TARGETS.items():
        for name in CHECKABLE:
            source = LOADER_DIR / name
            if not source.exists():
                cc.error(f"{name}: missing")
                failures += 1
                continue
            cmd = [
                str(clang), "-std=c++20", "-fsyntax-only",
                "-Wall", "-Wextra", "-Wno-unused-parameter",
                f"--target={target}",
                "-I", str(cc.REPO_ROOT),
                str(source),
            ]
            proc = subprocess.run(cmd, capture_output=True, text=True, errors="replace")
            if proc.returncode == 0:
                if args.verbose:
                    cc.ok(f"{abi}/{name}: ok")
            else:
                failures += 1
                cc.error(f"{abi}/{name}: errors")
                for line in proc.stderr.splitlines()[:12]:
                    print("   ", line)
    if failures:
        cc.error(f"{failures} compile check(s) failed")
        return 1
    cc.ok(f"{len(CHECKABLE)} source(s) x {len(TARGETS)} ABI(s) compile clean")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
