#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Build the compatibility matrix for a produced runtime artifact.

The matrix is evidence, not a narrative: each row is a fact read from the real
artifact or the real source, with an explicit failure when the fact is wrong.
The required rows are the same architecture gates AGENTS.md names, so a
release cannot be described as compatible on the strength of a log line.

    python tools/analysis/compatibility_matrix.py \
        --json artifacts/compatibility-matrix.json
"""

from __future__ import annotations

import argparse
import json
import re
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402

OUT = cc.BUILDS_DIR / "engine/extension-apk-arm64"
RUNNER_SO = "libchromorph_extension_runtime_apk.so"
FORBIDDEN_CLOSURE = ("//chrome/android", "//chrome/browser", "//chrome/test",
                     "//content/shell", "//headless")


def row(name: str, ok: bool, detail: str, **facts) -> dict:
    return {"check": name, "ok": ok, "detail": detail, **facts}


def gn_closure(src: Path, out: Path) -> dict:
    gn = src / "buildtools/linux64/gn"
    if not gn.is_file() or not (out / "build.ninja").is_file():
        return row("gn-closure", False, "no generated extension-runtime build")
    proc = subprocess.run(
        [str(gn), "desc", f"--root={src}",
         "--root-target=//engine/extension_apk:chromorph_extension_runtime_apk",
         str(out),
         "//engine/extension_apk:chromorph_extension_runtime_apk",
         "deps", "--all"],
        capture_output=True, text=True, check=False)
    labels = [line.strip() for line in proc.stdout.splitlines()
              if line.strip().startswith("//")]
    bad = sorted(label for label in labels
                 if label.startswith(FORBIDDEN_CLOSURE))
    return row("gn-closure", proc.returncode == 0 and not bad,
               f"{len(labels)} targets, {len(bad)} browser product targets",
               browser_product_targets=bad)


def elf_facts(src: Path, out: Path) -> dict:
    readelf = src / "third_party/llvm-build/Release+Asserts/bin/llvm-readelf"
    so = out / RUNNER_SO
    if not readelf.is_file() or not so.is_file():
        return row("elf", False, "runtime .so or llvm-readelf missing")
    notes = subprocess.run([str(readelf), "-n", str(so)],
                           capture_output=True, text=True, check=False).stdout
    header = subprocess.run([str(readelf), "-h", str(so)],
                            capture_output=True, text=True, check=False).stdout
    symbols = subprocess.run([str(readelf), "--dyn-syms", str(so)],
                             capture_output=True, text=True, check=False).stdout
    build_id = re.search(r"Build ID:\s*([0-9a-f]+)", notes)
    machine = re.search(r"Machine:\s+(.+)", header)
    jni = sorted({line.split()[-1].split("@")[0] for line in symbols.splitlines()
                  if " FUNC " in line and " UND " not in line
                  and ("Java_" in line or "JNI_OnLoad" in line)})
    engine = sorted({line.split()[-1].split("@")[0] for line in symbols.splitlines()
                     if " FUNC " in line and " UND " not in line
                     and line.split()[-1].startswith("cem_engine_")})
    # grep -a avoids decoding the 170+ MiB library as text and keeps the
    # captured output to a count.
    def blob_count(pattern: str) -> int:
        proc = subprocess.run(["grep", "-a", "-c", pattern, str(so)],
                              capture_output=True, text=True, check=False)
        try:
            return int(proc.stdout.strip() or "0")
        except ValueError:
            return 0
    enginehost = blob_count("EngineHost") > 0 or blob_count("org.cem.enginehost") > 0
    ok = bool(build_id) and "AArch64" in (machine.group(1) if machine else "") \
        and bool(jni) and not engine and not enginehost
    return row("elf", ok,
               f"build={build_id.group(1) if build_id else '?'} "
               f"machine={(machine.group(1).strip() if machine else '?')} "
               f"jni={len(jni)} enginehost={enginehost}",
               build_id=build_id.group(1) if build_id else None,
               machine=machine.group(1).strip() if machine else None,
               jni_exports=jni, engine_exports=engine, enginehost_payload=enginehost)


def manifest_facts(out: Path) -> dict:
    path = out / "extension-apk-manifest.json"
    if not path.is_file():
        return row("manifest", False, "extension-apk-manifest.json missing")
    manifest = json.loads(path.read_text(encoding="utf-8"))
    stat = manifest.get("apk_static", {})
    ok = (not manifest.get("debuggable")
          and not manifest.get("acceptance_acl")
          and stat.get("acl_packages") == ["com.android.chrome"]
          and stat.get("exported_components") == [{
              "tag": "service",
              "name": "org.chromorph.extension_runtime.ExtensionRuntimeService",
              "exported": True}]
          and not stat.get("launchable_activity"))
    return row("manifest", ok,
               f"debuggable={manifest.get('debuggable')} "
               f"acceptance_acl={manifest.get('acceptance_acl')} "
               f"acl={stat.get('acl_packages')}",
               package=manifest.get("apk_package"),
               exported_components=stat.get("exported_components"))


def ipc_facts() -> dict:
    root = cc.REPO_ROOT
    required = [
        "loader/lsposed/src/main/java/org/cem/loader/ipc/Wire.java",
        "loader/lsposed/src/main/java/org/cem/loader/ipc/IpcPeer.java",
        "loader/lsposed/src/main/java/org/cem/loader/ipc/binder/EngineBinder.java",
        "engine/host/src/org/cem/enginehost/AuthPolicy.java",
        "engine/host/src/org/cem/enginehost/ClientAcl.java",
        "engine/host/src/org/cem/enginehost/EngineIpcService.java",
    ]
    missing = [p for p in required if not (root / p).is_file()]
    auth = (root / "engine/host/src/org/cem/enginehost/AuthPolicy.java").read_text(
        encoding="utf-8") if not missing else ""
    acl = (root / "engine/host/src/org/cem/enginehost/ClientAcl.java").read_text(
        encoding="utf-8") if not missing else ""
    wire = (root / "loader/lsposed/src/main/java/org/cem/loader/ipc/Wire.java").read_text(
        encoding="utf-8") if not missing else ""
    checks = {
        "signer_check": "signer_sha256" in acl and "acl.allows" in auth,
        "fail_closed": "Decision.deny" in auth,
        "uid_zero_denied": "uid <= 0" in auth,
        "single_signer": "signers.length != 1" in auth,
        "protocol_version": "PROTOCOL" in wire.upper(),
        "no_pointer_field": not re.search(r"\b(long|int)\s+\w*(ptr|address)\w*",
                                          wire, re.IGNORECASE),
    }
    ok = not missing and all(checks.values())
    return row("ipc", ok,
               f"missing={len(missing)} checks={checks}", **checks)


def host_interface_facts() -> dict:
    root = cc.REPO_ROOT / "loader/lsposed/src/main/java/org/cem/loader"
    registry = root / "compatibility/HostAdapterRegistry.java"
    generic = root / "compatibility/GenericChromeAdapter.java"
    hook_targets = root / "lifecycle/HookTargets.java"
    facts = {
        "generic_adapter": generic.is_file(),
        "registry": registry.is_file(),
        "registry_uses_generic": (registry.is_file()
                                  and "GenericChromeAdapter" in
                                  registry.read_text(encoding="utf-8")),
        "manifest_derived_targets": (hook_targets.is_file()
                                     and "getActivityInfo" in
                                     hook_targets.read_text(encoding="utf-8")),
    }
    return row("host-interface", all(facts.values()),
               f"unknown-version degradation via GenericChromeAdapter: "
               f"{facts['registry_uses_generic']}", **facts)


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--json", type=Path,
                        default=cc.ARTIFACTS_DIR / "compatibility-matrix.json")
    args = parser.parse_args(argv)
    lock = cc.load_lock()
    src = cc.REPO_ROOT / lock["upstreams"]["chromium"]["checkout"]
    rows = [
        gn_closure(src, OUT),
        elf_facts(src, OUT),
        manifest_facts(OUT),
        ipc_facts(),
        host_interface_facts(),
    ]
    report = {
        "schema_version": 1,
        "generated_by": "tools/analysis/compatibility_matrix.py",
        "chromium_commit": lock["upstreams"]["chromium"]["commit"],
        "rows": rows,
        "ok": all(item["ok"] for item in rows),
    }
    args.json.parent.mkdir(parents=True, exist_ok=True)
    cc.write_text(args.json, json.dumps(report, indent=2, sort_keys=True) + "\n")
    for item in rows:
        (cc.ok if item["ok"] else cc.error)(
            f"{item['check']}: {item['detail']}")
    return 0 if report["ok"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
