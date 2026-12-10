# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Build the CEM engine host APK and generate the loader pin.

The engine host is the independent app process that owns the extension
runtime. This build produces its transport shell: the Binder service, the
versioned IPC server and the runtime seam. It does not embed Chromium or the
engine .so; when it does not, the service reports every extension capability
as unsupported instead of pretending.

It also writes ``builds/engine-host/host.properties``: the pin the module must
carry to attach to this exact host. The signer digest in that file comes from
the keystore that signs both APKs, so the loader's package/signer check and the
service's per-transaction UID check agree.

    python tools/build/build_engine_host.py --debug
    python tools/build/build_engine_host.py --release

Outputs:
    builds/engine-host/cem-enginehost-1-debug.apk
    builds/engine-host/host.properties
"""

from __future__ import annotations

import argparse
import hashlib
import re
import shutil
import sys
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.build import jrun  # noqa: E402
from tools.build import build_module as bm  # noqa: E402
from tools.lib import cem_common as cc  # noqa: E402

HOST_DIR = cc.REPO_ROOT / "engine" / "host"
BUILD_ROOT = cc.BUILDS_DIR / "engine-host"
LOADER_JAVA = cc.REPO_ROOT / "loader" / "lsposed" / "src" / "main" / "java"
VERSION = "1"
MIN_SDK = 31
TARGET_SDK = 36


def host_sources() -> list[Path]:
    sources = sorted(HOST_DIR.rglob("*.java"))
    # The engine host speaks the loader's protocol and names the loader's
    # capability ids; both packages are platform-free except the binder
    # transport. Compiling them in keeps one implementation of the wire.
    sources += sorted((LOADER_JAVA / "org" / "cem" / "loader" / "ipc").rglob("*.java"))
    sources.append(LOADER_JAVA / "org" / "cem" / "loader" / "capability" / "CapabilityIds.java")
    sources.append(LOADER_JAVA / "org" / "cem" / "loader" / "capability" / "HostIdentity.java")
    if not sources:
        raise cc.CemError("no engine host sources")
    return sources


def read_string_const(name: str) -> str:
    text = (HOST_DIR / "src" / "org" / "cem" / "enginehost"
            / "EngineHostInfo.java").read_text(encoding="utf-8")
    m = re.search(r'String\s+' + name + r'\s*=\s*"([^"]+)"', text)
    if not m:
        raise cc.CemError(f"EngineHostInfo has no {name} constant")
    return m.group(1)


def read_int_const(name: str) -> int:
    text = (HOST_DIR / "src" / "org" / "cem" / "enginehost"
            / "EngineHostInfo.java").read_text(encoding="utf-8")
    m = re.search(r'int\s+' + name + r'\s*=\s*(\d+)', text)
    if not m:
        raise cc.CemError(f"EngineHostInfo has no {name} constant")
    return int(m.group(1))


def step_resources(tc: bm.Toolchain, out: Path) -> Path:
    linked = out / "resources.apk"
    result = jrun.run_java([
        str(tc.aapt2), "link",
        "-o", str(linked),
        "-I", str(tc.platform_jar),
        "--manifest", str(HOST_DIR / "AndroidManifest.xml"),
        "--min-sdk-version", str(MIN_SDK),
        "--target-sdk-version", str(TARGET_SDK),
        "--version-code", "1",
        "--version-name", VERSION,
    ])
    if not result.ok:
        raise cc.CemError(f"aapt2 link failed:\n{result.tail()}")
    cc.ok(f"resources linked: {cc.rel(linked)}")
    return linked


def step_compile(tc: bm.Toolchain, out: Path, *, release: bool) -> Path:
    classes = out / "classes"
    classes.mkdir(parents=True, exist_ok=True)
    arg_file = out / "javac.args"
    args = [
        "-source", "17",
        "-target", "17",
        "-encoding", "UTF-8",
        "-Xlint:-options",
        "-proc:none",
        "-d", str(classes),
        "-classpath", str(tc.platform_jar),
    ]
    if release:
        args += ["-g:none"]
    sources = host_sources()
    args += [str(s) for s in sources]
    arg_file.write_text("\n".join(args), encoding="utf-8")
    result = jrun.run_java([str(tc.javac), f"@{arg_file}"])
    if not result.ok:
        raise cc.CemError(f"javac failed:\n{result.tail()}")
    cc.ok(f"compiled {len(sources)} java sources")
    return classes


def step_dex(tc: bm.Toolchain, out: Path, classes: Path) -> Path:
    dex_dir = out / "dex"
    dex_dir.mkdir(parents=True, exist_ok=True)
    class_files = sorted(classes.rglob("*.class"))
    if not class_files:
        raise cc.CemError("no class files produced")
    result = jrun.run_java([
        str(tc.d8), "--release", "--min-api", str(MIN_SDK),
        "--lib", str(tc.platform_jar), "--output", str(dex_dir),
        *[str(c) for c in class_files],
    ])
    if not result.ok:
        raise cc.CemError(f"d8 failed:\n{result.tail()}")
    cc.ok("dexed into " + ", ".join(d.name for d in sorted(dex_dir.glob("classes*.dex"))))
    return dex_dir


def parse_allow_hosts(values: list[str]) -> list[tuple[str, str]]:
    """Validates ``package=sha256`` ACL entries; any defect fails the build."""
    entries = []
    for value in values:
        package, sep, digest = value.partition("=")
        package = package.strip()
        digest = digest.strip().lower()
        if not sep or not package or not re.fullmatch(r"[0-9a-f]{64}", digest):
            raise cc.CemError(
                f"--allow-host {value!r} is not package=<64-hex signer sha256>")
        entries.append((package, digest))
    return entries


def step_package(resources: Path, dex_dir: Path,
                 allow_hosts: list[tuple[str, str]]) -> Path:
    unsigned = resources.parent / "unsigned.apk"
    if unsigned.exists():
        unsigned.unlink()
    shutil.copy2(resources, unsigned)
    with zipfile.ZipFile(unsigned, "a", compression=zipfile.ZIP_DEFLATED) as zf:
        for dex in sorted(dex_dir.glob("classes*.dex")):
            zf.write(dex, dex.name)
        if allow_hosts:
            lines = ["acl=1"]
            for index, (package, digest) in enumerate(allow_hosts, start=1):
                lines.append(f"allow.{index}.package={package}")
                lines.append(f"allow.{index}.signer_sha256={digest}")
            zf.writestr("assets/engine-host/acl.properties",
                        "\n".join(lines) + "\n")
            cc.info("bundled caller ACL: "
                    + ", ".join(pkg for pkg, _ in allow_hosts))
        else:
            cc.info("no --allow-host entries: the service will deny every caller")
    cc.ok(f"packaged {cc.rel(unsigned)}")
    return unsigned


def signer_digest(tc: bm.Toolchain, out: Path) -> str:
    """SHA-256 of the signing certificate's DER encoding."""
    der = out / "cert.der"
    ks = bm.ensure_keystore(tc)
    result = jrun.run_java([
        str(tc.keytool), "-exportcert",
        "-keystore", str(ks),
        "-alias", "cem",
        "-storepass", "cemdebug",
        "-file", str(der),
    ])
    if not result.ok:
        raise cc.CemError(f"keytool exportcert failed:\n{result.tail()}")
    return hashlib.sha256(der.read_bytes()).hexdigest()


