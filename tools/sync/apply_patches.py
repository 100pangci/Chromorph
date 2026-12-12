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


def _raw_stack(name: str) -> dict:
    """Load one stack manifest by name, from any patches/** directory.

    Stacks live beside their patches (patches/android-extensions/... for the
    vendored Thorium series, patches/chromorph/... for Chromorph's own
    patches). Searching recursively keeps the layout free to grow without
    teaching every caller a new hard-coded directory.
    """
    candidates = sorted(STACKS_DIR.rglob(f"{name}.stack.json"))
    if not candidates:
        raise cc.CemError(f"stack not found: {name}")
    # A shallower path is the canonical one; keep the choice deterministic.
    return cc.load_json(sorted(candidates, key=lambda p: (len(p.parts), str(p)))[0])


def load_stack(name: str, _seen: set[str] | None = None) -> dict:
    """Load a stack and flatten its includes.

    An included stack's entries are materialised in order and carry the
    absolute base directory they were declared with. That lets a Chromorph
    stack compose the generated Thorium series without copying its entries
    (and without the two lists drifting apart).
    """
    seen = set(_seen or ())
    if name in seen:
        raise cc.CemError(f"stack include cycle: {name}")
    seen.add(name)
    stack = _raw_stack(name)
    base = Path(stack.get("base_dir", "."))
    if not base.is_absolute():
        base = (cc.REPO_ROOT / base).resolve()
    entries: list[dict] = []
    conditions: dict = {}
    for included in stack.get("includes", []):
        child = load_stack(included, seen)
        entries.extend(child["patches"])
        for key, value in child.get("conditions", {}).items():
            conditions.setdefault(key, value)
    for entry in stack.get("patches", []):
        materialised = dict(entry)
        materialised["_base"] = str(base)
        entries.append(materialised)
    for key, value in stack.get("conditions", {}).items():
        conditions.setdefault(key, value)
    flattened = dict(stack)
    flattened["patches"] = entries
    flattened["conditions"] = conditions
    return flattened


def resolve_entry_path(entry: dict, stack: dict) -> Path:
    base = Path(entry["_base"]) if entry.get("_base") else Path(stack.get("base_dir", "."))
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
    # --no-backup-if-mismatch: a refused hunk must not leave .orig copies of
    # every touched file, and -r /dev/null keeps .rej from piling up. Both
    # only matter when a hunk is refused; callers already treat refusal as a
    # failed step. The 277 .rej files from the 2026-12-08 run came from
    # missing these flags, not from the patch being genuinely incompatible.
    cmd = ["patch", f"-p{strip}", "--forward", "--batch",
           "--no-backup-if-mismatch", "-r", "-"]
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


def patch_added_lines(path: Path, strip: int = 1) -> dict[str, list[str]]:
    """The `+` lines of a unified diff, grouped by target path.

    Used to answer "is this patch already in the tree?" when neither
    `git apply` direction works. That happens when a *later* patch in the
    stack rewrites the same file the earlier patch touched: the earlier
    patch's context no longer matches (forward fails) and its additions are
    no longer the tail of a clean reverse (reverse fails), yet every line it
    adds is still present. Treating that as a conflict is what blocked the
    build host on a fully applied stack.
    """
    text = path.read_text(encoding="utf-8", errors="replace")
    added: dict[str, list[str]] = {}
    current = None
    for line in text.splitlines():
        if line.startswith("diff --git "):
            current = None
            continue
        if line.startswith("+++ "):
            name = line[4:].split("\t", 1)[0]
            if name == "/dev/null":
                current = None
                continue
            if name.startswith("b/") or name.startswith("a/"):
                name = name[2:]
            current = name
            continue
        if line.startswith("+") and not line.startswith("+++"):
            if current is not None:
                added.setdefault(current, []).append(line[1:])
    return added


def patch_removed_lines(path: Path) -> dict[str, set[str]]:
    """The `-` lines of a unified diff, grouped by target path.

    Used to excuse an addition that a later patch in the same stack removed
    or replaced on purpose. Without this, a patch that installs
    `return DeviceInfo.isDesktopFalse()` and a later patch that replaces it
    with `return true;` make the first patch look unapplied, because its
    added line is no longer in the file.
    """
    text = path.read_text(encoding="utf-8", errors="replace")
    removed: dict[str, set[str]] = {}
    current = None
    for line in text.splitlines():
        if line.startswith("diff --git "):
            current = None
            continue
        if line.startswith("+++ "):
            name = line[4:].split("\t", 1)[0]
            if name == "/dev/null":
                current = None
                continue
            if name.startswith("b/") or name.startswith("a/"):
                name = name[2:]
            current = name
            continue
        if line.startswith("-") and not line.startswith("---"):
            if current is not None:
                removed.setdefault(current, set()).add(line[1:])
    return removed


