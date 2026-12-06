# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""CEM upstream synchronization.

Fetches every pinned upstream at the exact commit recorded in upstream.lock and
verifies the result. Safe to run repeatedly; never leaves a half-updated tree.

Modes:
    python tools/sync/sync_upstream.py --all
    python tools/sync/sync_upstream.py --repo thorium
    python tools/sync/sync_upstream.py --status
    python tools/sync/sync_upstream.py --chromium-full     # gclient-based checkout

Chromium checkout notes:
  * A full Chromium checkout requires depot_tools + gclient and ~120 GiB.
  * `--chromium-full` writes .gclient and invokes gclient when depot_tools is
    on PATH; otherwise it stages the git checkout and prints next steps.
  * The default `--all` only fetches the small reference repositories plus the
    Chromium git object (no DEPS sync), which is enough for patch authoring.
"""

from __future__ import annotations

import argparse
import shutil
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402

CHROMIUM_DIR = cc.UPSTREAM_DIR / "chromium"
CHROMIUM_SRC = CHROMIUM_DIR / "src"

SMALL_REPOS = ("thorium", "titanium", "vanadium")


# ---------------------------------------------------------------------------
# Status
# ---------------------------------------------------------------------------


def status() -> int:
    lock = cc.load_lock()
    rc = 0
    for name, spec in lock["upstreams"].items():
        target = checkout_target(name, spec)
        pinned = spec["commit"]
        if not (target / ".git").exists():
            cc.warn(f"{name:<10} MISSING   (expected {cc.rel(target)})")
            rc = 1
            continue
        head = cc.git_head(target)
        state = "OK       " if head == pinned else "MISMATCH "
        if head != pinned:
            rc = 1
        dirty = " dirty" if cc.git_is_dirty(target) else ""
        cc.log("ok" if head == pinned else "warn",
               f"{name:<10} {state} {head[:12]} pin={pinned[:12]}{dirty}")
    return rc


# ---------------------------------------------------------------------------
# Pinned clone/fetch
# ---------------------------------------------------------------------------


def _fetch_pinned(name: str, spec: dict, target: Path, *, depth: int = 1) -> None:
    """Ensure `target` is a git checkout at exactly spec['commit']."""
    ref = spec.get("ref") or "HEAD"
    url = spec["url"]
    pinned = spec["commit"]

    if not (target / ".git").exists():
        cc.info(f"{name}: initializing {cc.rel(target)}")
        target.mkdir(parents=True, exist_ok=True)
        cc.git(["init", "-q"], cwd=target)
        cc.git(["remote", "add", "origin", url], cwd=target, check=False)

    remotes = cc.git_output(["remote"], cwd=target).split()
    if "origin" not in remotes:
        cc.git(["remote", "add", "origin", url], cwd=target)
    else:
        cc.git(["remote", "set-url", "origin", url], cwd=target)

    have = cc.git_ref_exists(target, "HEAD") and cc.git_head(target)
    if have == pinned:
        cc.ok(f"{name}: already at pinned commit {pinned[:12]}")
        return

    # Try fetching the exact commit. googlesource allows SHA fetch; GitHub
    # may reject it, in which case we fetch the ref and check it out.
    fetched = False
    proc = cc.git(
        ["fetch", f"--depth={depth}", "origin", pinned],
        cwd=target, check=False,
    )
    if proc.returncode == 0:
        fetched = True
        checkout_ref = pinned
    else:
        proc = cc.git(
            ["fetch", f"--depth={depth}", "origin", ref],
            cwd=target, check=False,
        )
        if proc.returncode == 0:
            fetched = True
            checkout_ref = "FETCH_HEAD"
            # Verify the fetched ref matches the pin.
            head = cc.git_output(["rev-parse", "FETCH_HEAD"], cwd=target)
            if head != pinned:
                raise cc.CemError(
                    f"{name}: fetched ref {ref} = {head[:12]} but lock pins {pinned[:12]}. "
                    f"Either the pin is stale or the branch moved; refusing to continue."
                )
    if not fetched:
        raise cc.CemError(
            f"{name}: unable to fetch {ref} from {url}.\n"
            f"stderr: {(proc.stderr or '')[-1500:]}"
        )

    cc.git(["checkout", "-q", "--detach", checkout_ref], cwd=target)
    head = cc.git_head(target)
    if head != pinned:
        raise cc.CemError(f"{name}: after checkout HEAD={head[:12]} but pin={pinned[:12]}")
    cc.ok(f"{name}: checked out {head[:12]}")


def checkout_target(name: str, spec: dict) -> Path:
    """Resolve an upstream's checkout path from the lock.

    Chromium's git checkout lives at upstream/chromium/src (the gclient
    solution root), and vanadium lives under titanium as a submodule. Ignoring
    the lock's `checkout` field here previously made --repo vanadium populate
    the wrong directory and status() report chromium MISSING forever.
    """
    if "checkout" in spec:
        return cc.REPO_ROOT / spec["checkout"]
    return cc.UPSTREAM_DIR / name


def sync_small(name: str) -> None:
    lock = cc.load_lock()
    spec = lock["upstreams"][name]
    _fetch_pinned(name, spec, checkout_target(name, spec))


def sync_titanium_submodule() -> None:
    """Pin Titanium's vanadium submodule without a recursive clone."""
    lock = cc.load_lock()
    sub = lock["upstreams"]["titanium"]["submodule"]
    target = cc.UPSTREAM_DIR / "titanium" / "vanadium"
    url = sub["url"]
    pinned = sub["commit"]
    if not (target / ".git").exists():
        target.mkdir(parents=True, exist_ok=True)
        cc.git(["init", "-q"], cwd=target)
        cc.git(["remote", "add", "origin", url], cwd=target, check=False)
    proc = cc.git(["fetch", "--depth=1", "origin", pinned], cwd=target, check=False)
    if proc.returncode != 0:
        proc = cc.git(["fetch", "--depth=1", "origin", sub["tag"]], cwd=target, check=False)
    if proc.returncode != 0:
        cc.warn(f"titanium/vanadium: fetch failed; leaving submodule empty (reference-only)")
        return
    cc.git(["checkout", "-q", "--detach", "FETCH_HEAD"], cwd=target)
    head = cc.git_head(target)
    # A tag is movable and a SHA fetch can land on the wrong object if the
    # remote is compromised. The lock is authoritative, so verify and refuse.
    if head != pinned:
        raise cc.CemError(
            f"titanium/vanadium: checked out {head[:12]} but lock pins {pinned[:12]}")
    cc.ok(f"titanium/vanadium: {head[:12]}")


