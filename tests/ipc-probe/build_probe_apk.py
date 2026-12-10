# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Build the unauthorized IPC probe APK.

The probe binds the engine host's exported service from an app that is not in
its ACL and asserts that every transaction is refused (see IpcProbe.java).
This script exists so the on-device negative authentication test is
reproducible instead of a manually assembled APK:

    python tests/ipc-probe/build_probe_apk.py

Outputs builds/tests/ipc-probe/ipc-probe-debug.apk, signed with the project
debug key. The probe must not be added to the engine host ACL; if it is, the
test would pass for the wrong reason.
"""

from __future__ import annotations

import argparse
import shutil
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO_ROOT = HERE.parents[1]
sys.path.insert(0, str(REPO_ROOT))

from tools.build import build_module as bm  # noqa: E402
from tools.build import jrun  # noqa: E402
from tools.lib import cem_common as cc  # noqa: E402

OUT_ROOT = cc.BUILDS_DIR / "tests" / "ipc-probe"
MIN_API = 31
TARGET_SDK = 36


def build(debug: bool) -> Path:
    out = OUT_ROOT
    if out.exists():
        shutil.rmtree(out)
    out.mkdir(parents=True, exist_ok=True)
    tc = bm.Toolchain()

    resources = out / "resources.apk"
    result = jrun.run_java([
        str(tc.aapt2), "link", "-o", str(resources),
        "-I", str(tc.platform_jar),
        "--manifest", str(HERE / "AndroidManifest.xml"),
        "--min-sdk-version", str(MIN_API),
        "--target-sdk-version", str(TARGET_SDK),
        "--version-code", "1", "--version-name", "1",
    ])
    if not result.ok:
        raise cc.CemError(f"aapt2 link failed:\n{result.tail()}")

    classes = out / "classes"
    classes.mkdir()
    result = jrun.run_java([
        str(tc.javac), "-source", "17", "-target", "17", "-encoding", "UTF-8",
        "-Xlint:-options", "-proc:none", "-classpath", str(tc.platform_jar),
        "-d", str(classes), str(HERE / "IpcProbe.java"),
    ])
    if not result.ok:
        raise cc.CemError(f"javac failed:\n{result.tail()}")

    dex = out / "dex"
    dex.mkdir()
    result = jrun.run_java([
        str(tc.d8), "--release", "--min-api", str(MIN_API),
        "--lib", str(tc.platform_jar), "--output", str(dex),
        *[str(p) for p in sorted(classes.rglob("*.class"))],
    ])
    if not result.ok:
        raise cc.CemError(f"d8 failed:\n{result.tail()}")

    unsigned = out / "unsigned.apk"
    shutil.copy2(resources, unsigned)
    import zipfile
    with zipfile.ZipFile(unsigned, "a") as zf:
        for entry in sorted(dex.glob("classes*.dex")):
            zf.write(entry, entry.name)

    aligned = bm.step_align(tc, out, unsigned)
    final = OUT_ROOT / "ipc-probe-debug.apk"
    bm.step_sign(tc, aligned, final)
    return final


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Build the IPC probe APK")
    parser.add_argument("--debug", action="store_true")
    parser.parse_args(argv)
    try:
        final = build(True)
        cc.ok(f"APK ready: {cc.rel(final)} ({cc.human_size(final.stat().st_size)})")
        return 0
    except cc.CemError as exc:
        cc.error(str(exc))
        return 1
    finally:
        jrun.sweep_orphans(quiet=True)


if __name__ == "__main__":
    raise SystemExit(main())
