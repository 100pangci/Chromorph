# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""ARCHIVED: build the Phase 7 engine-host APK (not a production artifact).

The result is a real Chromium APK (org.cem.enginehost) with the Android
extension system compiled in, the IPC service in the manifest, the native
runtime and its JNI bridge linked into libchrome, and the caller ACL in
assets/. It replaces the transport-only host on a test device.

The build reuses the reference APK's out directory and ninja cache: the
engine host and the reference runtime differ only in package identity, Java
sources, manifest and assets, so the roughly 50k C++ objects stay valid. The
reference APK is copied aside before the out directory is regenerated, so the
already-accepted reference artifact is preserved.

    python tools/build/build_enginehost_apk.py
    python tools/build/build_enginehost_apk.py --gen-only
    python tools/build/build_enginehost_apk.py --install

After a real build it writes builds/engine-host/host.properties (the loader
pin) with ENGINE_BUILD_ID=cem-enginehost-native-159 and the signing
certificate digest taken from the built APK, and prints the module rebuild
command.
"""

from __future__ import annotations

import argparse
import re
import shutil
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.build.patch_state import verify_applied  # noqa: E402
from tools.build import build_engine as be  # noqa: E402
from tools.build import build_engine_host as beh  # noqa: E402
from tools.build import build_module as bm  # noqa: E402
from tools.build import jrun  # noqa: E402
from tools.lib import cem_common as cc  # noqa: E402

ARGS_TEMPLATE = cc.REPO_ROOT / "engine" / "configs" / "cem_enginehost_apk.args.gn"
OUT_NAME = "reference-apk-arm64"
OUT_DIR = cc.BUILDS_DIR / "engine" / OUT_NAME
APK_GLOB = "apks/*.apk"
PRESERVED_REFERENCE = (cc.BUILDS_DIR / "engine-host"
                       / "reference-runtime-159-arm64.apk")
PIN = cc.BUILDS_DIR / "engine-host" / "host.properties"
KEYSTORE_DEST = be.SRC / "engine" / "chromium" / "cem-debug.keystore"


def stage_keystore() -> None:
    """Copies the project signing key where the GN args expect it.

    //engine/chromium is staged from the repository, but the keystore is not
    committed; it lives in builds/keys and must be placed into the staged tree
    before gn gen reads android_keystore_path. Mode 0600 because it is a
    private key even though it is only the project debug key.
    """
    source = bm.ensure_keystore(bm.Toolchain())
    KEYSTORE_DEST.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(source, KEYSTORE_DEST)
    KEYSTORE_DEST.chmod(0o600)
    cc.ok(f"staged signing keystore at {cc.rel(KEYSTORE_DEST)}")


def preserve_reference_apk() -> None:
    """Keeps the accepted reference APK before the out dir is regenerated."""
    candidates = sorted(OUT_DIR.glob(APK_GLOB))
    if not candidates or PRESERVED_REFERENCE.exists():
        return
    PRESERVED_REFERENCE.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(candidates[0], PRESERVED_REFERENCE)
    cc.ok(f"preserved {cc.rel(candidates[0])} as "
          f"{cc.rel(PRESERVED_REFERENCE)}")


def apk_signer_sha256(apk: Path) -> str:
    """Reads the signing certificate digest from the built APK itself.

    This is what the loader pin and AuthPolicy must agree on, so it is
    measured from the artifact rather than assumed from the keystore.
    """
    toolchain = bm.Toolchain()
    result = subprocess.run(
        [str(toolchain.apksigner), "verify", "--print-certs", str(apk)],
        capture_output=True, text=True)
    if result.returncode != 0:
        raise cc.CemError(f"apksigner verify failed:\n{result.stdout}\n{result.stderr}")
    match = re.search(
        r"Signer #1 certificate SHA-256 digest:\s*([0-9a-fA-F]{64})",
        result.stdout)
    if not match:
        raise cc.CemError(
            "apksigner printed no signer certificate digest:\n" + result.stdout)
    return match.group(1).lower()


def build(*, gen_only: bool, acceptance: bool = False) -> tuple[Path, str]:
    if not ARGS_TEMPLATE.exists():
        raise cc.CemError(f"missing args template {cc.rel(ARGS_TEMPLATE)}")

    # //engine/chromium must exist in the checkout for GN; staging it is a
    # build input copy (new files), never an upstream source edit.
    be.stage_sources()
    # Archived Phase 7 product build: the same tree must carry the declared
    # legacy stack, applied by tools/sync/apply_patches.py.
    verify_applied("chromorph-legacy")

    preserve_reference_apk()
    stage_keystore()

    argv = [
        "--args-template", str(ARGS_TEMPLATE),
        "--abi", "arm64",
        "--out-name", OUT_NAME,
    ]
    if acceptance:
        # Device-owner authorized test variant: the only difference from the
        # productive build is the ACL asset, which additionally admits the
        # self-contained acceptance driver. The next production build without
        # this flag replaces it; the flag is never part of the product args.
        argv += ["--extra-args", "cem_enginehost_acceptance=true"]
    if gen_only:
        argv += ["--gen"]
    else:
        argv += ["--build", "--target", "chrome_public_apk", "-j", "6", "-l", "8"]
    if be.main(argv) != 0:
        raise cc.CemError("engine host build failed")

    apks = sorted(OUT_DIR.glob(APK_GLOB))
    if not apks:
        raise cc.CemError(f"no APK under {cc.rel(OUT_DIR / 'apks')}")
    apk = apks[0]
    digest = apk_signer_sha256(apk)
    cc.ok(f"APK: {cc.rel(apk)} ({cc.human_size(apk.stat().st_size)})")
    return apk, digest


def install(apk: Path) -> None:
    adb = cc.which("adb")
    if adb is None:
        raise cc.CemError("adb not found on PATH")
    result = subprocess.run([str(adb), "install", "-r", str(apk)],
                            capture_output=True, text=True)
    if result.returncode != 0:
        raise cc.CemError(f"adb install failed:\n{result.stdout}\n{result.stderr}")
    cc.ok("installed on the connected device")


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--gen-only", action="store_true",
                        help="run gn gen only (fast syntax/config check)")
    parser.add_argument("--acceptance", action="store_true",
                        help="test-only build: ship the acceptance ACL that "
                             "also admits the self-contained M3 test driver")
    parser.add_argument("--install", action="store_true",
                        help="adb install -r the built APK")
    args = parser.parse_args(argv)
    try:
        if not be.check_host(strict=True):
            return 1
        apk, digest = build(gen_only=args.gen_only,
                            acceptance=args.acceptance)
        if args.gen_only:
            return 0
        beh.write_pin(PIN, digest)
        cc.info("Rebuild the loader module against this host:")
        cc.info(f"  python tools/build/build_module.py --debug "
                f"--engine-host-pin {cc.rel(PIN)}")
        if args.acceptance:
            cc.info("ACCEPTANCE BUILD: test ACL includes the M3 driver; "
                     "rebuild without --acceptance after the run")
        if args.install:
            install(apk)
    except cc.CemError as exc:
        cc.error(str(exc))
        return 1
    finally:
        jrun.sweep_orphans(quiet=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