def write_pin(pin: Path, signer_sha256: str) -> Path:
    package = read_string_const("PACKAGE")
    action = read_string_const("ACTION")
    build_id = read_string_const("ENGINE_BUILD_ID")
    protocol = read_int_const("PROTOCOL_VERSION")
    pin.parent.mkdir(parents=True, exist_ok=True)
    pin.write_text(
        "# Generated by tools/build/build_engine_host.py. Do not edit.\n"
        f"package={package}\n"
        f"action={action}\n"
        f"signer_sha256={signer_sha256}\n"
        f"engine_build_id={build_id}\n"
        f"protocol_version={protocol}\n",
        encoding="utf-8",
    )
    cc.ok(f"wrote pin {cc.rel(pin)}")
    return pin


def build(debug: bool, allow_hosts: list[str] | None = None) -> tuple[Path, Path]:
    out = BUILD_ROOT / ("debug" if debug else "release")
    if out.exists():
        shutil.rmtree(out)
    out.mkdir(parents=True, exist_ok=True)
    tc = bm.Toolchain()
    cc.info(f"building CEM engine host {VERSION} ({'debug' if debug else 'release'})")
    resources = step_resources(tc, out)
    classes = step_compile(tc, out, release=not debug)
    dexes = step_dex(tc, out, classes)
    unsigned = step_package(resources, dexes, parse_allow_hosts(allow_hosts or []))
    aligned = bm.step_align(tc, out, unsigned)
    final = BUILD_ROOT / f"cem-enginehost-{VERSION}-{'debug' if debug else 'release'}.apk"
    bm.step_sign(tc, aligned, final)
    pin = write_pin(BUILD_ROOT / "host.properties", signer_digest(tc, out))
    cc.ok(f"APK ready: {cc.rel(final)} ({cc.human_size(final.stat().st_size)})")
    cc.info(f"module pin: {cc.rel(pin)}")
    cc.info("To attach, build the module with:")
    cc.info(f"  python tools/build/build_module.py --debug "
            f"--engine-host-pin {cc.rel(pin)}")
    return final, pin


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Build the CEM engine host APK")
    parser.add_argument("--debug", action="store_true")
    parser.add_argument("--release", action="store_true")
    parser.add_argument("--allow-host", action="append", default=[],
                        metavar="PACKAGE=SHA256",
                        help="caller package and signing-certificate SHA-256 "
                             "the engine host accepts; repeat for several. "
                             "Without it every caller is denied.")
    args = parser.parse_args(argv)
    try:
        build(debug=not args.release, allow_hosts=args.allow_host)
    except cc.CemError as exc:
        cc.error(str(exc))
        return 1
    finally:
        jrun.sweep_orphans()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())