# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Prebuilt upstream artifact management.

The engine work does not start with a local Chromium build. It starts with
published builds of the same Chromium milestone, treated as measured facts:

  * Chromium Android Desktop (`ChromePublic`) — a Chromium build with the
    desktop-Android flag family, including the extension build switches;
  * Titanium — a Chromium fork whose whole point is shipping extensions;
  * Thorium — a desktop fork with the extension patch stack pinned in
    `patches/vendor/thorium`.

Each of those carries `libchrome.so` (or `libmonochrome.so`) built from a known
source revision. Comparing those binaries against the official Chrome build of
the *same* version is the only evidence that can answer "what does the
extension build add, and in what shape" without a local Chromium build.

This module owns the on-disk layout and the lock format. It never invents a
digest: every recorded value comes from a downloaded file or a tool that read
one.

Layout (all under `artifacts/prebuilt/`, all git-ignored):

    artifacts/prebuilt/<artifact-id>/<file>
    artifacts/prebuilt/<artifact-id>/meta.json     # per-download provenance

Roots may be overridden with CEM_ARTIFACT_ROOT so a release build can mount a
read-only cache.
"""

from __future__ import annotations

import hashlib
import json
import os
import shutil
import subprocess
import sys
import time
import urllib.request
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402

LOCK_PATH = cc.REPO_ROOT / "artifacts.lock"
DEFAULT_ROOT = cc.ARTIFACTS_DIR / "prebuilt"
LOCK_VERSION = 1

# Where each artifact's files come from. `kind` decides how a file is used:
#   apk        — Android package; split into dex/ELF/PAK by the analysis tools
#   so         — a standalone ELF (native library or symbol archive)
#   symbols    — breakpad/symbol archive
#   map        — linker map / orderfile text
#   metadata   — a small JSON/text descriptor published by the upstream project
KINDS = {"apk", "so", "symbols", "map", "metadata"}

# Version match grades, strongest first. Only `exact` may serve as a
# binary-compatible engine input; `same-milestone` and weaker are analysis
# samples. See docs/ARTIFACTS.md.
MATCH_GRADES = ["exact", "same-milestone", "adjacent-milestone", "unknown"]


def artifact_root() -> Path:
    override = os.environ.get("CEM_ARTIFACT_ROOT")
    root = Path(override) if override else DEFAULT_ROOT
    return root


def artifact_dir(artifact_id: str) -> Path:
    return artifact_root() / artifact_id


def load_lock(path: Path | None = None) -> dict:
    path = path or LOCK_PATH
    if not path.exists():
        raise cc.CemError(f"{cc.rel(path)} not found")
    data = cc.load_json(path)
    if data.get("lock_version") != LOCK_VERSION:
        raise cc.CemError(
            f"{cc.rel(path)}: unsupported lock_version {data.get('lock_version')!r}")
    return data


def save_lock(data: dict, path: Path | None = None) -> None:
    path = path or LOCK_PATH
    data["generated_by"] = "tools/sync/artifacts_lock.py"
    data["generated_at"] = cc.timestamp()
    cc.write_text(path, json.dumps(data, indent=2, sort_keys=False) + "\n")


def sha256_file(path: Path, chunk: int = 1024 * 1024) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        while True:
            block = fh.read(chunk)
            if not block:
                break
            h.update(block)
    return h.hexdigest()


def meta_path(artifact_id: str) -> Path:
    return artifact_dir(artifact_id) / "meta.json"


def load_meta(artifact_id: str) -> dict:
    path = meta_path(artifact_id)
    if not path.exists():
        return {}
    return cc.load_json(path)


def save_meta(artifact_id: str, meta: dict) -> None:
    path = meta_path(artifact_id)
    path.parent.mkdir(parents=True, exist_ok=True)
    cc.write_text(path, json.dumps(meta, indent=2) + "\n")


def file_entries(artifact: dict) -> list[dict]:
    """Every file the lock says this artifact owns, with its expected digest."""
    return artifact.get("files", [])


def local_path(artifact_id: str, entry: dict) -> Path:
    """Where an artifact file lives locally.

    `local_copy` lets an artifact already on disk (a device pull, or a file
    placed by another tool) be pinned in the lock without copying it under
    artifacts/prebuilt/. The sync tool then treats it as its destination.
    """
    if entry.get("local_copy"):
        return cc.REPO_ROOT / entry["local_copy"]
    return artifact_dir(artifact_id) / entry["path"]


# ---------------------------------------------------------------------------
# Download
# ---------------------------------------------------------------------------


def _request(url: str, headers: dict | None = None):
    req = urllib.request.Request(url, headers=headers or {})
    req.add_header("User-Agent", "chromorph-artifacts/1")
    return urllib.request.urlopen(req, timeout=60)


def download(url: str, dest: Path, *, resume: bool = True,
             expected_sha256: str | None = None, log=cc.info) -> dict:
    """Download one file with resume support and digest verification.

    Returns a provenance record. Never overwrites a file whose digest already
    matches; never records a digest it did not compute.
    """
    dest.parent.mkdir(parents=True, exist_ok=True)
    part = dest.with_suffix(dest.suffix + ".part")
    if dest.exists() and expected_sha256:
        actual = sha256_file(dest)
        if actual == expected_sha256:
            log(f"cached {cc.rel(dest)} ({cc.human_size(dest.stat().st_size)})")
            return {"path": cc.rel(dest), "sha256": actual,
                    "size": dest.stat().st_size, "cached": True}
    if dest.exists() and not expected_sha256:
        actual = sha256_file(dest)
        log(f"cached {cc.rel(dest)} ({cc.human_size(dest.stat().st_size)})")
        return {"path": cc.rel(dest), "sha256": actual,
                "size": dest.stat().st_size, "cached": True}

    have = part.stat().st_size if (resume and part.exists()) else 0
    headers = {"Range": f"bytes={have}-"} if have else {}
    try:
        resp = _request(url, headers)
    except Exception:
        if have:
            have = 0
            resp = _request(url)
        else:
            raise
    status = getattr(resp, "status", 200)
    total = resp.headers.get("Content-Length")
    total = int(total) + have if total and status == 206 else (
        int(total) if total else None)
    mode = "ab" if have and status == 206 else "wb"
    if mode == "wb":
        have = 0
    done = have
    with open(part, mode) as out:
        while True:
            block = resp.read(1024 * 256)
            if not block:
                break
            out.write(block)
            done += len(block)
            if total:
                pct = done * 100 // total
                sys.stdout.write(f"\r  {cc.rel(dest)} {pct:3d}% "
                                 f"{cc.human_size(done)}/{cc.human_size(total)}")
                sys.stdout.flush()
    if total:
        sys.stdout.write("\n")
    actual = sha256_file(part)
    if expected_sha256 and actual != expected_sha256:
        part.unlink(missing_ok=True)
        raise cc.CemError(
            f"digest mismatch for {url}\n  expected {expected_sha256}\n  actual   {actual}")
    part.replace(dest)
    log(f"downloaded {cc.rel(dest)} ({cc.human_size(dest.stat().st_size)})")
    return {"path": cc.rel(dest), "sha256": actual,
            "size": dest.stat().st_size, "cached": False}


# ---------------------------------------------------------------------------
# Inspection helpers (shared by verify/compare/extract)
# ---------------------------------------------------------------------------


def apk_info(path: Path) -> dict:
    """Manifest facts from an APK, using the SDK's aapt2 (no third-party deps)."""
    aapt2 = _build_tool("aapt2")
    if aapt2 is None:
        return {"error": "aapt2 not found (set ANDROID_SDK_ROOT)"}
    proc = subprocess.run([str(aapt2), "dump", "badging", str(path)],
                          capture_output=True, text=True, encoding="utf-8",
                          errors="replace")
    if proc.returncode != 0:
        return {"error": proc.stderr.strip()[:400]}
    info: dict = {"permissions": [], "native_code": [], "locales": []}
    for line in proc.stdout.splitlines():
        if line.startswith("package:"):
            for token in line.split():
                if token.startswith("name="):
                    info["package"] = token.split("=", 1)[1].strip("'")
                elif token.startswith("versionCode="):
                    info["version_code"] = token.split("=", 1)[1].strip("'")
                elif token.startswith("versionName="):
                    info["version_name"] = token.split("=", 1)[1].strip("'")
        elif line.startswith("sdkVersion:"):
            info["min_sdk"] = line.split(":", 1)[1].strip().strip("'")
        elif line.startswith("targetSdkVersion:"):
            info["target_sdk"] = line.split(":", 1)[1].strip().strip("'")
        elif line.startswith("uses-permission:"):
            info["permissions"].append(line.split(":", 1)[1].strip().strip("'"))
        elif line.startswith("native-code:"):
            info["native_code"] = line.split(":", 1)[1].split()
        elif line.startswith("locales:"):
            info["locales"] = [x.strip("'") for x in line.split(":", 1)[1].split(",")]
    return info


