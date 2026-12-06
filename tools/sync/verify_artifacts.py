# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Verify prebuilt artifacts against artifacts.lock and record measured facts.

Checks, per artifact file:
  * file present, size matches the lock
  * sha256 matches the lock (when pinned)
  * for APKs: manifest package/version match the lock; dex/lib/assets inventory
    is recorded; signing certificate SHA-256 is measured
  * for ELF: build-id, dynamic symbol count, Java_*/_Z* counts are measured
  * version match grade against upstream.lock's host target is recomputed

Writes a machine-readable report to artifacts/artifact-report.json (tracked; it
is a curated result file, not bulk data) and prints a summary.

    python tools/sync/verify_artifacts.py
    python tools/sync/verify_artifacts.py --json artifacts/artifact-report.json
"""

from __future__ import annotations

import argparse
import json
import subprocess
import sys
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import artifacts_lib as al  # noqa: E402
from tools.lib import cem_common as cc  # noqa: E402


def signer_sha256(apk: Path) -> str | None:
    """SHA-256 of the signing certificate, as apksigner reports it."""
    bt = None
    try:
        bt = cc.android_build_tools()
    except Exception:
        return None
    apksigner = None
    for suffix in (".bat", ".exe", ""):
        candidate = bt / ("apksigner" + suffix)
        if candidate.exists():
            apksigner = candidate
            break
    if apksigner is None:
        return None
    cmd = [str(apksigner), "verify", "--print-certs", str(apk)]
    if apksigner.suffix.lower() in (".bat",):
        import os
        cmd = [os.environ.get("COMSPEC", "cmd.exe"), "/c"] + cmd
    proc = subprocess.run(cmd, capture_output=True, text=True,
                          encoding="utf-8", errors="replace")
    if proc.returncode != 0:
        return None
    for line in (proc.stdout or "").splitlines():
        if "SHA-256 digest" in line:
            return line.split(":", 1)[1].strip()
    return None


def grade_version(artifact_version: str, host_version: str) -> dict:
    """Classify how close an artifact's Chromium version is to the host target.

    Grades are deliberately strict: `exact` requires full version equality.
    A shared milestone is `same-milestone`, one milestone away is
    `adjacent-milestone`, anything else is `unknown`. Only facts are recorded;
    whether a grade is *usable* is a policy decision made by the caller.
    """
    if not artifact_version:
        return {"grade": "unknown", "basis": "no version recorded"}
    if artifact_version == host_version:
        return {"grade": "exact", "basis": "full versionName equality"}
    art_parts = [p for p in artifact_version.replace("M", "").split(".") if p.isdigit()]
    host_parts = [p for p in host_version.split(".") if p.isdigit()]
    if art_parts and host_parts and art_parts[0] == host_parts[0]:
        return {"grade": "same-milestone",
                "basis": f"both milestones {art_parts[0]}, versions differ"}
    if art_parts and host_parts:
        try:
            delta = abs(int(art_parts[0]) - int(host_parts[0]))
        except ValueError:
            delta = 99
        if delta == 1:
            return {"grade": "adjacent-milestone",
                    "basis": f"milestones {art_parts[0]} vs {host_parts[0]}"}
    return {"grade": "unknown", "basis": "version strings incomparable"}


def inspect_apk_entry(path: Path) -> dict:
    facts: dict = {}
    info = al.apk_info(path)
    facts["manifest"] = info
    try:
        facts["zip"] = al.apk_zip_entries(path)
    except zipfile.BadZipFile as exc:
        facts["zip_error"] = str(exc)
    signer = signer_sha256(path)
    if signer:
        facts["signer_sha256"] = signer
    # The embedded native library is the engine boundary this project cares
    # about. Extract it to a temp file and record the measured ELF facts, so a
    # later verification can detect a silently swapped libchrome.so even when
    # the APK digest was not pinned.
    import tempfile
    with zipfile.ZipFile(path) as zf:
        candidates = [n for n in zf.namelist()
                      if n.startswith("lib/") and n.endswith("/libchrome.so")]
        if candidates:
            with tempfile.TemporaryDirectory() as tmp:
                target = Path(tmp) / "libchrome.so"
                target.write_bytes(zf.read(candidates[0]))
                elffacts = al.elf_facts(target)
            elffacts["zip_entry"] = candidates[0]
            facts["libchrome"] = elffacts
    return facts


def inspect_elf_entry(path: Path) -> dict:
    return al.elf_facts(path)


def verify(lock: dict, host: dict) -> dict:
    report: dict = {
        "generated_at": cc.timestamp(),
        "host_target": {
            "version": host.get("chrome_version"),
            "milestone": host.get("milestone"),
            "abi": host.get("abi_primary"),
        },
        "artifacts": {},
    }
    for artifact_id, spec in lock["artifacts"].items():
        cc.info(f"[{artifact_id}]")
        entry_report: dict = {
            "project": spec.get("project"),
            "upstream": spec.get("upstream"),
            "chromium_version": spec.get("chromium_version"),
            "abi": spec.get("abi"),
            "files": {},
            "problems": [],
        }
        for entry in al.file_entries(spec):
            path = al.local_path(artifact_id, entry)
            file_report: dict = {"kind": entry.get("kind")}
            if not path.exists():
                entry_report["problems"].append(f"missing: {entry['path']}")
                file_report["present"] = False
                entry_report["files"][entry["path"]] = file_report
                continue
            file_report["present"] = True
            file_report["size"] = path.stat().st_size
            if entry.get("size") and file_report["size"] != entry["size"]:
                entry_report["problems"].append(
                    f"size mismatch: {entry['path']} "
                    f"{file_report['size']} != {entry['size']}")
            actual_sha = al.sha256_file(path)
            file_report["sha256"] = actual_sha
            if entry.get("sha256") and actual_sha != entry["sha256"]:
                entry_report["problems"].append(
                    f"digest mismatch: {entry['path']}")

            kind = entry.get("kind")
            if kind == "apk":
                facts = inspect_apk_entry(path)
                file_report.update(facts)
                manifest = facts.get("manifest", {})
                if manifest.get("package"):
                    if spec.get("apk_package") and manifest["package"] != spec["apk_package"]:
                        entry_report["problems"].append(
                            f"package {manifest['package']} != "
                            f"{spec['apk_package']}")
                    if spec.get("apk_version_name"):
                        measured = manifest.get("version_name")
                        # Some channels suffix the versionName; require the
                        # release version to be the prefix.
                        if measured and not measured.startswith(
                                spec["apk_version_name"]):
                            entry_report["problems"].append(
                                f"versionName {measured} does not start with "
                                f"{spec['apk_version_name']}")
            elif kind == "so":
                file_report.update(inspect_elf_entry(path))
            entry_report["files"][entry["path"]] = file_report
        # recompute the version grade against the live host target
        entry_report["version_match"] = grade_version(
            spec.get("chromium_version", ""),
            host.get("chrome_version", ""),
        )
        # Policy, executable: only an exact-grade artifact may serve as a
        # binary-compatible engine input (artifacts.lock policy note 1). The
        # flag is derived, never hand-written, so a grade change flips it.
        grade = entry_report["version_match"]["grade"]
        entry_report["engine_input_allowed"] = (
            grade == "exact" and not entry_report["problems"])
        report["artifacts"][artifact_id] = entry_report
    return report


def require_engine_input(lock: dict, host: dict, artifact_id: str) -> int:
    """Exit 0 only when the artifact may be used as an engine input.

    This is the gate the engine build and CI call. It re-runs the same checks
    as verify() for one artifact and refuses on any mismatch, so a stale or
    partially-downloaded artifact cannot slip into a binary-compatible path by
    being present.
    """
    if artifact_id not in lock["artifacts"]:
        cc.error(f"unknown artifact {artifact_id!r}")
        return 2
    report = verify({"artifacts": {artifact_id: lock["artifacts"][artifact_id]}},
                    host)
    entry = report["artifacts"][artifact_id]
    if entry["problems"]:
        for problem in entry["problems"]:
            cc.error(f"{artifact_id}: {problem}")
        cc.error("artifact failed verification; it cannot be an engine input")
        return 1
    grade = entry["version_match"]["grade"]
    if grade != "exact":
        cc.error(f"{artifact_id} grades {grade} against host "
                 f"{host.get('chrome_version')}; only 'exact' may be an engine "
                 "input (analysis sample at best)")
        return 1
    cc.ok(f"{artifact_id} is an allowed engine input "
          f"(grade=exact, {len(entry['files'])} file(s) verified)")
    return 0


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--json", type=Path,
                    default=cc.REPO_ROOT / "artifacts" / "artifact-report.json")
    ap.add_argument("--quiet", action="store_true")
    ap.add_argument("--require-engine-input", metavar="ARTIFACT_ID",
                    help="exit 0 only when this artifact may be an engine "
                         "input (exact version grade, all files verified)")
    args = ap.parse_args(argv)

    lock = al.load_lock()
    upstream_lock = cc.load_lock()
    if args.require_engine_input:
        return require_engine_input(lock, upstream_lock["host_target"],
                                    args.require_engine_input)
    report = verify(lock, upstream_lock["host_target"])
    cc.write_text(args.json, json.dumps(report, indent=2, ensure_ascii=False) + "\n")

    problems = []
    for artifact_id, entry in report["artifacts"].items():
        for problem in entry["problems"]:
            problems.append(f"{artifact_id}: {problem}")
        if not args.quiet:
            grade = entry["version_match"]["grade"]
            present = sum(1 for f in entry["files"].values() if f.get("present"))
            print(f"  {artifact_id:<44} {present}/{len(entry['files'])} files "
                  f"  version-match={grade}")
    if problems:
        for problem in problems:
            cc.error(problem)
        return 1
    cc.ok(f"{len(report['artifacts'])} artifact(s) verified; report: ")
    cc.info(cc.rel(args.json))
    return 0


if __name__ == "__main__":
    sys.exit(main())
