# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Discover newer published artifacts and propose lock updates.

This is the artifact-side mirror of gen_lock.py:

  1. Query each upstream project's release feed (GitHub API by default).
  2. Match releases against upstream.lock's host target: `exact` (same full
     version), `same-milestone`, `adjacent-milestone`.
  3. For a matched release, HEAD each asset URL and record size/ETag. The
     asset digest is *not* known before download, so an update is proposed
     as a candidate with sha256=null; `--fetch` downloads it, computes the
     digest, and promotes the candidate into artifacts.lock.
  4. Never silently replaces an existing artifact: existing entries move to
     "previous" for rollback.

    python tools/sync/update_artifacts.py --dry-run
    python tools/sync/update_artifacts.py --fetch --artifact <id>
    python tools/sync/update_artifacts.py --rollback --artifact <id>
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import artifacts_lib as al  # noqa: E402
from tools.lib import cem_common as cc  # noqa: E402

# Which upstream project feeds which artifact family. Adding a source here is
# the only code change a new release channel needs.
SOURCES = {
    "chrome-public": {
        "repo": "spotdemo4/chromium-android-desktop",
        "tag_pattern": r"^v(?P<version>\d+\.\d+\.\d+\.\d+)$",
        "asset_pattern": r"^ChromePublic_arm64\.apk$",
        "artifact_id": "chrome-public-{version}",
        "project": "Chromium Android Desktop (spotdemo4 build)",
        "upstream": "https://github.com/spotdemo4/chromium-android-desktop",
        "role": "engine-reference-build",
    },
    "titanium": {
        "repo": "jqssun/android-titanium-browser",
        "tag_pattern": r"^v(?P<version>\d+\.\d+\.\d+\.\d+)$",
        "asset_pattern": r"^(?P<version>\d+\.\d+\.\d+\.\d+)-\d+-arm64-v8a\.apk$",
        "artifact_id": "titanium-{version}",
        "project": "Titanium browser (jqssun)",
        "upstream": "https://github.com/jqssun/android-titanium-browser",
        "role": "same-version-extension-reference",
    },
}


def github_json(url: str) -> dict | list:
    req = urllib.request.Request(url)
    req.add_header("User-Agent", "chromorph-artifacts/1")
    req.add_header("Accept", "application/vnd.github+json")
    token = os.environ.get("GITHUB_TOKEN")
    if token:
        req.add_header("Authorization", f"Bearer {token}")
    with urllib.request.urlopen(req, timeout=60) as resp:
        return json.loads(resp.read().decode("utf-8"))


def list_releases(repo: str, limit: int = 30) -> list[dict]:
    data = github_json(f"https://api.github.com/repos/{repo}/releases?per_page={limit}")
    if not isinstance(data, list):
        raise cc.CemError(f"unexpected releases payload for {repo}: {data}")
    return data


def match_release(source: dict, releases: list[dict],
                  host_version: str) -> dict | None:
    """Pick the release whose version is *a* candidate for the host target."""
    import re
    best = None
    host_major = int(host_version.split(".")[0])
    for release in releases:
        tag = release.get("tag_name") or ""
        m = re.match(source["tag_pattern"], tag)
        if not m:
            continue
        version = m.group("version")
        grade = al.MATCH_GRADES[-1]
        if version == host_version:
            grade = "exact"
        elif version.split(".")[0] == str(host_major):
            grade = "same-milestone"
        elif abs(int(version.split(".")[0]) - host_major) == 1:
            grade = "adjacent-milestone"
        else:
            continue
        assets = []
        for asset in release.get("assets", []):
            if re.match(source["asset_pattern"], asset.get("name", "")):
                assets.append(asset)
        if not assets:
            continue
        candidate = {"release": release, "version": version,
                     "grade": grade, "assets": assets}
        if best is None or _grade_rank(grade) > _grade_rank(best["grade"]):
            best = candidate
    return best