def apk_zip_entries(path: Path) -> dict:
    """Summaries of the zip layout (dex, lib, assets) for a split APK."""
    out = {"dex": [], "lib": {}, "assets": 0, "total_entries": 0}
    with zipfile.ZipFile(path) as zf:
        infos = zf.infolist()
        out["total_entries"] = len(infos)
        for info in infos:
            name = info.filename
            if name.endswith(".dex") and "/" not in name:
                out["dex"].append({"name": name, "size": info.file_size})
            elif name.startswith("lib/"):
                parts = name.split("/")
                if len(parts) == 3:
                    out["lib"].setdefault(parts[1], []).append(
                        {"name": parts[2], "size": info.file_size})
            elif name.startswith("assets/"):
                out["assets"] += 1
    return out


def elf_facts(path: Path) -> dict:
    """Build ID and section/segment inventory for a native library."""
    # The path is deliberately only the file name. This function is called on
    # a copy extracted to a TemporaryDirectory, and the report files that
    # embed its result are tracked; recording the absolute path would publish
    # the machine's user name and temp directory (publish-sanitization rule).
    facts: dict = {"name": path.name, "size": path.stat().st_size}
    readelf = _ndk_tool("llvm-readelf")
    if readelf is None:
        facts["error"] = "llvm-readelf not found (set ANDROID_NDK_HOME / SDK)"
        return facts
    # llvm-readelf spells it `--headers` (the GNU binutils alias `--header`
    # is rejected by the NDK build, measured 2026-12-06).
    proc = subprocess.run([str(readelf), "--headers", "--notes", str(path)],
                          capture_output=True, text=True, encoding="utf-8",
                          errors="replace")
    if proc.returncode == 0:
        text = proc.stdout
        for line in text.splitlines():
            if "Build ID:" in line:
                facts["build_id"] = line.split("Build ID:", 1)[1].strip()
            elif line.strip().startswith("Type:"):
                facts.setdefault("elf_type", line.split(":", 1)[1].strip())
            elif line.strip().startswith("Machine:"):
                facts.setdefault("machine", line.split(":", 1)[1].strip())
    nm = _ndk_tool("llvm-nm")
    if nm is not None:
        proc = subprocess.run([str(nm), "--defined-only", "--dynamic", str(path)],
                              capture_output=True, text=True, encoding="utf-8",
                              errors="replace")
        if proc.returncode == 0:
            names = [line.split()[-1] for line in proc.stdout.splitlines()
                     if line.strip()]
            facts["dynamic_symbols"] = len(names)
            facts["java_symbols"] = sum(1 for n in names if n.startswith("Java_"))
            facts["cxx_symbols"] = sum(1 for n in names if n.startswith("_Z"))
    return facts


def _build_tool(name: str) -> Path | None:
    try:
        bt = cc.android_build_tools()
    except Exception:
        return None
    for suffix in (".exe", ".bat", ""):
        candidate = bt / (name + suffix)
        if candidate.exists():
            return candidate
    return None


def _ndk_tool(name: str) -> Path | None:
    try:
        ndk = cc.android_ndk_root()
    except Exception:
        return None
    for prebuilt in ("windows-x86_64", "linux-x86_64", "darwin-x86_64"):
        root = ndk / "toolchains" / "llvm" / "prebuilt" / prebuilt / "bin"
        for suffix in (".exe", ""):
            candidate = root / (name + suffix)
            if candidate.exists():
                return candidate
    return None
