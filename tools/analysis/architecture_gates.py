#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Permanent architecture gates.

These are the invariants AGENTS.md states. They run in CI so a later change
cannot quietly reintroduce a second browser, an upstream edit from a build
script, a browser product target in the production closure, a debuggable
production APK, or a stale provenance manifest.

    python tools/analysis/architecture_gates.py
    python tools/analysis/architecture_gates.py --strict  # missing input = fail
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
from tools.sync import apply_patches as ap  # noqa: E402

SRC = cc.UPSTREAM_DIR / "chromium" / "src"
OUT = cc.BUILDS_DIR / "engine/extension-apk-arm64"
FORBIDDEN_CLOSURE_PREFIXES = (
    "//chrome/android",
    "//chrome/browser",
    "//chrome/test",
    "//content/shell",
    "//headless",
    "//chrome:chrome_public_apk",
)
PATCH_APPLY_MARKERS = (
    "_run_git_apply",
    "_run_gnu_patch",
    '"git", "apply"',
    '"git",\n        "apply"',
    "apply_one(",
)


class Gates:
    def __init__(self, strict: bool) -> None:
        self.strict = strict
        self.failures: list[str] = []
        self.skips: list[str] = []
        self.results: list[dict] = []

    def check(self, name: str, problems: list[str], detail: str = "") -> None:
        self.results.append({
            "gate": name,
            "ok": not problems,
            "detail": detail if not problems else "; ".join(problems[:8]),
        })
        if problems:
            self.failures.append(name)
            cc.error(f"{name}: " + "; ".join(problems[:8]))
        else:
            cc.ok(f"{name}" + (f": {detail}" if detail else ""))

    def skip(self, name: str, reason: str) -> None:
        self.results.append({"gate": name, "ok": False, "skipped": True,
                             "detail": reason})
        if self.strict:
            self.failures.append(name)
            cc.error(f"{name}: missing input (--strict): {reason}")
        else:
            self.skips.append(name)
            cc.warn(f"{name}: SKIP — {reason}")


def build_scripts_do_not_apply_patches(g: Gates) -> None:
    problems = []
    for path in sorted((cc.REPO_ROOT / "tools/build").glob("*.py")):
        text = path.read_text(encoding="utf-8", errors="replace")
        for marker in PATCH_APPLY_MARKERS:
            if marker in text:
                problems.append(f"{cc.rel(path)} contains {marker!r}")
    g.check("no build script applies patches", problems)


def declared_stack_targets() -> set[str]:
    targets: set[str] = set()
    for manifest in sorted(cc.PATCHES_DIR.rglob("*.stack.json")):
        name = manifest.name.removesuffix(".stack.json")
        try:
            stack = ap.load_stack(name)
        except cc.CemError:
            continue
        for entry in stack["patches"]:
            patch = Path(entry["patch"])
            if not patch.is_absolute():
                patch = Path(entry.get("_base", cc.REPO_ROOT)) / patch
            if patch.is_file():
                targets.update(ap.patch_target_files(patch))
    return targets


def upstream_modifications_are_declared(g: Gates) -> None:
    if not (SRC / ".git").exists():
        g.skip("upstream modifications are declared", "no Chromium checkout")
        return
    proc = subprocess.run(["git", "-C", str(SRC), "status", "--porcelain"],
                          capture_output=True, text=True, check=False)
    if proc.returncode != 0:
        g.check("upstream modifications are declared",
                [f"git status failed: {proc.stderr.strip()[:300]}"])
        return
    modified: set[str] = set()
    for line in proc.stdout.splitlines():
        if len(line) < 4:
            continue
        status, path = line[:2], line[3:]
        if path.startswith('"') and path.endswith('"'):
            path = path[1:-1]
        if status == "??":
            continue
        if "D" in status or "M" in status or "R" in status:
            modified.add(path)
    declared = declared_stack_targets()
    undeclared = sorted(modified - declared)
    g.check("upstream modifications are declared", undeclared,
            f"{len(modified)} modified tracked files, all covered by stack "
            f"manifests")


def production_stack_is_minimal(g: Gates) -> None:
    stack = ap.load_stack("chromorph-production")
    problems = []
    for entry in stack["patches"]:
        patch = entry["patch"]
        if "/legacy/" in patch:
            problems.append(f"legacy patch in production: {patch}")
        if entry.get("required_for", "production") != "production":
            problems.append(f"{patch}: required_for={entry.get('required_for')}")
        if not entry.get("source"):
            problems.append(f"{patch}: no source")
    g.check("production stack excludes legacy and test entries", problems,
            f"{len(stack['patches'])} patches")


