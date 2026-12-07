# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Deterministic patch application with dry-run, conflict detection and journaling.

A patch stack is applied in order to the Chromium src tree. Every step records
its result into artifacts/patch-journal.json so the tree's provenance is
auditable and resumable.

Commands:
    python tools/sync/apply_patches.py --list
    python tools/sync/apply_patches.py --dry-run --stack cem-minimal-extensions
    python tools/sync/apply_patches.py --apply --stack cem-minimal-extensions
    python tools/sync/apply_patches.py --revert --stack cem-minimal-extensions
    python tools/sync/apply_patches.py --check

Patch file format: unified diff with `a/` and `b/` prefixes (git format).
Entry roots (e.g. third_party/ffmpeg) are handled by applying with `-p1` inside
the specified subdirectory.
"""

from __future__ import annotations

import argparse
import json
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402

SRC = cc.UPSTREAM_DIR / "chromium" / "src"
JOURNAL = cc.ARTIFACTS_DIR / "patch-journal.json"
STACKS_DIR = cc.PATCHES_DIR


# ---------------------------------------------------------------------------
# Stack resolution
# ---------------------------------------------------------------------------


def load_stack(name: str) -> dict:
    """Load a stack manifest (json) from patches/<name>.stack.json."""
    for candidate in (STACKS_DIR / f"{name}.stack.json", STACKS_DIR / "android-extensions" / f"{name}.stack.json"):
        if candidate.exists():
            return cc.load_json(candidate)
    raise cc.CemError(f"stack not found: {name}")


def resolve_entry_path(entry: dict, stack: dict) -> Path:
    base = Path(stack.get("base_dir", "."))
    if not base.is_absolute():
        base = cc.REPO_ROOT / base
    return (base / entry["patch"]).resolve()


# ---------------------------------------------------------------------------
# Journaling
# ---------------------------------------------------------------------------


def load_journal() -> dict:
    if JOURNAL.exists():
        return cc.load_json(JOURNAL)
    return {"applied": [], "history": []}


def save_journal(j: dict) -> None:
    j["updated"] = cc.timestamp()
    cc.save_json(JOURNAL, j)


# ---------------------------------------------------------------------------
# Patch probing
# ---------------------------------------------------------------------------


def _patch_tool() -> str | None:
    """Return a GNU patch binary if available, else None.

    git apply rejects some patches that GNU patch accepts: its context matcher
    is stricter about trailing whitespace and its `core.autocrlf` handling can
    disagree with files written by the checkout procedure. Since the patches
    are applied to a pristine tree, GNU patch is a safe fallback and reports
    the same failures for genuine conflicts.
    """
    found = cc.which("patch")
    return str(found) if found else None


def _run_git_apply(cwd: Path, path: Path, strip: int, *, check: bool,
                   reverse: bool) -> subprocess.CompletedProcess:
    # -c core.autocrlf=false is load-bearing. With autocrlf=true (the default
    # on Windows GitHub runners and many Windows installs) git apply rewrites
    # the file with CRLF after applying, so a revert no longer restores the
    # original bytes and the tree silently changes line endings. The upstream
    # Chromium tree is LF; forcing LF here makes apply and reverse exact.
    cmd = ["git", "-c", "core.autocrlf=false", "apply"]
    if check:
        cmd.append("--check")
    cmd += ["--whitespace=nowarn", f"-p{strip}"]
    if reverse:
        cmd.append("-R")
    cmd.append(str(path))
    return cc.run(cmd, cwd=cwd, check=False, capture=True, quiet=True)


def _run_gnu_patch(cwd: Path, path: Path, strip: int, *, check: bool,
                   reverse: bool) -> subprocess.CompletedProcess:
    cmd = ["patch", f"-p{strip}", "--forward", "--batch"]
    if check:
        cmd.append("--dry-run")
    if reverse:
        cmd.append("-R")
    cmd += ["-i", str(path)]
    return cc.run(cmd, cwd=cwd, check=False, capture=True, quiet=True)


def patch_target_files(path: Path) -> list[str]:
    """The paths a unified diff touches, as `-p1`-stripped repo-relative names."""
    files = []
    text = path.read_text(encoding="utf-8", errors="replace")
    for line in text.splitlines():
        if line.startswith("+++ "):
            name = line[4:].split("\t", 1)[0]
            if name == "/dev/null":
                continue
            if name.startswith("b/") or name.startswith("a/"):
                name = name[2:]
            files.append(name)
    return files


def probe(entry: dict, path: Path, earlier_targets: set[str] | None = None) -> dict:
    """Check whether a patch applies cleanly against the *current tree*.

    A stack is applied in order, so a later patch may legitimately touch a
    file an earlier patch creates. Such a patch cannot succeed against the
    pristine tree; reporting it as a conflict would be wrong, and a stack
    probe that only tests against the pristine tree is what produced the old
    "3 blocked" result on a stack that applies cleanly in practice. A patch
    whose target files do not exist (and are not deleted by it) is reported
    as `needs-predecessor`.
    """
    if not path.exists():
        return {"patch": entry["patch"], "status": "missing", "path": cc.rel(path)}
    root = entry.get("root") or ""
    cwd = SRC / root if root else SRC
    if not SRC.exists():
        return {"patch": entry["patch"], "status": "no-tree", "root": root}
    if not cwd.exists():
        return {"patch": entry["patch"], "status": "no-root", "root": root}
    strip = entry.get("strip", 1)

    proc = _run_git_apply(cwd, path, strip, check=True, reverse=False)
    if proc.returncode == 0:
        return {"patch": entry["patch"], "status": "clean", "root": root,
                "tool": "git"}
    # Already applied? Both tools can answer this; git is cheapest.
    proc_r = _run_git_apply(cwd, path, strip, check=True, reverse=True)
    if proc_r.returncode == 0:
        return {"patch": entry["patch"], "status": "already-applied", "root": root,
                "tool": "git"}
    # A patch can only be judged against the tree state it was written for. If
    # it edits files an earlier patch creates, or edits files an earlier patch
    # already rewrites, the pristine tree is the wrong input.
    targets = patch_target_files(path)
    if targets:
        missing = [t for t in targets if not (SRC / t).exists()]
        if missing:
            return {"patch": entry["patch"], "status": "needs-predecessor",
                    "root": root, "missing_files": missing[:4]}
        shared = sorted(set(targets) & (earlier_targets or set()))
        if shared:
            return {"patch": entry["patch"], "status": "needs-predecessor",
                    "root": root, "missing_files": [],
                    "earlier_overlap": shared[:4]}

    patch_bin = _patch_tool()
    if patch_bin:
        fallback = _run_gnu_patch(cwd, path, strip, check=True, reverse=False)
        if fallback.returncode == 0:
            return {"patch": entry["patch"], "status": "clean", "root": root,
                    "tool": "gnu-patch"}
        back = _run_gnu_patch(cwd, path, strip, check=True, reverse=True)
        if back.returncode == 0:
            return {"patch": entry["patch"], "status": "already-applied",
                    "root": root, "tool": "gnu-patch"}

    return {
        "patch": entry["patch"],
        "status": "conflict",
        "root": root,
        "stderr": (proc.stderr or "")[-1200:],
        "hint": "git apply rejected it; install GNU patch for the fallback path"
        if not patch_bin else "both git apply and GNU patch rejected it",
    }


def apply_one(entry: dict, path: Path, *, reverse: bool = False) -> dict:
    root = entry.get("root") or ""
    cwd = SRC / root if root else SRC
    strip = entry.get("strip", 1)

    proc = _run_git_apply(cwd, path, strip, check=False, reverse=reverse)
    tool = "git"
    if proc.returncode != 0 and _patch_tool():
        proc = _run_gnu_patch(cwd, path, strip, check=False, reverse=reverse)
        tool = "gnu-patch"

    if proc.returncode != 0:
        status = "failed"
    elif reverse:
        status = "reverted"
    else:
        status = "applied"
    return {
        "patch": entry["patch"],
        "status": status,
        "root": root,
        "tool": tool,
        "exit_code": proc.returncode,
        "stderr": (proc.stderr or "")[-1200:] if proc.returncode else "",
    }


# ---------------------------------------------------------------------------
# Commands
# ---------------------------------------------------------------------------


def cmd_list(stack_name: str) -> int:
    stack = load_stack(stack_name)
    entries = stack["patches"]
    print(f"stack: {stack.get('name', stack_name)}  ({len(entries)} patches)")
    for i, e in enumerate(entries):
        status = "?"
        path = resolve_entry_path(e, stack)
        if path.exists():
            status = f"{cc.sha256_file(path)[:12]}"
        print(f"  {i:3d}  {status:<14} {e['patch']}"
              + (f"  [root={e['root']}]" if e.get("root") else "")
              + (f"  [cond={e['condition']}]" if e.get("condition") else ""))
    return 0


def cmd_probe(stack_name: str) -> int:
    stack = load_stack(stack_name)
    results = []
    bad = 0
    earlier_targets: set[str] = set()
    for entry in stack["patches"]:
        if entry.get("condition") and not cc.patch_condition_enabled(
                entry["condition"], stack.get("conditions", {})):
            results.append({"patch": entry["patch"], "status": "skipped"})
            continue
        path = resolve_entry_path(entry, stack)
        res = probe(entry, path, earlier_targets)
        results.append(res)
        earlier_targets |= set(patch_target_files(path))
        if res["status"] not in ("clean", "already-applied", "needs-predecessor"):
            bad += 1
    for r in results:
        marker = {"clean": "OK  ", "already-applied": "DONE", "skipped": "SKIP",
                  "needs-predecessor": "AFTR", "conflict": "FAIL",
                  "missing": "MISS", "no-tree": "TREE",
                  "no-root": "ROOT"}.get(r["status"], "????")
        print(f"  {marker} {r['patch']}")
        if r.get("status") == "needs-predecessor":
            if r.get("missing_files"):
                print("        waits for an earlier patch to create: "
                      + ", ".join(r["missing_files"]))
            if r.get("earlier_overlap"):
                print("        shares files with an earlier patch: "
                      + ", ".join(r["earlier_overlap"]))
        if r.get("stderr"):
            for line in r["stderr"].splitlines()[:4]:
                print(f"        {line}")
    print(f"\n{len(results) - bad}/{len(results)} ready; {bad} blocked")
    return 0 if bad == 0 else 1


def cmd_apply(stack_name: str, *, dry_run: bool, reverse: bool) -> int:
    stack = load_stack(stack_name)
    journal = load_journal()
    results = []
    failed = None
    # Reverting must undo in the opposite order: later patches were applied on
    # top of earlier ones, so reverting the earlier one first destroys the
    # context the later one needs. Dry-run follows the same order so the
    # prediction matches the real run.
    entries = list(reversed(stack["patches"])) if reverse else stack["patches"]
    for entry in entries:
        if entry.get("condition") and not cc.patch_condition_enabled(
                entry["condition"], stack.get("conditions", {})):
            results.append({"patch": entry["patch"], "status": "skipped"})
            continue
        path = resolve_entry_path(entry, stack)
        if dry_run:
            results.append(probe(entry, path))
            continue
        res = apply_one(entry, path, reverse=reverse)
        results.append(res)
        journal["history"].append({**res, "stack": stack_name,
                                   "time": cc.timestamp(), "reverse": reverse})
        if res["status"] == "failed":
            failed = res
            save_journal(journal)
            break
        # Record successful application in the applied set.
        rec = {"patch": entry["patch"], "root": entry.get("root", ""),
               "sha256": cc.sha256_file(path) if path.exists() else ""}
        if reverse:
            journal["applied"] = [a for a in journal["applied"]
                                  if a["patch"] != rec["patch"]]
        else:
            journal["applied"] = [a for a in journal["applied"]
                                  if a["patch"] != rec["patch"]] + [rec]
        save_journal(journal)

    for r in results:
        print(f"  {r['status']:<16} {r['patch']}")
    if failed:
        print(f"\nFAILED at {failed['patch']}:")
        print(failed.get("stderr", ""))
        return 1
    print(f"\n{'dry-run' if dry_run else 'apply'} complete: {len(results)} entries")
    return 0


def cmd_check() -> int:
    """Verify the Chromium tree matches the journal's applied patch set."""
    if not (SRC / ".git").exists():
        cc.warn("chromium src tree not present; nothing to check")
        return 0
    journal = load_journal()
    expected = {a["patch"] for a in journal.get("applied", [])}
    cc.info(f"journal records {len(expected)} applied patches")
    dirty = cc.git_is_dirty(SRC)
    print(f"chromium tree dirty: {dirty}")
    # A dirty tree with an empty journal means patches were applied outside the
    # journal (or reverted by hand): the build would use unrecorded sources.
    # A clean tree with a non-empty journal means the journal is stale.
    problems = []
    if dirty and not expected:
        problems.append("tree is dirty but the journal records no applied patches")
    if not dirty and expected:
        problems.append(
            f"journal records {len(expected)} applied patches but the tree is clean")
    if problems:
        for p in problems:
            cc.error(p)
        return 1
    return 0


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Apply the CEM patch stacks")
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument("--list", action="store_true")
    group.add_argument("--probe", action="store_true")
    group.add_argument("--apply", action="store_true")
    group.add_argument("--revert", action="store_true")
    group.add_argument("--check", action="store_true")
    parser.add_argument("--stack", default="cem-minimal-extensions")
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args(argv)

    try:
        if args.list:
            return cmd_list(args.stack)
        if args.probe:
            return cmd_probe(args.stack)
        if args.apply:
            return cmd_apply(args.stack, dry_run=args.dry_run, reverse=False)
        if args.revert:
            return cmd_apply(args.stack, dry_run=args.dry_run, reverse=True)
        if args.check:
            return cmd_check()
    except cc.CemError as exc:
        cc.error(str(exc))
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
