# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Build the engine smoke host APK.

The smoke host is the only artifact that proves an engine binary really loads
and runs on a device. It was previously an ad-hoc build whose inputs were not
in the repository; this script makes it reproducible:

    python tests/engine-smoke/build_smoke_apk.py --engine builds/engine/libcem_engine.so

Steps: compile the C shim with the NDK, dex the Java activity, assemble with
aapt2, align, and sign with the project's debug key. Every step fails loudly;
there is no "best effort" path, because a smoke APK that quietly omits the
engine would still install and still print a report.

The engine is copied into the APK's native library directory under a private
name so the shim can dlopen it by absolute path even before the real loader
exists. It is stored uncompressed: dlopen from a compressed zip entry is not
possible, and the APK is a test artifact, not a distributable.
"""

from __future__ import annotations

import argparse
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO_ROOT = HERE.parents[1]
sys.path.insert(0, str(REPO_ROOT))

from tools.build import jrun  # noqa: E402
from tools.lib import cem_common as cc  # noqa: E402

PACKAGE = "dev.cem.smoke"
ACTIVITY = "EngineSmoke"
# The APK layout directory uses the Android name (arm64-v8a); the clang
# --target flag needs the GNU triple. Concatenating the two produced
# "--target=arm64-v8a31", which clang accepts silently but resolves with no
# Android sysroot, so every system header was "not found".
ABI = "arm64-v8a"
CLANG_TRIPLE = "aarch64-linux-android"
MIN_API = 31
TARGET_SDK = 36
OUT_ROOT = cc.BUILDS_DIR / "tests" / "engine-smoke"


def tool(name: str, root: Path) -> Path:
    for suffix in (".exe", ".bat", ""):
        candidate = root / (name + suffix)
        if candidate.exists():
            return candidate
    raise cc.CemError(f"{name} not found in {root}")


def ndk_bin() -> Path:
    ndk = cc.android_ndk_root()
    for abi in ("windows-x86_64", "linux-x86_64", "darwin-x86_64"):
        cand = ndk / "toolchains" / "llvm" / "prebuilt" / abi / "bin"
        if cand.exists():
            return cand
    raise cc.CemError(f"no NDK prebuilt toolchain under {ndk}")


def generate_export_header(out: Path) -> Path:
    """Emits the expected export list from the version script.

    The map is the single source of truth for the ABI; a hand-copied C array
    drifted silently (it kept reporting 25/25 after the map changed). Parsing
    the map here means the smoke test fails when an export is added to one and
    not the other.
    """
    map_path = cc.REPO_ROOT / "engine" / "exports" / "cem_engine.map"
    text = map_path.read_text(encoding="utf-8")
    if "global:" not in text or "local:" not in text:
        raise cc.CemError(f"{map_path} has no global/local sections")
    body = text.split("global:", 1)[1].split("local:", 1)[0]
    symbols = []
    for line in body.splitlines():
        line = line.strip()
        if not line or line.startswith(("/*", "//", "*")):
            continue
        name = line.rstrip(";").strip()
        if name and name != "*":
            symbols.append(name)
    if not symbols:
        raise cc.CemError(f"{map_path} lists no symbols")
    for name in symbols:
        if not name.startswith("cem_") or not all(
                c.isalnum() or c == "_" for c in name):
            raise cc.CemError(f"unexpected symbol in {map_path}: {name!r}")
    header = out / "obj" / "cem_smoke_exports.h"
    header.parent.mkdir(parents=True, exist_ok=True)
    lines = [
        "/* Generated from engine/exports/cem_engine.map by build_smoke_apk.py.",
        " * Do not edit: the map is the ABI contract. */",
        "#ifndef CEM_SMOKE_EXPORTS_H_",
        "#define CEM_SMOKE_EXPORTS_H_",
        "",
        "static const char* const kSmokeExports[] = {",
    ]
    lines += [f'    "{name}",' for name in symbols]
    lines += [
        "};",
        "static const unsigned long kSmokeExportCount =",
        "    sizeof(kSmokeExports) / sizeof(kSmokeExports[0]);",
        "",
        "#endif  /* CEM_SMOKE_EXPORTS_H_ */",
        "",
    ]
    header.write_text("\n".join(lines), encoding="utf-8", newline="\n")
    cc.ok(f"export header: {len(symbols)} symbols from cem_engine.map")
    return header


def build_shim(out: Path) -> Path:
    clang = tool("clang++", ndk_bin())
    obj = out / "obj" / "engine_smoke.o"
    obj.parent.mkdir(parents=True, exist_ok=True)
    header = generate_export_header(out)
    common = [
        "-std=c++20", "-fPIC", "-O2", "-Wall", "-Wextra",
        "-Wno-unused-parameter",
        f"--target={CLANG_TRIPLE}{MIN_API}",
        f"-I{header.parent}",
    ]
    for cmd, what in (
        ([str(clang), *common, "-c", str((HERE / "engine_smoke.c").resolve()),
          "-o", str(obj)], "compile"),
        # -llog: the shim declares __android_log_print itself (see
        # engine_smoke.c) instead of including <android/log.h>, but a
        # declaration alone does not satisfy the linker. Without liblog,
        # System.loadLibrary() fails at runtime with
        # `cannot locate symbol "__android_log_print"` -- measured on the
        # device before this flag was added.
        ([str(clang), *common, "-shared", "-static-libstdc++",
          "-Wl,-soname,libengine_smoke.so", "-Wl,-z,max-page-size=16384",
          "-o", str(out / "libengine_smoke.so"), str(obj), "-llog"], "link"),
    ):
        proc = subprocess.run(cmd, capture_output=True, text=True, errors="replace")
        if proc.returncode != 0:
            raise cc.CemError(f"shim {what} failed:\n{proc.stderr[:2000]}")
    return out / "libengine_smoke.so"


def build_java(tc_root: Path, platform_jar: Path, out: Path) -> Path:
    javac = cc.java_tool("javac")
    classes = out / "classes"
    classes.mkdir(parents=True, exist_ok=True)
    proc = subprocess.run(
        [str(javac), "--release", "17", "-encoding", "UTF-8", "-cp", str(platform_jar),
         "-d", str(classes), str(HERE / f"{ACTIVITY}.java")],
        capture_output=True, text=True, errors="replace")
    if proc.returncode != 0:
        raise cc.CemError(f"javac failed:\n{proc.stdout}{proc.stderr}")
    d8 = tool("d8", tc_root)
    dex = out / "dex"
    dex.mkdir(parents=True, exist_ok=True)
    proc = jrun.run_java([str(d8), "--lib", str(platform_jar),
                          "--min-api", str(MIN_API),
                          "--output", str(dex),
                          *[str(p) for p in sorted(classes.rglob("*.class"))]])
    if not proc.ok:
        raise cc.CemError(f"d8 failed:\n{proc.tail()}")
    return dex


def build_resources(tc_root: Path, platform_jar: Path, out: Path) -> Path:
    aapt2 = tool("aapt2", tc_root)
    flat = out / "res-flat"
    flat.mkdir(parents=True, exist_ok=True)
    res_dir = out / "res" / "values"
    res_dir.mkdir(parents=True, exist_ok=True)
    shutil.copy2(HERE / "strings.xml", res_dir / "strings.xml")
    proc = subprocess.run([str(aapt2), "compile", "--dir", str(out / "res"),
                           "-o", str(flat)], capture_output=True, text=True,
                          errors="replace")
    if proc.returncode != 0:
        raise cc.CemError(f"aapt2 compile failed:\n{proc.stderr[:2000]}")
    base = out / "resources.apk"
    proc = subprocess.run(
        [str(aapt2), "link", "-o", str(base), "-I", str(platform_jar),
         "--manifest", str(HERE / "AndroidManifest.xml"),
         "--min-sdk-version", str(MIN_API),
         "--target-sdk-version", str(TARGET_SDK),
         "--version-code", "1", "--version-name", "1.0",
         *[str(p) for p in sorted(flat.glob("*.flat"))]],
        capture_output=True, text=True, errors="replace")
    if proc.returncode != 0:
        raise cc.CemError(f"aapt2 link failed:\n{proc.stderr[:2000]}")
    return base


def package(out: Path, resources: Path, dex: Path, shim: Path,
            engine: Path) -> Path:
    unsigned = out / "unsigned.apk"
    if unsigned.exists():
        unsigned.unlink()
    shutil.copy2(resources, unsigned)
    with zipfile.ZipFile(unsigned, "a") as zf:
        for d in sorted(dex.glob("classes*.dex")):
            zf.write(d, d.name)
        # Both .so files are stored, not deflated: the dynamic linker maps them
        # straight out of the APK's uncompressed region, and a statically
        # linked engine must be a single contiguous mapped file.
        zf.write(shim, f"lib/{ABI}/{shim.name}", compress_type=zipfile.ZIP_STORED)
        zf.write(engine, f"lib/{ABI}/{engine.name}",
                 compress_type=zipfile.ZIP_STORED)
    return unsigned


def align(tc_root: Path, unsigned: Path, out: Path) -> Path:
    zipalign = tool("zipalign", tc_root)
    aligned = out / "smoke-aligned.apk"
    # 16 KB: Android 15+ devices ship 16 KB pages, and an uncompressed .so
    # aligned to only 4 KB cannot be mapped on them. '-p' means 4 KB and
    # cannot be combined with '-P'.
    proc = jrun.run_java([str(zipalign), "-P", "16", "-f", "4", str(unsigned),
                          str(aligned)])
    if not proc.ok:
        raise cc.CemError(f"zipalign failed:\n{proc.tail()}")
    return aligned


def sign(aligned: Path, out: Path) -> Path:
    """Signs with the same debug key as the module APK.

    This used to create its own keystore at the same path with alias
    "cem-debug" and password "android". Once build_module.py had created
    builds/keys/cem-debug.keystore (alias "cem"), this script skipped creation,
    signed with the wrong alias/password, and failed with "keystore password
    was incorrect". Delegating to the module's signing routine keeps one debug
    key and one verify step for every local artifact.
    """
    from tools.build import build_module

    final = out / "smoke-signed.apk"
    return build_module.step_sign(build_module.Toolchain(), aligned, final)


def main(argv=None) -> int:
    p = argparse.ArgumentParser(description="Build the engine smoke host APK")
    p.add_argument("--engine", required=True, type=Path,
                   help="libcem_engine.so to bundle")
    p.add_argument("--clean", action="store_true")
    args = p.parse_args(argv)
    try:
        engine = args.engine.resolve()
        if not engine.is_file():
            raise cc.CemError(f"engine not found: {engine}")
        if args.clean and OUT_ROOT.exists():
            shutil.rmtree(OUT_ROOT)
        out = OUT_ROOT
        out.mkdir(parents=True, exist_ok=True)
        build_tools = cc.android_build_tools()
        platform_jar = cc.android_platform_jar()
        cc.info(f"engine: {engine} ({cc.human_size(engine.stat().st_size)})")
        shim = build_shim(out)
        cc.ok(f"shim: {cc.rel(shim)}")
        dex = build_java(build_tools, platform_jar, out)
        cc.ok("dexed")
        resources = build_resources(build_tools, platform_jar, out)
        cc.ok("resources linked")
        unsigned = package(out, resources, dex, shim, engine)
        aligned = align(build_tools, unsigned, out)
        final = sign(aligned, out)
        cc.ok(f"smoke APK: {cc.rel(final)} "
              f"({cc.human_size(final.stat().st_size)})")
        return 0
    except cc.CemError as exc:
        cc.error(str(exc))
        return 1
    finally:
        jrun.sweep_orphans(quiet=True)


if __name__ == "__main__":
    raise SystemExit(main())