def production_safety_defaults(g: Gates) -> None:
    problems = []
    args = (cc.REPO_ROOT / "engine/configs/cem_extension_runtime.args.gn").read_text(
        encoding="utf-8")
    if not re.search(r"^debuggable_apks\s*=\s*false$", args, re.MULTILINE):
        problems.append("cem_extension_runtime.args.gn does not pin "
                        "debuggable_apks=false")
    manifest = (cc.REPO_ROOT
                / "engine/extension_apk/java/AndroidManifest.xml.jinja2").read_text(
                    encoding="utf-8")
    # The attribute is allowed only inside the jinja guard the build script
    # fills for acceptance builds. Strip guarded blocks, then any remaining
    # literal is an unconditional production debuggable flag.
    unconditional = re.sub(
        r'\{%\s*if debuggable == "true"\s*%\}.*?\{%\s*endif\s*%\}',
        "", manifest, flags=re.DOTALL)
    if 'android:debuggable="true"' in unconditional:
        problems.append("AndroidManifest template hardcodes debuggable=true")
    builder = (cc.REPO_ROOT / "tools/build/build_extension_apk.py").read_text(
        encoding="utf-8")
    if "test_build = args.acceptance or args.debuggable" not in builder:
        problems.append("extension APK is not production by default")
    loader = (cc.REPO_ROOT / "tools/build/build_module.py").read_text(
        encoding="utf-8")
    if "AcceptanceHarness.java" not in loader or "assets/acceptance" not in loader:
        problems.append("loader does not strip acceptance entries in release")
    if "verify_apk(" not in loader:
        problems.append("loader has no release APK static gate")
    g.check("production safety defaults", problems)


def production_closure_has_no_browser(g: Gates) -> None:
    gn = SRC / "buildtools/linux64/gn"
    if not gn.is_file() or not (OUT / "build.ninja").is_file():
        g.skip("production GN closure has no browser product target",
               "no generated extension-runtime build")
        return
    cmd = [
        str(gn), "desc", f"--root={SRC}",
        "--root-target=//engine/extension_apk:chromorph_extension_runtime_apk",
        str(OUT),
        "//engine/extension_apk:chromorph_extension_runtime_apk",
        "deps", "--all",
    ]
    proc = subprocess.run(cmd, capture_output=True, text=True, check=False)
    if proc.returncode != 0:
        g.check("production GN closure has no browser product target",
                [f"gn desc failed: {proc.stderr.strip()[:300]}"])
        return
    labels = [line.strip() for line in proc.stdout.splitlines()
              if line.strip().startswith("//")]
    forbidden = sorted(label for label in labels
                       if label.startswith(FORBIDDEN_CLOSURE_PREFIXES))
    g.check("production GN closure has no browser product target", forbidden,
            f"{len(labels)} targets, 0 browser product targets")


def provenance_is_current(g: Gates) -> None:
    if not (SRC / ".git").exists():
        g.skip("provenance manifest is current", "no Chromium checkout")
        return
    from tools.sync import gen_provenance
    try:
        manifest = gen_provenance.build_manifest()
    except cc.CemError as exc:
        g.check("provenance manifest is current", [str(exc)])
        return
    text = json.dumps(manifest, indent=2, sort_keys=True) + "\n"
    committed = (gen_provenance.OUTPUT.read_text(encoding="utf-8")
                 if gen_provenance.OUTPUT.is_file() else "")
    problems = []
    if text != committed:
        problems.append("provenance/upstream-provenance.json is stale")
    ids = [c["id"] for c in manifest["components"]]
    if len(ids) != len(set(ids)):
        problems.append("duplicate component ids")
    for component in manifest["components"]:
        if not component["upstream"] or not component["local"]:
            problems.append(f"{component['id']}: empty upstream or local list")
        for up in component["upstream"]:
            if up["origin"] == "upstream" and not up["sha256"]:
                problems.append(f"{component['id']}: {up['path']} has no hash")
    g.check("provenance manifest is current", problems,
            f"{len(ids)} components")


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--strict", action="store_true",
                        help="fail when an optional input is absent")
    parser.add_argument("--json", type=Path,
                        help="write the gate results as evidence")
    args = parser.parse_args(argv)
    gates = Gates(args.strict)
    checks = (
        build_scripts_do_not_apply_patches,
        upstream_modifications_are_declared,
        production_stack_is_minimal,
        production_safety_defaults,
        production_closure_has_no_browser,
        provenance_is_current,
    )
    for check in checks:
        try:
            check(gates)
        except Exception as exc:  # a gate crashing is a failure, not a skip
            gates.check(check.__name__, [repr(exc)])
    if args.json:
        report = {
            "schema_version": 1,
            "generated_by": "tools/analysis/architecture_gates.py",
            "strict": args.strict,
            "results": gates.results,
            "ok": not gates.failures,
        }
        args.json.parent.mkdir(parents=True, exist_ok=True)
        cc.write_text(args.json, json.dumps(report, indent=2, sort_keys=True) + "\n")
    if gates.failures:
        cc.error(f"{len(gates.failures)} architecture gate(s) failed")
        return 1
    suffix = f", {len(gates.skips)} skipped" if gates.skips else ""
    cc.ok(f"all architecture gates passed{suffix}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