# ---------------------------------------------------------------------------
# Chromium
# ---------------------------------------------------------------------------

# Built with %-substitution, not str.format(): the JSON braces in the template
# would otherwise be parsed as format fields.
GCLIENT_TEMPLATE = '''solutions = [
  {
    "name": "src",
    "url": "%(url)s",
    "managed": False,
    "custom_deps": {},
    "custom_vars": %(custom_vars)s,
  },
]
target_os = ["android"]
'''


def write_gclient(lock: dict) -> Path:
    spec = lock["upstreams"]["chromium"]
    import json

    # gclient reads a Python dict, so the JSON booleans must become Python's.
    custom_vars = json.dumps(spec["fetch"].get("custom_vars", {}), indent=4)
    custom_vars = custom_vars.replace("true", "True").replace("false", "False")
    path = CHROMIUM_DIR / ".gclient"
    cc.write_text(path, GCLIENT_TEMPLATE % {
        "url": spec["url"],
        "custom_vars": custom_vars,
    })
    cc.ok(f"wrote {cc.rel(path)}")
    return path


def sync_chromium(full: bool) -> None:
    lock = cc.load_lock()
    spec = lock["upstreams"]["chromium"]
    CHROMIUM_DIR.mkdir(parents=True, exist_ok=True)
    write_gclient(lock)

    ensure_chromium_git_checkout(lock)

    if not full:
        cc.info(
            "chromium: git checkout staged at pinned tag. "
            "Run with --chromium-full and depot_tools on PATH to fetch DEPS."
        )
        return

    gclient = cc.which("gclient")
    if gclient is None:
        raise cc.CemError(
            "gclient not found. Clone depot_tools and add it to PATH:\n"
            "  git clone https://chromium.googlesource.com/chromium/tools/depot_tools.git <somewhere>/depot_tools\n"
            "  export PATH=<somewhere>/depot_tools:$PATH\n"
            "then rerun with --chromium-full"
        )
    cc.info("chromium: running gclient sync -D --no-history --nohooks")
    cc.run(
        [str(gclient), "sync", "-D", "--no-history", "--nohooks"],
        cwd=CHROMIUM_DIR,
        timeout=6 * 3600,
    )
    cc.info("chromium: running gclient runhooks")
    cc.run([str(gclient), "runhooks"], cwd=CHROMIUM_DIR, timeout=3600)