def patch_present(root: Path, path: Path,
                  later_removed: dict[str, set[str]] | None = None) -> bool:
    """True when every line a patch adds is present, or later removed.

    A file may be absent because the patch deletes it; those entries were
    filtered out at parse time. A patch that only removes lines (no additions
    anywhere) cannot be verified this way and is reported absent, so it keeps
    the conflict path instead of being waved through.

    `later_removed` maps target path to lines that *later patches in the same
    stack* delete. An addition missing from the tree is excused only when one
    of those later removals names it: that is the stack's own author saying
    "this content was replaced on purpose", not a mismatch we are guessing
    away. A genuinely unapplied patch has additions that no later patch
    removes, so they still fail the check.
    """
    added = patch_added_lines(path)
    if not added:
        return False
    checked = 0
    excused = 0
    later_removed = later_removed or {}
    for name, lines in added.items():
        target = root / name
        if not target.exists():
            return False
        body = target.read_text(encoding="utf-8", errors="replace")
        gone = later_removed.get(name, set())
        for line in lines:
            if not line.strip():
                continue
            checked += 1
            if line in body:
                continue
            if line in gone:
                excused += 1
                continue
            return False
    return checked > 0


def probe(entry: dict, path: Path, earlier_targets: set[str] | None = None,
          later_removed: dict[str, set[str]] | None = None) -> dict:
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

    # Neither direction of either tool applied. Before calling it a conflict,
    # ask the weaker but sufficient question: is every line this patch adds
    # already in the tree? If so the patch's effect is present, and the usual
    # reason both directions fail is a later patch in the same stack having
    # rewritten the surrounding context. Still report the tool stderr so a
    # genuine conflict (some additions missing) remains visible.
    if patch_present(cwd, path, later_removed):
        return {"patch": entry["patch"], "status": "already-applied", "root": root,
                "tool": "content", "verified_by": "added-lines-present"}

    return {
        "patch": entry["patch"],
        "status": "conflict",
        "root": root,
        "stderr": (proc.stderr or "")[-1200:],
        "hint": "git apply rejected it; install GNU patch for the fallback path"
        if not patch_bin else "both git apply and GNU patch rejected it",
    }


def apply_one(entry: dict, path: Path, *, reverse: bool = False,
              later_removed: dict[str, set[str]] | None = None) -> dict:
    """Apply or revert one patch, with an idempotence guard.

    The guard is not a convenience: GNU patch fallback is *not atomic*. On a
    tree where the patch is already applied but git cannot prove it (a later
    patch in the stack rewrote the context), `patch` happily applies the
    hunks a second time -- this actually happened, doubling
    ExtensionActionsBridge::ClearExtensionData and leaving 277 .rej files.
    So before any mutating run, both directions and the content question are
    answered non-destructively; only a patch that is neither present nor
    cleanly applicable is touched at all.
    """
    root = entry.get("root") or ""
    cwd = SRC / root if root else SRC
    strip = entry.get("strip", 1)

    if not reverse:
        # Already applied? Ask non-destructively, in order of strength:
        #   1. reverse --check succeeds: the patch is exactly in the tree.
        #   2. every line it adds is present (modulo later in-stack removals):
        #      a later patch rewrote the context, but the effect is there.
        # `git apply --check` never writes; GNU patch --dry-run never writes.
        back = _run_git_apply(cwd, path, strip, check=True, reverse=True)
        if back.returncode == 0:
            return {"patch": entry["patch"], "status": "already-applied",
                    "root": root, "tool": "git"}
        if patch_present(cwd, path, later_removed):
            return {"patch": entry["patch"], "status": "already-applied",
                    "root": root, "tool": "content",
                    "verified_by": "added-lines-present"}
        # Not present, so a real apply is needed. Use `git apply` first; it is
        # atomic. Reach for GNU patch only after a successful dry run.
        proc = _run_git_apply(cwd, path, strip, check=False, reverse=False)
        tool = "git"
        if proc.returncode != 0 and _patch_tool():
            dry = _run_gnu_patch(cwd, path, strip, check=True, reverse=False)
            if dry.returncode != 0:
                return {"patch": entry["patch"], "status": "failed",
                        "root": root, "tool": "gnu-patch",
                        "exit_code": dry.returncode,
                        "stderr": (proc.stderr or dry.stderr or "")[-1200:]}
            proc = _run_gnu_patch(cwd, path, strip, check=False, reverse=False)
            tool = "gnu-patch"
    else:
        proc = _run_git_apply(cwd, path, strip, check=False, reverse=True)
        tool = "git"
        if proc.returncode != 0 and _patch_tool():
            dry = _run_gnu_patch(cwd, path, strip, check=True, reverse=True)
            if dry.returncode != 0:
                return {"patch": entry["patch"], "status": "failed",
                        "root": root, "tool": "gnu-patch",
                        "exit_code": dry.returncode,
                        "stderr": (proc.stderr or dry.stderr or "")[-1200:]}
            proc = _run_gnu_patch(cwd, path, strip, check=False, reverse=True)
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


