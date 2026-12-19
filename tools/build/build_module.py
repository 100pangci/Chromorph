# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Build the CEM LSPosed module APK without Gradle.

Gradle is deliberately avoided: it downloads daemons, spawns long-lived JVMs and
is the main source of the memory blow-ups the operator warned about. This tool
invokes aapt2 / javac / d8 / zipalign / apksigner directly, each through
jrun.run_java() so every process tree is reaped.

    python tools/build/build_module.py --debug
    python tools/build/build_module.py --release
    python tools/build/build_module.py --release --production-signing
    python tools/build/build_module.py --release --arm64-only
    python tools/build/build_module.py --clean

Outputs:
    builds/cem-module/cem-loader-<version>-<buildtype>.apk

The version comes from the repository-root version.json.  Release builds use
the historical development key by default; --production-signing requires
CHROMORPH_KEYSTORE/CHROMORPH_KEYSTORE_PASSWORD/CHROMORPH_KEY_ALIAS and signs
with a non-debug production certificate.
"""

from __future__ import annotations

import argparse
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.build import jrun  # noqa: E402
from tools.build import signing  # noqa: E402
from tools.build import version as build_version  # noqa: E402
from tools.lib import cem_common as cc  # noqa: E402

MODULE_DIR = cc.REPO_ROOT / "loader" / "lsposed"
BUILD_ROOT = cc.BUILDS_DIR / "cem-module"
XPOSED_JAR = MODULE_DIR / "third_party" / "api-82.jar"

VERSION = build_version.load_version().version_name
MIN_SDK = 31
TARGET_SDK = 36


# ---------------------------------------------------------------------------
# Toolchain
# ---------------------------------------------------------------------------


class Toolchain:
    def __init__(self) -> None:
        self.build_tools = cc.android_build_tools()
        self.platform_jar = cc.android_platform_jar()
        self.javac = cc.java_tool("javac")
        self.keytool = cc.java_tool("keytool")
        self.aapt2 = self._tool("aapt2")
        self.zipalign = self._tool("zipalign")
        self.apksigner = self._tool("apksigner")
        self.d8 = self._tool("d8")
        cc.info(f"build-tools: {self.build_tools}")
        cc.info(f"platform jar: {self.platform_jar}")

    def _tool(self, name: str) -> Path:
        for suffix in (".exe", ".bat", ""):
            candidate = self.build_tools / (name + suffix)
            if candidate.exists():
                return candidate
        raise cc.CemError(f"{name} not found in {self.build_tools}")


# ---------------------------------------------------------------------------
# Sources
# ---------------------------------------------------------------------------


# Test-only Java and assets. Production packaging must not compile or ship
# them: the acceptance harness writes a fixture extension into the profile and
# the fixture has no place in a module a user installs.
def java_sources(*, release: bool) -> list[Path]:
    src_root = MODULE_DIR / "src" / "main" / "java"
    sources = sorted(src_root.rglob("*.java"))
    if release:
        sources = [p for p in sources if not str(p).replace("\\", "/").endswith(
            "/org/cem/loader/acceptance/AcceptanceHarness.java")]
    if not sources:
        raise cc.CemError(f"no java sources under {src_root}")
    return sources


def classpath_sep() -> str:
    return ";" if cc.host_is_windows() else ":"


def classpath() -> str:
    return str(XPOSED_JAR)


# ---------------------------------------------------------------------------
# Steps
# ---------------------------------------------------------------------------


def step_compile_resources(tc: Toolchain, out: Path,
                           version: build_version.BuildVersion | None = None) -> Path:
    """Compile res/ into a flat zip with aapt2, then link into a base APK."""
    ver = version or build_version.load_version()
    res_dir = MODULE_DIR / "src" / "main" / "res"
    manifest = MODULE_DIR / "src" / "main" / "AndroidManifest.xml"
    flat_dir = out / "res-flat"
    flat_dir.mkdir(parents=True, exist_ok=True)

    if res_dir.exists() and any(res_dir.rglob("*.xml")):
        res_files = sorted(res_dir.rglob("*.xml"))
        result = jrun.run_java(
            [str(tc.aapt2), "compile", "--dir", str(res_dir), "-o", str(flat_dir)]
        )
        if not result.ok:
            raise cc.CemError(f"aapt2 compile failed:\n{result.tail()}")

    linked_apk = out / "resources.apk"
    cmd = [
        str(tc.aapt2), "link",
        "-o", str(linked_apk),
        "-I", str(tc.platform_jar),
        "--manifest", str(manifest),
        "--min-sdk-version", str(MIN_SDK),
        "--target-sdk-version", str(TARGET_SDK),
        "--version-code", str(ver.version_code),
        "--version-name", ver.version_name,
        "--java", str(out / "gen"),
    ]
    flat_files = sorted(flat_dir.glob("*.flat"))
    if flat_files:
        cmd += ["--auto-add-overlay"]
        cmd += [str(f) for f in flat_files]
    result = jrun.run_java(cmd)
    if not result.ok:
        raise cc.CemError(f"aapt2 link failed:\n{result.tail()}")
    cc.ok(f"resources linked: {cc.rel(linked_apk)}")
    return linked_apk


def step_compile_java(tc: Toolchain, out: Path, *, release: bool) -> Path:
    classes = out / "classes"
    classes.mkdir(parents=True, exist_ok=True)
    sources = java_sources(release=release)
    gen_src = out / "gen"
    if gen_src.exists():
        sources += sorted(gen_src.rglob("*.java"))

    arg_file = out / "javac.args"
    # android.jar must be on the boot classpath, not the regular classpath.
    # Java 17 javac removed -bootclasspath, so we use --release with the
    # platform jar as a normal classpath entry but suppress the JDK platform
    # classes by compiling with -source/-target and explicitly disabling the
    # implicit platform.
    args = [
        "-source", "17",
        "-target", "17",
        "-encoding", "UTF-8",
        "-Xlint:-options",
        "-proc:none",
        "-d", str(classes),
        "-classpath", str(tc.platform_jar) + classpath_sep() + classpath(),
    ]
    if release:
        args += ["-g:none"]
    args += [str(s) for s in sources]
    arg_file.write_text("\n".join(args), encoding="utf-8")

    result = jrun.run_java([str(tc.javac), f"@{arg_file}"])
    if not result.ok:
        raise cc.CemError(f"javac failed:\n{result.tail()}")
    cc.ok(f"compiled {len(sources)} java sources")
    return classes


def step_dex(tc: Toolchain, out: Path, classes: Path) -> Path:
    dex_dir = out / "dex"
    dex_dir.mkdir(parents=True, exist_ok=True)
    class_files = sorted(classes.rglob("*.class"))
    if not class_files:
        raise cc.CemError("no class files produced")
    # Hundreds of absolute paths exceed the Windows d8.bat command-line limit.
    inputs = out / "d8.inputs"
    inputs.write_text("".join(f"{c.as_posix()}\n" for c in class_files), encoding="utf-8")
    result = jrun.run_java([
        str(tc.d8),
        "--release",
        "--min-api", str(MIN_SDK),
        "--lib", str(tc.platform_jar),
        "--output", str(dex_dir),
        f"@{inputs}",
    ])
    if not result.ok:
        raise cc.CemError(f"d8 failed:\n{result.tail()}")
    dexes = sorted(dex_dir.glob("classes*.dex"))
    if not dexes:
        raise cc.CemError("d8 produced no dex files")
    cc.ok(f"dexed into {', '.join(d.name for d in dexes)}")
    return dex_dir


def engine_asset_root() -> Path:
    """Where the module build looks for a staged engine artifact.

    The engine is 120 MiB and is built on the Linux host, so it is not in the
    repository. ``builds/engine/<abi>-release/libcem_engine.so`` is the
    conventional location the build host copies it to before these tools
    package it; ``--engine-asset-dir`` overrides it.
    """
    return cc.BUILDS_DIR / "engine" / "asset"


def collect_engine_assets(override: str | None) -> list[tuple[Path, str]]:
    """Returns (local file, APK entry) pairs for a bundled engine, or []."""

    root = Path(override) if override else engine_asset_root()
    if not root.exists():
        return []
    manifest = root / "manifest.properties"
    if not manifest.exists():
        raise cc.CemError(
            f"{cc.rel(root)} exists but has no manifest.properties. A bundled "
            "engine without a trusted digest is refused by the loader; run "
            "tools/build/gen_engine_manifest.py first.")
    entries = [manifest]
    for f in sorted(root.rglob("*.so")):
        entries.append(f)
    if len(entries) < 2:
        raise cc.CemError(
            f"{cc.rel(root)} has a manifest but no engine .so; the manifest "
            "would describe nothing.")
    pairs = []
    for f in entries:
        rel = f.relative_to(root).as_posix()
        if rel == "manifest.properties":
            pairs.append((f, "assets/engine/manifest.properties"))
        else:
            # The entry name must match the manifest's `path=` field, which
            # gen_engine_manifest.py defaults to lib/<abi>/libcem_engine.so.
            pairs.append((f, rel))
    return pairs


def step_package(out: Path, resources_apk: Path, dex_dir: Path, classes: Path,
                 *, debug: bool, engine_dir: str | None = None,
                 host_pin: str | None = None,
                 arm64_only: bool = False) -> Path:
    """Assemble the APK: resources + dex + java resources + assets + jni libs."""
    unsigned = out / "unsigned.apk"
    if unsigned.exists():
        unsigned.unlink()
    shutil.copy2(resources_apk, unsigned)

    with zipfile.ZipFile(unsigned, "a", compression=zipfile.ZIP_DEFLATED) as zf:
        for dex in sorted(dex_dir.glob("classes*.dex")):
            zf.write(dex, dex.name)

        # Java resources (none expected, but keep parity with Gradle layout).
        java_res = MODULE_DIR / "src" / "main" / "resources"
        if java_res.exists():
            for f in java_res.rglob("*"):
                if f.is_file():
                    zf.write(f, str(f.relative_to(java_res)))

        # Assets (includes xposed_init).
        assets = MODULE_DIR / "src" / "main" / "assets"
        if assets.exists():
            for f in assets.rglob("*"):
                if not f.is_file():
                    continue
                entry = f.relative_to(assets).as_posix()
                if not debug and entry.startswith("acceptance/"):
                    continue
                # as_posix(): a Windows relative path would otherwise write
                # backslashes into the zip entry and Android would not find it.
                zf.write(f, "assets/" + entry)

        # Engine host pin. Only staged when the operator built the engine host
        # and passed its generated host.properties; the module never guesses a
        # package, signer or build id. Without a pin the loader does not bind.
        pin_source = Path(host_pin) if host_pin else None
        if pin_source is not None:
            if not pin_source.is_file():
                raise cc.CemError(f"engine host pin not found: {pin_source}")
            if assets.exists() and (assets / "engine" / "host.properties").exists():
                raise cc.CemError(
                    "both an assets/engine/host.properties and --engine-host-pin "
                    "were supplied; keep exactly one pin source")
            zf.write(pin_source, "assets/engine/host.properties")
            cc.info(f"bundled engine host pin from {cc.rel(pin_source)}")

        # Engine bundle. Written by the Linux build host after
        # gen_engine_manifest.py pinned its SHA-256. Packaged uncompressed
        # because the loader streams it straight into its staging file; a
        # compressed entry would need a full inflate pass for no benefit at
        # 120 MiB. The native-library loop below must not pick it up (it lives
        # under assets/engine, not builds/native), so its ABI directory name is
        # preserved exactly as the manifest wrote it.
        for local, entry in collect_engine_assets(engine_dir):
            zf.write(local, entry, compress_type=zipfile.ZIP_STORED)
            cc.info(f"bundled {entry} ({cc.human_size(local.stat().st_size)})")

        # Native libraries. build_loader_native.py writes the engine bridge to
        # builds/native/jni/<abi>/libcem_loader.so and build_host_probe.py writes the
        # host-object PoC to builds/native/probe/<abi>/libcem_host_probe.so. Without
        # the loader the module cannot call any native code at all, so its absence is
        # a hard packaging failure; the probe is diagnostic and optional.
        bundle_roots = [
            cc.BUILDS_DIR / "native" / "jni",
            cc.BUILDS_DIR / "native" / "probe",
        ]
        bundled = 0
        for jni_root in bundle_roots:
            if not jni_root.exists():
                continue
            for so in sorted(jni_root.rglob("*.so")):
                abi = so.parent.name
                if arm64_only and abi != "arm64-v8a":
                    continue
                zf.write(so, f"lib/{abi}/{so.name}")
                cc.info(f"bundled lib/{abi}/{so.name}")
                bundled += 1
        # Both libraries are required. The probe used to be optional, and that
        # produced a real failure mode: build_host_probe.py failed, packaging
        # succeeded with the stale/absent probe, the APK installed, and
        # HostNativeProbe.runObjectProbe() returned null with nothing in the log
        # saying why. A missing probe is now a build failure, not a silent gap.
        loader_root = cc.BUILDS_DIR / "native" / "jni"
        probe_root = cc.BUILDS_DIR / "native" / "probe"
        if not loader_root.exists():
            raise cc.CemError(
                "no native libraries to bundle: run tools/build/build_loader_native.py "
                "first (libcem_loader.so is required for NativeLoader to work)")
        if not probe_root.exists() or not any(probe_root.rglob("*.so")):
            raise cc.CemError(
                "libcem_host_probe.so is missing: run tools/build/build_host_probe.py. "
                "Packaging without it produces an APK whose native object probe "
                "returns null at runtime, which reads as a host gap instead of a "
                "build failure.")
        if arm64_only:
            if not any((loader_root / "arm64-v8a").glob("*.so")):
                raise cc.CemError(
                    "--arm64-only: libcem_loader.so arm64-v8a is missing")
            if not any((probe_root / "arm64-v8a").glob("*.so")):
                raise cc.CemError(
                    "--arm64-only: libcem_host_probe.so arm64-v8a is missing")
    cc.ok(f"packaged {cc.rel(unsigned)}")
    return unsigned


def step_align(tc: Toolchain, out: Path, unsigned: Path,
               *, page_size_kb: int | None = None) -> Path:
    aligned = out / "aligned.apk"
    if page_size_kb is None:
        align_args = ["-p", "-f", "4"]
    else:
        if page_size_kb not in (4, 16, 64):
            raise cc.CemError(
                f"unsupported zipalign page size: {page_size_kb} KiB")
        align_args = ["-P", str(page_size_kb), "-f", "4"]
    result = jrun.run_java([
        str(tc.zipalign), *align_args, str(unsigned), str(aligned)
    ])
    if not result.ok:
        raise cc.CemError(f"zipalign failed:\n{result.tail()}")
    return aligned


def keystore_path() -> Path:
    return signing.DEBUG_KEYSTORE


def ensure_keystore(tc: Toolchain) -> Path:
    return signing.ensure_debug_keystore(tc)


def step_sign(tc: Toolchain, aligned: Path, final: Path,
              config: signing.SigningConfig | None = None) -> Path:
    signing.sign_apk(tc, aligned, final, config or signing.debug_signing())
    return final


# ---------------------------------------------------------------------------
# Driver
# ---------------------------------------------------------------------------


def verify_apk(tc: Toolchain, apk: Path, *, debug: bool,
               arm64_only: bool = False,
               production_signing: bool = False) -> None:
    """Static production gates for the built module APK.

    The module runs inside official Chrome. It must never be debuggable, and a
    production build must not carry the acceptance fixture or harness. These
    are checked on the artifact, not on build inputs, so a packaging mistake
    cannot pass silently.
    """
    ver = build_version.load_version()
    with zipfile.ZipFile(apk) as archive:
        names = archive.namelist()
    if "assets/xposed_init" not in names:
        raise cc.CemError("module APK lacks assets/xposed_init")
    if not debug and any(n.startswith("assets/acceptance/") for n in names):
        raise cc.CemError("release module APK contains the acceptance fixture")
    if arm64_only:
        if not any(n.startswith("lib/arm64-v8a/") for n in names):
            raise cc.CemError("--arm64-only: module APK has no arm64 libraries")
        foreign = sorted({n.split("/")[1] for n in names
                          if n.startswith("lib/") and
                          not n.startswith("lib/arm64-v8a/")})
        if foreign:
            raise cc.CemError(
                f"--arm64-only: module APK contains foreign ABI libraries: "
                + ", ".join(foreign))
    meta = signing.inspect_apk(tc, apk)
    if meta["package"] != "org.cem.loader":
        raise cc.CemError(
            f"module APK package is {meta['package']!r}, expected org.cem.loader")
    if meta["version_name"] != ver.version_name:
        raise cc.CemError(
            f"module APK versionName {meta['version_name']!r} does not match "
            f"version.json {ver.version_name!r}")
    if meta["version_code"] != str(ver.version_code):
        raise cc.CemError(
            f"module APK versionCode {meta['version_code']!r} does not match "
            f"version.json {ver.version_code}")
    if meta["debuggable"]:
        raise cc.CemError("module APK is debuggable; production must not be")
    tree = subprocess.run(
        [str(tc.aapt2), "dump", "xmltree", "--file", "AndroidManifest.xml",
         str(apk)],
        capture_output=True, text=True, timeout=120, check=False).stdout
    if "android:debuggable(0x0101000f)=true" in tree:
        raise cc.CemError("module APK is debuggable; production must not be")
    if production_signing and signing.is_development_certificate(tc, meta["signer_sha256"]):
        raise cc.CemError(
            "--production-signing produced a debug-signed module APK")
    cc.ok("module APK static gates passed")


def build(debug: bool, engine_dir: str | None = None,
          host_pin: str | None = None, *,
          production_signing: bool = False,
          arm64_only: bool = False) -> Path:
    ver = build_version.load_version()
    if production_signing and debug:
        raise cc.CemError("--production-signing requires a release build")
    config = signing.consume_environment(production_signing) or signing.debug_signing()
    if not XPOSED_JAR.exists():
        raise cc.CemError(
            f"Xposed API jar missing at {XPOSED_JAR}. Download it with:\n"
            "  curl -L -o loader/lsposed/third_party/api-82.jar "
            "https://api.xposed.info/de/robv/android/xposed/api/82/api-82.jar")
    out = BUILD_ROOT / ("debug" if debug else "release")
    if out.exists():
        shutil.rmtree(out)
    out.mkdir(parents=True, exist_ok=True)

    tc = Toolchain()
    if production_signing:
        signing.validate_production_config(tc, config)
    cc.info(f"building CEM module {ver.version_name} "
            f"({ver.version_code}, {'debug' if debug else 'release'}, "
            f"signing={config.kind}, arm64_only={arm64_only})")
    resources = step_compile_resources(tc, out, ver)
    classes = step_compile_java(tc, out, release=not debug)
    dexes = step_dex(tc, out, classes)
    unsigned = step_package(out, resources, dexes, classes, debug=debug,
                            engine_dir=engine_dir, host_pin=host_pin,
                            arm64_only=arm64_only)
    aligned = step_align(tc, out, unsigned, page_size_kb=16)
    final = (BUILD_ROOT
             / f"cem-loader-{ver.version_name}-{'debug' if debug else 'release'}.apk")
    step_sign(tc, aligned, final, config=config)
    verify_apk(tc, final, debug=debug, arm64_only=arm64_only,
               production_signing=production_signing)

    size = final.stat().st_size
    cc.ok(f"APK ready: {cc.rel(final)} ({cc.human_size(size)})")
    jrun.sweep_orphans()
    return final


def clean() -> None:
    if BUILD_ROOT.exists():
        shutil.rmtree(BUILD_ROOT)
        cc.ok(f"removed {cc.rel(BUILD_ROOT)}")
    jrun.sweep_orphans()


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Build the CEM LSPosed module")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--debug", action="store_true",
                      help="debug build (opt-in; never a production artifact)")
    mode.add_argument("--release", action="store_true",
                      help="release build (default)")
    parser.add_argument("--clean", action="store_true")
    parser.add_argument(
        "--production-signing",
        action="store_true",
        help="sign release APK with production credentials from "
             "CHROMORPH_KEYSTORE/CHROMORPH_KEYSTORE_PASSWORD/"
             "CHROMORPH_KEY_ALIAS (optional CHROMORPH_KEY_PASSWORD); "
             "fails closed when missing or pointing at debug credentials",
    )
    parser.add_argument(
        "--arm64-only",
        action="store_true",
        help="bundle only arm64-v8a native libraries in the module APK",
    )
    parser.add_argument("--engine-dir", default=None,
                        help="directory holding manifest.properties and the "
                             "engine .so to bundle (default: builds/engine/asset; "
                             "no engine is bundled when it is absent)")
    parser.add_argument("--engine-host-pin", default=None,
                        help="generated engine host host.properties to embed as "
                             "assets/engine/host.properties (from "
                             "tools/build/build_engine_host.py). Without it the "
                             "module does not bind to any engine host.")
    args = parser.parse_args(argv)

    try:
        if args.clean:
            clean()
            return 0
        debug = args.debug
        build(debug=debug, engine_dir=args.engine_dir,
              host_pin=args.engine_host_pin,
              production_signing=args.production_signing,
              arm64_only=args.arm64_only)
    except cc.CemError as exc:
        cc.error(str(exc))
        # Delete any APK left from a previous run. Without this, a failed build
        # leaves an older artifact at the same path and the next `adb install`
        # silently ships stale code -- which once produced a "the fix changed
        # nothing" debugging session against a binary that never contained it.
        # Remove the APK of the *kind that was being built*: a failed debug
        # build must not delete the release artifact (and vice versa).
        _remove_stale_apk(not args.debug)
        return 1
    finally:
        # Belt and braces: never leave a JVM behind.
        jrun.sweep_orphans(quiet=True)
    return 0


def _remove_stale_apk(release: bool) -> None:
    kind = "release" if release else "debug"
    try:
        ver = build_version.load_version()
    except cc.CemError:
        return
    stale = BUILD_ROOT / f"cem-loader-{ver.version_name}-{kind}.apk"
    if stale.exists():
        try:
            stale.unlink()
            stale_idsig = stale.with_name(stale.name + ".idsig")
            if stale_idsig.exists():
                stale_idsig.unlink()
            cc.error(f"removed stale artifact {cc.rel(stale)} (build failed)")
        except OSError:
            pass


if __name__ == "__main__":
    raise SystemExit(main())