def ensure_chromium_git_checkout(lock: dict) -> None:
    """Stage a minimal git checkout of Chromium at the pinned tag.

    We fetch a shallow tag clone into upstream/chromium/src. A full DEPS sync
    (gclient) is deliberately separate so this works on constrained hosts.
    """
    spec = lock["upstreams"]["chromium"]
    pinned = spec["commit"]
    tag = spec["tag"]
    if (CHROMIUM_SRC / ".git").exists():
        head = cc.git_head(CHROMIUM_SRC)
        if head == pinned:
            # Repair a tree whose tag ref is missing (e.g. staged by an older
            # version of this script) so verification stays offline-capable.
            if tag not in cc.git_output(["tag", "-l", tag], cwd=CHROMIUM_SRC).split():
                cc.git(["tag", tag, pinned], cwd=CHROMIUM_SRC, check=False)
            cc.ok(f"chromium: already at pinned {pinned[:12]}")
            return
        cc.warn(f"chromium: HEAD {head[:12]} != pin {pinned[:12]}; fetching tag")
    else:
        CHROMIUM_SRC.mkdir(parents=True, exist_ok=True)
        cc.git(["init", "-q"], cwd=CHROMIUM_SRC)
        cc.git(["remote", "add", "origin", spec["url"]], cwd=CHROMIUM_SRC, check=False)

    proc = cc.git(
        ["fetch", "--depth=1", "origin", f"refs/tags/{tag}"],
        cwd=CHROMIUM_SRC, check=False, timeout=3600,
    )
    if proc.returncode != 0:
        raise cc.CemError(
            f"chromium: failed to fetch tag {tag}: {(proc.stderr or '')[-1000:]}"
        )
    cc.git(["checkout", "-q", "--detach", "FETCH_HEAD"], cwd=CHROMIUM_SRC)
    head = cc.git_head(CHROMIUM_SRC)
    if head != pinned:
        raise cc.CemError(f"chromium: tag {tag} resolved to {head[:12]}, pin={pinned[:12]}")
    # A shallow fetch writes FETCH_HEAD but creates no local tag ref. Create it
    # so the checkout is self-describing offline and verify_upstream can assert
    # tag->commit identity without touching the network.
    local_tags = cc.git_output(["tag", "-l", tag], cwd=CHROMIUM_SRC).split()
    if tag not in local_tags:
        cc.git(["tag", tag, pinned], cwd=CHROMIUM_SRC, check=False)
    cc.ok(f"chromium: {head[:12]} ({tag})")


# ---------------------------------------------------------------------------
# Patch series staging into the Chromium tree
# ---------------------------------------------------------------------------


def stage_patch_repos() -> None:
    """Copy vendored patch files from upstream repos into patches/vendor/.

    Only files listed in each repo's series are copied, preserving order in a
    manifest so that apply_patches.py never guesses.
    """
    series = cc.PATCHES_DIR / "vendor" / "thorium" / "series.txt"
    src_root = cc.UPSTREAM_DIR / "thorium"
    dst_root = cc.PATCHES_DIR / "vendor" / "thorium"

    if not series.exists():
        cc.warn("thorium series.txt absent; skipping staging")
        return
    entries = cc.parse_series(series)
    copied = 0
    missing = []
    for entry in entries:
        relp = entry["patch"]
        if not relp.startswith("other/"):
            continue  # only the root-tree patches are relevant to CEM
        src = src_root / relp
        dst = dst_root / Path(relp).name
        if not src.exists():
            missing.append(relp)
            continue
        if not dst.exists() or cc.sha256_file(src) != cc.sha256_file(dst):
            dst.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(src, dst)
            copied += 1
    cc.ok(f"thorium patches staged: {copied} updated, {len(missing)} missing")
    if missing:
        for m in missing[:10]:
            cc.warn(f"  missing: {m}")


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Sync CEM upstream sources to pinned commits")
    parser.add_argument("--all", action="store_true", help="sync all small repos + stage chromium")
    parser.add_argument("--repo", choices=[*SMALL_REPOS, "chromium"], help="sync one repo")
    parser.add_argument("--status", action="store_true", help="show pin status")
    parser.add_argument("--chromium-full", action="store_true",
                        help="run full gclient sync for Chromium (needs depot_tools)")
    parser.add_argument("--stage-patches", action="store_true",
                        help="copy vendored Thorium patches into patches/vendor")
    args = parser.parse_args(argv)

    if args.status:
        return status()

    try:
        # --stage-patches alone must not trigger a Chromium checkout: staging
        # reads only upstream/thorium, and pulling a multi-gigabyte object
        # store as a side effect would be surprising and slow.
        if args.repo:
            if args.repo == "chromium":
                sync_chromium(args.chromium_full)
            else:
                sync_small(args.repo)
                if args.repo == "titanium":
                    sync_titanium_submodule()
        elif args.all or args.chromium_full:
            for name in SMALL_REPOS:
                sync_small(name)
            sync_titanium_submodule()
            sync_chromium(args.chromium_full)

        if args.stage_patches:
            # Thorium must be present for staging; fetch just that repo.
            thorium_dir = cc.UPSTREAM_DIR / "thorium"
            if not (thorium_dir / ".git").exists():
                sync_small("thorium")
            stage_patch_repos()

        if not (args.all or args.repo or args.status or args.chromium_full
                or args.stage_patches):
            parser.print_help()
            return 2
    except cc.CemError as exc:
        cc.error(str(exc))
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