def _grade_rank(grade: str) -> int:
    try:
        return len(al.MATCH_GRADES) - al.MATCH_GRADES.index(grade)
    except ValueError:
        return 0


def head_asset(url: str) -> dict:
    req = urllib.request.Request(url, method="HEAD")
    req.add_header("User-Agent", "chromorph-artifacts/1")
    with urllib.request.urlopen(req, timeout=45) as resp:
        return {"size": resp.headers.get("Content-Length"),
                "etag": resp.headers.get("ETag")}


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--source", action="append", default=[],
                    choices=sorted(SOURCES),
                    help="limit to one release channel (repeatable)")
    ap.add_argument("--dry-run", action="store_true", default=False,
                    help="only print candidates (the default unless --fetch)")
    ap.add_argument("--fetch", action="store_true",
                    help="download the candidate and promote it into the lock")
    ap.add_argument("--artifact", help="artifact id to promote (with --fetch)")
    ap.add_argument("--rollback", action="store_true",
                    help="restore the previous entry for an artifact")
    args = ap.parse_args(argv)

    lock = al.load_lock()
    host_version = cc.load_lock()["host_target"]["chrome_version"]
    sources = [s for s in SOURCES if not args.source or s in args.source]

    if args.rollback:
        if not args.artifact:
            raise cc.CemError("--rollback needs --artifact")
        spec = lock["artifacts"].get(args.artifact)
        if not spec or "previous" not in spec:
            raise cc.CemError(f"{args.artifact} has no recorded previous entry")
        lock["artifacts"][args.artifact] = spec["previous"]
        al.save_lock(lock)
        cc.ok(f"rolled back {args.artifact}")
        return 0

    candidates = []
    for key in sources:
        source = SOURCES[key]
        releases = list_releases(source["repo"])
        match = match_release(source, releases, host_version)
        if not match:
            cc.warn(f"{key}: no release matches host {host_version}")
            continue
        artifact_id = source["artifact_id"].format(version=match["version"])
        candidate = {
            "source": key,
            "artifact_id": artifact_id,
            "project": source["project"],
            "upstream": source["upstream"],
            "role": source["role"],
            "chromium_version": match["version"],
            "version_match": match["grade"],
            "release_url": match["release"].get("html_url"),
            "assets": [{"name": a["name"], "url": a["browser_download_url"],
                        "size": a.get("size"), **head_asset(a["browser_download_url"])}
                       for a in match["assets"]],
        }
        candidates.append(candidate)
        print(f"{artifact_id:<44} {match['release']['tag_name']:<24} {match['grade']}")

    if not args.fetch:
        print(json.dumps(candidates, indent=2))
        return 0

    if not args.artifact:
        raise cc.CemError("--fetch needs --artifact <id>")
    chosen = next((c for c in candidates if c["artifact_id"] == args.artifact), None)
    if not chosen:
        raise cc.CemError(f"no candidate for {args.artifact}; run --dry-run first")

    files = []
    for asset in chosen["assets"]:
        dest = al.artifact_dir(chosen["artifact_id"]) / asset["name"]
        record = al.download(asset["url"], dest, resume=True)
        files.append({
            "path": asset["name"], "kind": "apk", "url": asset["url"],
            "size": record["size"], "sha256": record["sha256"],
        })
    entry = {
        "project": chosen["project"],
        "upstream": chosen["upstream"],
        "release_url": chosen["release_url"],
        "chromium_version": chosen["chromium_version"],
        "role": chosen["role"],
        "abi": "arm64-v8a",
        "files": files,
        "previous": lock["artifacts"].get(chosen["artifact_id"]),
    }
    lock["artifacts"][chosen["artifact_id"]] = entry
    al.save_lock(lock)
    cc.ok(f"promoted {chosen['artifact_id']}; run tools/sync/verify_artifacts.py")
    return 0


if __name__ == "__main__":
    sys.exit(main())
