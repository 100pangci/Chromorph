# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Regenerate upstream.lock from live upstream state.

Only run deliberately. For every repo the script resolves the requested ref to
a commit, checks the result is consistent (e.g. Thorium branch milestone must
match the Chromium tag milestone), and writes a new lock.

    python tools/sync/gen_lock.py --chromium-tag 159.0.8154.58 \
        --thorium main --titanium main --vanadium-tag 158.0.8127.107.0 \
        --out upstream.lock.next

The tool never overwrites upstream.lock in place unless --write is passed.
"""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402


def resolve_tag(url: str, tag: str) -> str:
    sha = cc.git_remote_tag_commit(url, tag)
    if not sha:
        raise cc.CemError(f"cannot resolve {url} {tag}")
    return sha


def resolve_branch(url: str, branch: str) -> str:
    proc = cc.run(["git", "ls-remote", url, f"refs/heads/{branch}"], check=False, timeout=120)
    if proc.returncode != 0 or not proc.stdout.strip():
        raise cc.CemError(f"cannot resolve branch {branch} of {url}")
    return proc.stdout.split()[0]


def milestone_of(tag: str) -> int:
    m = re.match(r"^(\d+)\.", tag)
    if not m:
        raise cc.CemError(f"tag {tag} has no milestone prefix")
    return int(m.group(1))


def thorium_branch_milestone(branch: str) -> int | None:
    """Thorium names release branches M<n>; main tracks the current milestone."""
    m = re.match(r"^M(\d+)$", branch)
    return int(m.group(1)) if m else None


def build_lock(args, base: dict) -> dict:
    lock = dict(base)
    chromium = lock["upstreams"]["chromium"]
    chromium["tag"] = args.chromium_tag
    chromium["ref"] = f"refs/tags/{args.chromium_tag}"
    chromium["commit"] = resolve_tag(chromium["url"], args.chromium_tag)
    ms = milestone_of(args.chromium_tag)
    lock["host_target"]["chrome_version"] = args.chromium_tag
    lock["host_target"]["chromium_tag"] = args.chromium_tag
    lock["host_target"]["milestone"] = ms
    lock["host_target"]["chromium_commit"] = chromium["commit"]

    thorium = lock["upstreams"]["thorium"]
    thorium["ref"] = f"refs/heads/{args.thorium}"
    thorium["branch"] = args.thorium
    thorium["commit"] = resolve_branch(thorium["url"], args.thorium)
    t_branch_ms = thorium_branch_milestone(args.thorium)
    if t_branch_ms is not None and t_branch_ms != ms:
        raise cc.CemError(
            f"Thorium branch {args.thorium} is M{t_branch_ms} but Chromium tag is M{ms}. "
            f"Refusing to write an incompatible lock."
        )
    thorium["milestone"] = ms

    titanium = lock["upstreams"]["titanium"]
    titanium["commit"] = resolve_branch(titanium["url"], args.titanium)
    titanium["ref"] = f"refs/heads/{args.titanium}"
    titanium["branch"] = args.titanium

    vanadium = lock["upstreams"]["vanadium"]
    vanadium["tag"] = args.vanadium_tag
    vanadium["ref"] = f"refs/tags/{args.vanadium_tag}"
    vanadium["commit"] = resolve_tag(vanadium["url"], args.vanadium_tag)
    titanium["submodule"]["tag"] = args.vanadium_tag
    titanium["submodule"]["commit"] = vanadium["commit"]

    lock["generated_at"] = cc.timestamp()
    return lock


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Regenerate upstream.lock")
    parser.add_argument("--chromium-tag", required=True)
    parser.add_argument("--thorium", default="main")
    parser.add_argument("--titanium", default="main")
    parser.add_argument("--vanadium-tag", required=True)
    parser.add_argument("--out", default="upstream.lock.next")
    parser.add_argument("--write", action="store_true", help="overwrite upstream.lock")
    args = parser.parse_args(argv)

    base = cc.load_lock()
    try:
        lock = build_lock(args, base)
    except cc.CemError as exc:
        cc.error(str(exc))
        return 1
    out = cc.LOCK_PATH if args.write else cc.REPO_ROOT / args.out
    cc.save_json(out, lock)
    cc.ok(f"wrote {cc.rel(out)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
