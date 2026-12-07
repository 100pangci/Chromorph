# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Verify upstream integrity: pins, patch digests, licenses, and tree state.

Exit code 0 only when every check passes. This is the gate that CI and release
builds run before touching a build.

    python tools/sync/verify_upstream.py
    python tools/sync/verify_upstream.py --json artifacts/verify-report.json
"""

from __future__ import annotations

import argparse
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402

LICENSE_DIR = cc.REPO_ROOT / "licenses"
REQUIRED_LICENSES = {
    "chromium": "BSD-3-Clause",
    "thorium": "BSD-3-Clause",
    "titanium": "GPL-2.0",
    "vanadium": "GPL-2.0",
}


def checkout_path(name: str, spec: dict) -> Path:
    """Resolve where an upstream is checked out from the lock's `checkout`."""
    if "checkout" in spec:
        return cc.REPO_ROOT / spec["checkout"]
    return cc.UPSTREAM_DIR / name


class Verifier:
    def __init__(self) -> None:
        self.checks: list[dict] = []
        self.skips: list[dict] = []

    def check(self, name: str, ok: bool, detail: str = "") -> bool:
        self.checks.append({"name": name, "ok": ok, "detail": detail})
        (cc.ok if ok else cc.error)(f"{name}: {detail}" if detail else name)
        return ok

    def skip(self, name: str, reason: str) -> None:
        """Record a check that could not run. Never counted as a pass."""
        self.skips.append({"name": name, "reason": reason})
        cc.warn(f"{name}: SKIP — {reason}")

    @property
    def failed(self) -> list[dict]:
        return [c for c in self.checks if not c["ok"]]

    @property
    def ok(self) -> bool:
        """A skipped check is not a failure, but it is not a pass either.

        The distinction only holds when the caller opts into skips. By default
        the release gate treats any skip as unverified, because a verify that
        silently passes with the entire Chromium tree absent is worse than no
        verify at all.
        """
        return not self.failed and not self.skips


def verify_pins(v: Verifier) -> None:
    lock = cc.load_lock()
    for name, spec in lock["upstreams"].items():
        target = checkout_path(name, spec)
        if not (target / ".git").exists():
            if name == "chromium":
                v.skip(f"pin/{name}",
                       "checkout not staged; run sync-upstream --chromium-full on the Linux builder")
            else:
                v.check(f"pin/{name}", False, "checkout missing")
            continue
        head = cc.git_head(target)
        v.check(f"pin/{name}", head == spec["commit"],
                f"{head[:12]} (pin {spec['commit'][:12]})")


def verify_chromium_tag(v: Verifier) -> None:
    lock = cc.load_lock()
    spec = lock["upstreams"]["chromium"]
    target = checkout_path("chromium", spec)
    if not (target / ".git").exists():
        v.skip("chromium/tag", "checkout not staged")
        return
    # The tag commit must equal the lock commit.
    proc = cc.git(["rev-parse", f"refs/tags/{spec['tag']}^{{commit}}"],
                  cwd=target, check=False)
    if proc.returncode != 0:
        v.check("chromium/tag", False, f"tag {spec['tag']} absent locally")
        return
    resolved = proc.stdout.strip()
    v.check("chromium/tag", resolved == spec["commit"],
            f"{spec['tag']} -> {resolved[:12]}")


def verify_licenses(v: Verifier) -> None:
    lock = cc.load_lock()
    for name, expected in REQUIRED_LICENSES.items():
        spec = lock["upstreams"].get(name)
        if not spec:
            continue
        v.check(f"license/{name}", spec.get("license") == expected,
                f"{spec.get('license')} (expected {expected})")
    if not LICENSE_DIR.exists():
        v.skip("license/index",
               f"licenses directory missing at {cc.rel(LICENSE_DIR)}")
        return
    index = LICENSE_DIR / "SOURCES.json"
    v.check("license/index", index.exists(), cc.rel(index))


def verify_patch_stack(v: Verifier) -> None:
    stack_files = sorted(cc.PATCHES_DIR.glob("*.stack.json"))
    stack_files += sorted((cc.PATCHES_DIR / "android-extensions").glob("*.stack.json"))
    if not stack_files:
        v.check("patches/stacks", False, "no stack manifests found")
        return
    for sf in stack_files:
        stack = cc.load_json(sf)
        missing = []
        for entry in stack.get("patches", []):
            base = cc.REPO_ROOT / stack.get("base_dir", ".")
            if not (base / entry["patch"]).exists():
                missing.append(entry["patch"])
        v.check(f"patches/{sf.stem}", not missing,
                f"{len(stack.get('patches', []))} entries"
                + (f", missing {len(missing)}: {missing[:3]}" if missing else ""))


def verify_vendor_digests(v: Verifier) -> None:
    manifest = cc.PATCHES_DIR / "vendor" / "MANIFEST.json"
    if not manifest.exists():
        v.check("vendor/manifest", False, "patches/vendor/MANIFEST.json missing")
        return
    data = cc.load_json(manifest)
    bad = []
    for item in data.get("files", []):
        path = cc.REPO_ROOT / item["path"]
        if not path.exists():
            bad.append(f"{item['path']} missing")
        elif cc.sha256_file(path) != item["sha256"]:
            bad.append(f"{item['path']} digest mismatch")
    v.check("vendor/digests", not bad, f"{len(data.get('files', []))} files"
            + (f"; {len(bad)} bad" if bad else ""))


def verify_repo_clean(v: Verifier) -> None:
    lock = cc.load_lock()
    for name in ("thorium", "titanium"):
        target = checkout_path(name, lock["upstreams"][name])
        if not (target / ".git").exists():
            continue
        v.check(f"clean/{name}", not cc.git_is_dirty(target),
                "working tree dirty" if cc.git_is_dirty(target) else "clean")


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Verify CEM upstream integrity")
    parser.add_argument("--json", help="write machine-readable report")
    parser.add_argument("--allow-skip", action="store_true",
                        help="treat skipped checks as acceptable (dev checkouts "
                             "without the Chromium tree); off by default for the "
                             "release gate")
    args = parser.parse_args(argv)

    v = Verifier()
    cc.info("verifying pins, licenses, patch stacks, vendor digests")
    verify_pins(v)
    verify_chromium_tag(v)
    verify_licenses(v)
    verify_patch_stack(v)
    verify_vendor_digests(v)
    verify_repo_clean(v)

    ok = not v.failed and (args.allow_skip or not v.skips)
    summary = {
        "time": cc.timestamp(),
        "checks": v.checks,
        "skipped": v.skips,
        "passed": len(v.checks) - len(v.failed),
        "failed": len(v.failed),
        "skipped_count": len(v.skips),
        "ok": ok,
    }
    if args.json:
        cc.save_json(Path(args.json), summary)
        cc.info(f"report written to {args.json}")
    print(f"\n{summary['passed']}/{len(v.checks)} checks passed"
          + (f", {len(v.skips)} skipped" if v.skips else ""))
    if v.skips and not args.allow_skip:
        cc.error("skipped checks are treated as failures; pass --allow-skip "
                 "only for a development checkout")
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
