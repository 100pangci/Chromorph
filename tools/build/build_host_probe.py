# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Build the host-native PoC library as its own .so.

Why a separate library
----------------------
`cem_host_probe.cpp` asks a different question from the loader:

  * the loader answers "can the engine attach?" and its symbol map is pinned to
    the five `NativeLoader` JNI entries;
  * the PoC answers "can native code reach a real host object?" and exports two
    diagnostic entries under a different Java class.

Keeping them apart means the PoC can be shipped, loaded, and re-run without
touching the loader contract, and a change here cannot break the engine path.
`verify_jni.py` derives its expected prefix from the Java file path, so it stays
correct for both as long as each Java class has its own matching C++ file.

Output: builds/native/probe/<abi>/libcem_host_probe.so

    python tools/build/build_host_probe.py
    python tools/build/build_host_probe.py --abis arm64-v8a
"""

from __future__ import annotations

import argparse
import re
import shutil
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402

SOURCE_DIR = cc.REPO_ROOT / "loader" / "native"
OUT_ROOT = cc.BUILDS_DIR / "native" / "probe"
SOURCES = ["cem_host_probe.cpp"]
MIN_API = 31

# The two entries the Java class declares. Both obey the loader's rule that a
# JNI export returns a jstring/jboolean, never a C++ RAII type.
REQUIRED_EXPORTS = {
    "Java_org_cem_loader_nativebridge_HostNativeProbe_nativeReadIsIncognito",
    "Java_org_cem_loader_nativebridge_HostNativeProbe_nativeSymbolExported",
}


def ndk_prebuilt() -> Path:
    ndk = cc.android_ndk_root()
    for abi in ("windows-x86_64", "linux-x86_64", "darwin-x86_64"):
        cand = ndk / "toolchains" / "llvm" / "prebuilt" / abi
        if cand.exists():
            return cand
    raise cc.CemError(f"no NDK prebuilt toolchain found under {ndk}")


def tool(name: str) -> Path:
    root = ndk_prebuilt() / "bin"
    for candidate in (root / name, root / f"{name}.exe"):
        if candidate.exists():
            return candidate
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
    if out_dir.exists():
        shutil.rmtree(out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)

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
        obj = out_dir / f"{Path(src).stem}.o"
        cmd = [str(clang), *common, "-c", str(SOURCE_DIR / src), "-o", str(obj)]
        proc = subprocess.run(cmd, capture_output=True, text=True, errors="replace")
        if proc.returncode != 0:
            cc.error(f"{abi}: {src} failed to compile")
            for line in (proc.stderr or "").splitlines()[:20]:
                print("   ", line)
            return None
        objects.append(obj)

    soname = out_dir / "libcem_host_probe.so"
    cmd = [
        str(clang), *common,
        "-shared",
        # Same reasoning as the loader: this .so is dlopen'd inside the host
        # process, whose linker namespace does not contain libc++_shared.so.
        "-static-libstdc++",
        # Only the two diagnostic entries are visible; everything else is local.
        "-Wl,--version-script," + str(_version_script(out_dir)),
        "-Wl,-soname,libcem_host_probe.so",
        "-Wl,--build-id=sha1",
        "-Wl,-z,max-page-size=16384",
        "-o", str(soname),
        *[str(o) for o in objects],
    ]
    proc = subprocess.run(cmd, capture_output=True, text=True, errors="replace")
    if proc.returncode != 0:
        cc.error(f"{abi}: link failed")
        for line in (proc.stderr or "").splitlines()[:20]:
            print("   ", line)
        return None

    nm = tool("llvm-nm")
    proc = subprocess.run([str(nm), "-D", "--defined-only", str(soname)],
                          capture_output=True, text=True, errors="replace")
    exported = {line.split()[-1] for line in proc.stdout.splitlines()
                if line.strip() and " T " in line}
    missing = REQUIRED_EXPORTS - exported
    if missing:
        cc.error(f"{abi}: built .so is missing exports: {sorted(missing)}")
        return None

    readelf = tool("llvm-readelf")
    proc = subprocess.run([str(readelf), "-d", str(soname)],
                          capture_output=True, text=True, errors="replace")
    needed = [line.split("[")[1].rstrip("]")
              for line in proc.stdout.splitlines() if "(NEEDED)" in line]
    unexpected = [n for n in needed
                  if not n.startswith(("libc.so", "libm.so", "libdl.so"))]
    if unexpected:
        cc.error(f"{abi}: unexpected DT_NEEDED entries {unexpected}; the probe "
                 "must link only system libraries to load inside the host")
        return None

    subprocess.run([str(tool("llvm-strip")), "--strip-unneeded", str(soname)],
                   check=False, capture_output=True)
    cc.ok(f"{abi}: {cc.rel(soname)} ({cc.human_size(soname.stat().st_size)}), "
          f"{len(exported)} exports, NEEDED={needed}")
    return soname


def _version_script(out_dir: Path) -> Path:
    path = out_dir / "cem_host_probe.map"
    path.write_text(
        "{\n  global:\n"
        + "".join(f"    {name};\n" for name in sorted(REQUIRED_EXPORTS))
        + "  local:\n    *;\n};\n",
        encoding="utf-8",
    )
    return path


def check_source() -> int:
    """Verify the probe's JNI surface without compiling.

    The two things that break silently are a renamed export and a Java/native
    signature drift. Both are checked here so the test suite catches them on a
    machine without the NDK, and so a build failure cannot leave a stale .so
    that the probe then loads at runtime.
    """
    java = cc.REPO_ROOT / "loader" / "lsposed" / "src" / "main" / "java" / "org" \
        / "cem" / "loader" / "nativebridge" / "HostNativeProbe.java"
    cpp = SOURCE_DIR / "cem_host_probe.cpp"
    missing = [p for p in (java, cpp) if not p.exists()]
    if missing:
        cc.error("missing sources: " + ", ".join(cc.rel(p) for p in missing))
        return 1
    java_text = java.read_text(encoding="utf-8", errors="replace")
    cpp_text = cpp.read_text(encoding="utf-8", errors="replace")
    declared = {m.group(1) for m in re.finditer(
        r"private\s+static\s+native\s+[\w.<>\[\]?]+\s+(\w+)\s*\(", java_text)}
    # REQUIRED_EXPORTS holds fully qualified symbols; compare on the method name.
    prefix = "Java_org_cem_loader_nativebridge_HostNativeProbe_"
    exported = {name[len(prefix):] for name in REQUIRED_EXPORTS
                if re.search(re.escape(name) + r"\s*\(", cpp_text)}
    expected = {"nativeReadIsIncognito", "nativeSymbolExported"}
    problems = []
    if declared != expected:
        problems.append(f"Java declares {sorted(declared)}, expected {sorted(expected)}")
    if exported != expected:
        problems.append(f"C++ exports {sorted(exported)}, expected {sorted(expected)}")
    if problems:
        for p in problems:
            cc.error(p)
        return 1
    cc.ok("host probe JNI surface consistent: 2 entry points")
    return 0


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Build libcem_host_probe.so")
    parser.add_argument("--abis", default="arm64-v8a,armeabi-v7a",
                        help="comma-separated ABIs")
    parser.add_argument("--check", action="store_true",
                        help="verify the JNI surface only, no compilation")
    args = parser.parse_args(argv)

    if args.check:
        return check_source()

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
    cc.ok(f"host probe libraries under {cc.rel(OUT_ROOT)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