def _later_removed_for(stack: dict, index: int) -> dict[str, set[str]]:
    """Lines that patches after `index` delete, per target file.

    Passed to the content fallback so an addition a later patch deliberately
    replaced does not make this patch look unapplied.
    """
    merged: dict[str, set[str]] = {}
    for entry in stack["patches"][index + 1:]:
        path = resolve_entry_path(entry, stack)
        if not path.exists():
            continue
        for name, lines in patch_removed_lines(path).items():
            merged.setdefault(name, set()).update(lines)
    return merged


def cmd_probe(stack_name: str) -> int:
    stack = load_stack(stack_name)
    results = []
    bad = 0
    earlier_targets: set[str] = set()
    for i, entry in enumerate(stack["patches"]):
        if entry.get("condition") and not cc.patch_condition_enabled(
                entry["condition"], stack.get("conditions", {})):
            results.append({"patch": entry["patch"], "status": "skipped"})
            continue
        path = resolve_entry_path(entry, stack)
        res = probe(entry, path, earlier_targets,
                    _later_removed_for(stack, i))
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
    indices = (list(range(len(stack["patches"]) - 1, -1, -1)) if reverse
               else list(range(len(stack["patches"]))))
    for i in indices:
        entry = stack["patches"][i]
        if entry.get("condition") and not cc.patch_condition_enabled(
                entry["condition"], stack.get("conditions", {})):
            results.append({"patch": entry["patch"], "status": "skipped"})
            continue
        path = resolve_entry_path(entry, stack)
        if dry_run:
            results.append(probe(entry, path))
            continue
        # Later-removal context only matters forward: reverting must fail
        # loudly rather than reason about other patches' content.
        later = None if reverse else _later_removed_for(stack, i)
        res = apply_one(entry, path, reverse=reverse, later_removed=later)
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


def cmd_verify_applied(stack_name: str) -> int:
    """Assert every patch in a stack is already applied, without mutating.

    Build scripts call this before gn gen. A build must never repair the
    checkout silently: the tree it compiles has to be the declared upstream
    commit plus a declared patch stack, or the artifact's provenance is
    unknown.
    """
    stack = load_stack(stack_name)
    failures = []
    checked = 0
    for index, entry in enumerate(stack["patches"]):
        if entry.get("condition") and not cc.patch_condition_enabled(
                entry["condition"], stack.get("conditions", {})):
            continue
        path = resolve_entry_path(entry, stack)
        checked += 1
        if not path.exists():
            failures.append((entry["patch"], "patch file missing"))
            continue
        root = entry.get("root") or ""
        cwd = SRC / root if root else SRC
        strip = entry.get("strip", 1)
        back = _run_git_apply(cwd, path, strip, check=True, reverse=True)
        if back.returncode == 0:
            continue
        # Content fallback: a later patch in the same stack may have rewritten
        # the context while this patch's effect is still present.
        later = _later_removed_for(stack, index)
        if patch_present(cwd, path, later):
            continue
        failures.append((entry["patch"], "not applied"))
    if failures:
        cc.error(f"stack {stack_name} is not applied to {cc.rel(SRC)}:")
        for patch, reason in failures:
            cc.error(f"  - {patch}: {reason}")
        cc.error(
            f"apply it with: python tools/sync/apply_patches.py --apply "
            f"--stack {stack_name}\n"
            f"starting from the pinned commit in upstream.lock"
        )
        return 1
    cc.ok(f"stack {stack_name}: {checked} patches applied")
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
    group.add_argument("--verify-applied", action="store_true",
                       help="assert the stack is applied without mutating")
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
        if args.verify_applied:
            return cmd_verify_applied(args.stack)
    except cc.CemError as exc:
        cc.error(str(exc))
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
