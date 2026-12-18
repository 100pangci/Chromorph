# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Shared helpers for the CEM toolchain.

Every CEM tool imports from this module. It intentionally has no third-party
dependencies so that it runs on a bare Windows/Linux Python 3.11 install.

Design rules:
  * All paths are resolved from the repository root unless stated otherwise.
  * JSON is the only serialization format (no PyYAML dependency).
  * Java subprocesses must go through tools.build.jrun (memory safety rule).
"""

from __future__ import annotations

import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import time
from pathlib import Path
from typing import Any, Iterable, Mapping, Sequence

REPO_ROOT = Path(__file__).resolve().parents[2]
UPSTREAM_DIR = REPO_ROOT / "upstream"
PATCHES_DIR = REPO_ROOT / "patches"
ARTIFACTS_DIR = REPO_ROOT / "artifacts"
BUILDS_DIR = REPO_ROOT / "builds"
DOCS_DIR = REPO_ROOT / "docs"
LOCK_PATH = REPO_ROOT / "upstream.lock"

# ---------------------------------------------------------------------------
# Logging
# ---------------------------------------------------------------------------

_COLOR = {
    "debug": "\033[90m",
    "info": "\033[36m",
    "ok": "\033[32m",
    "warn": "\033[33m",
    "error": "\033[31m",
    "reset": "\033[0m",
}


def _supports_color() -> bool:
    if os.environ.get("NO_COLOR"):
        return False
    if not sys.stdout.isatty():
        return False
    if os.name == "nt":
        # Modern Windows terminals support ANSI; enable it defensively.
        try:
            import ctypes

            kernel32 = ctypes.windll.kernel32
            kernel32.SetConsoleMode(kernel32.GetStdHandle(-11), 7)
        except Exception:
            return False
    return True


_USE_COLOR = _supports_color()


def log(level: str, msg: str) -> None:
    tag = f"[{level.upper()}]"
    if _USE_COLOR:
        sys.stdout.write(f"{_COLOR.get(level, '')}{tag} {msg}{_COLOR['reset']}\n")
    else:
        sys.stdout.write(f"{tag} {msg}\n")
    sys.stdout.flush()


def info(msg: str) -> None:
    log("info", msg)


def ok(msg: str) -> None:
    log("ok", msg)


def warn(msg: str) -> None:
    log("warn", msg)


def error(msg: str) -> None:
    log("error", msg)


class CemError(RuntimeError):
    """Fatal, user-actionable error."""


# ---------------------------------------------------------------------------
# JSON helpers
# ---------------------------------------------------------------------------


def load_json(path: Path) -> Any:
    with open(path, "r", encoding="utf-8") as fh:
        return json.load(fh)


def save_json(path: Path, data: Any, *, sort_keys: bool = False) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(path.suffix + ".tmp")
    with open(tmp, "w", encoding="utf-8", newline="\n") as fh:
        json.dump(data, fh, indent=2, ensure_ascii=False, sort_keys=sort_keys)
        fh.write("\n")
    os.replace(tmp, path)


def load_lock() -> dict:
    if not LOCK_PATH.exists():
        raise CemError(f"upstream.lock missing at {LOCK_PATH}")
    return load_json(LOCK_PATH)


# ---------------------------------------------------------------------------
# Hashing
# ---------------------------------------------------------------------------


def sha256_file(path: Path, chunk: int = 1 << 20) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        while True:
            block = fh.read(chunk)
            if not block:
                break
            h.update(block)
    return h.hexdigest()


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_tree(root: Path, *, skip_dirs: Iterable[str] = (".git",)) -> str:
    """Deterministic hash of a directory tree (relative paths + file hashes)."""
    h = hashlib.sha256()
    skip = set(skip_dirs)
    for path in sorted(root.rglob("*")):
        rel = path.relative_to(root)
        if any(part in skip for part in rel.parts):
            continue
        if path.is_dir():
            continue
        h.update(str(rel).replace("\\", "/").encode("utf-8"))
        h.update(b"\0")
        h.update(sha256_file(path).encode("ascii"))
        h.update(b"\n")
    return h.hexdigest()


# ---------------------------------------------------------------------------
# Subprocess helpers (non-Java)
# ---------------------------------------------------------------------------


def run(
    cmd: Sequence[str],
    *,
    cwd: Path | str | None = None,
    env: Mapping[str, str] | None = None,
    timeout: float | None = None,
    check: bool = True,
    capture: bool = True,
    quiet: bool = False,
) -> subprocess.CompletedProcess:
    """Run a non-Java command, streaming-aware, with a clear error message."""
    merged_env = os.environ.copy()
    if env:
        merged_env.update(env)
    if not quiet:
        info("run: " + " ".join(str(c) for c in cmd))
    try:
        proc = subprocess.run(
            [str(c) for c in cmd],
            cwd=str(cwd) if cwd else None,
            env=merged_env,
            timeout=timeout,
            capture_output=capture,
            text=True,
            errors="replace",
            shell=False,
        )
    except FileNotFoundError as exc:
        raise CemError(f"command not found: {cmd[0]}") from exc
    except subprocess.TimeoutExpired as exc:
        raise CemError(f"command timed out after {timeout}s: {cmd[0]}") from exc
    if check and proc.returncode != 0:
        out = (proc.stdout or "")[-4000:]
        err = (proc.stderr or "")[-4000:]
        raise CemError(
            f"command failed rc={proc.returncode}: {' '.join(str(c) for c in cmd)}\n"
            f"--- stdout ---\n{out}\n--- stderr ---\n{err}"
        )
    return proc


def which(name: str, extra_dirs: Sequence[Path] = ()) -> Path | None:
    found = shutil.which(name)
    if found:
        return Path(found)
    exe = name + (".exe" if os.name == "nt" else "")
    for d in extra_dirs:
        candidate = Path(d) / exe
        if candidate.exists():
            return candidate
    return None


# ---------------------------------------------------------------------------
# Git helpers
# ---------------------------------------------------------------------------


def git(args: Sequence[str], *, cwd: Path | str | None = None, check: bool = True,
        timeout: float | None = None) -> subprocess.CompletedProcess:
    return run(["git", *args], cwd=cwd, check=check, timeout=timeout)


def git_output(args: Sequence[str], *, cwd: Path | str | None = None) -> str:
    return git(args, cwd=cwd).stdout.strip()


def git_head(repo: Path) -> str:
    return git_output(["rev-parse", "HEAD"], cwd=repo)


def git_ref_exists(repo: Path, ref: str) -> bool:
    proc = git(["rev-parse", "--verify", "--quiet", ref], cwd=repo, check=False)
    return proc.returncode == 0


def git_is_dirty(repo: Path) -> bool:
    out = git_output(["status", "--porcelain"], cwd=repo)
    return bool(out.strip())


def git_remote_tag_commit(url: str, tag: str, timeout: float = 120) -> str | None:
    """Resolve a remote tag to a commit SHA without cloning (ls-remote peeled)."""
    proc = run(
        ["git", "ls-remote", url, f"refs/tags/{tag}", f"refs/tags/{tag}^{{}}"],
        check=False,
        timeout=timeout,
    )
    if proc.returncode != 0:
        return None
    lines = [ln.split() for ln in proc.stdout.splitlines() if ln.strip()]
    if not lines:
        return None
    peeled = [sha for sha, ref in lines if ref.endswith("^{}")]
    return peeled[0] if peeled else lines[0][0]


# ---------------------------------------------------------------------------
# Toolchain discovery
# ---------------------------------------------------------------------------


def lock_toolchain() -> dict:
    return load_lock().get("toolchain", {})


def android_sdk_root() -> Path:
    env = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
    if env and Path(env).exists():
        return Path(env)
    locked = lock_toolchain().get("android_sdk", {}).get("home")
    if locked and Path(locked).exists():
        return Path(locked)
    raise CemError(
        "Android SDK not found (set ANDROID_SDK_ROOT, or add "
        "toolchain.android_sdk.home to upstream.lock)")


def android_build_tools() -> Path:
    sdk = android_sdk_root()
    locked = lock_toolchain().get("android_sdk", {}).get("build_tools")
    candidates = []
    if locked:
        candidates.append(sdk / "build-tools" / locked)
    bt = sdk / "build-tools"
    if bt.exists():
        candidates.extend(sorted((p for p in bt.iterdir() if p.is_dir()), reverse=True))
    for c in candidates:
        if c.exists():
            return c
    raise CemError(f"no build-tools found under {bt}")


def android_platform_jar() -> Path:
    sdk = android_sdk_root()
    locked = lock_toolchain().get("android_sdk", {}).get("platform")
    candidates = []
    if locked:
        candidates.append(sdk / "platforms" / locked / "android.jar")
    platforms = sdk / "platforms"
    if platforms.exists():
        for p in sorted(platforms.iterdir(), reverse=True):
            candidates.append(p / "android.jar")
    for c in candidates:
        if c.exists():
            return c
    raise CemError("android.jar not found; install a platform via sdkmanager")


def android_ndk_root() -> Path:
    sdk = android_sdk_root()
    locked = lock_toolchain().get("android_ndk", {}).get("home")
    if locked and Path(locked).exists():
        return Path(locked)
    ndk = sdk / "ndk"
    pinned = lock_toolchain().get("android_ndk", {}).get("version")
    if pinned and (ndk / pinned).is_dir():
        return ndk / pinned
    if ndk.exists():
        dirs = sorted((p for p in ndk.iterdir() if p.is_dir()), reverse=True)
        if dirs:
            return dirs[0]
    raise CemError("Android NDK not found; install via sdkmanager or set a pin")


def java_home() -> Path:
    env = os.environ.get("JAVA_HOME")
    if env and (Path(env) / "bin" / "javac.exe").exists():
        return Path(env)
    if env and (Path(env) / "bin" / "javac").exists():
        return Path(env)
    locked = lock_toolchain().get("jdk", {}).get("home")
    if locked and Path(locked).exists():
        return Path(locked)
    # A JDK on PATH is a valid toolchain even when JAVA_HOME is unset. Deriving
    # the home from the javac that would actually run keeps the fallback honest:
    # it never invents a different compiler than the shell would use.
    import shutil

    javac = shutil.which("javac")
    if javac:
        home = Path(os.path.realpath(javac)).parent.parent
        if (home / "bin" / "javac").exists():
            return home
    raise CemError("JDK not found (set JAVA_HOME, put javac on PATH, or pin "
                   "toolchain.jdk.home)")


def java_tool(name: str) -> Path:
    home = java_home()
    exe = home / "bin" / (name + (".exe" if os.name == "nt" else ""))
    if not exe.exists():
        raise CemError(f"{name} not found in {home}")
    return exe


# ---------------------------------------------------------------------------
# Platform helpers
# ---------------------------------------------------------------------------


def host_is_windows() -> bool:
    return os.name == "nt"


def host_tag() -> str:
    if host_is_windows():
        return "windows-x86_64"
    import platform

    return f"{platform.system().lower()}-{platform.machine().lower()}"


def machine_arch() -> str:
    import platform

    m = platform.machine().lower()
    if m in ("amd64", "x86_64"):
        return "x86_64"
    if m in ("arm64", "aarch64"):
        return "arm64"
    return m


def timestamp() -> str:
    return time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())


# ---------------------------------------------------------------------------
# Patch series parsing
# ---------------------------------------------------------------------------

_SERIES_LINE = re.compile(
    r"^\s*(?:\[(?P<cond>[^\]]+)\]\s*)?(?:(?P<root>[A-Za-z0-9_./-]+):\s*)?(?P<patch>\S+\.patch)\s*$"
)


def parse_series(path: Path) -> list[dict]:
    """Parse a patch series file into ordered entries.

    Supported line syntaxes (mirrors Thorium's series format):
        other/foo.patch
        path/to/root: other/foo.patch
        [condition] path/to/root: other/foo.patch
    Comments (#) and blank lines are skipped.
    """
    entries: list[dict] = []
    for lineno, raw in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        m = _SERIES_LINE.match(line)
        if not m:
            raise CemError(f"{path}:{lineno}: cannot parse series line: {raw!r}")
        entries.append(
            {
                "index": len(entries),
                "patch": m.group("patch"),
                "root": m.group("root") or "",
                "condition": m.group("cond") or "",
                "source_line": lineno,
            }
        )
    return entries


def patch_condition_enabled(condition: str, flags: Mapping[str, bool]) -> bool:
    """Evaluate a simple series condition.

    Conditions are comma-separated names; a name prefixed with '!' negates.
    Unknown conditions default to disabled and are reported by callers.
    """
    if not condition:
        return True
    for term in condition.split(","):
        term = term.strip()
        if not term:
            continue
        negate = term.startswith("!")
        name = term[1:] if negate else term
        value = bool(flags.get(name, False))
        if negate:
            value = not value
        if not value:
            return False
    return True


# ---------------------------------------------------------------------------
# Text/format helpers
# ---------------------------------------------------------------------------


def human_size(num: int) -> str:
    for unit in ("B", "KiB", "MiB", "GiB", "TiB"):
        if abs(num) < 1024.0:
            return f"{num:3.1f}{unit}"
        num /= 1024.0  # type: ignore[assignment]
    return f"{num:.1f}PiB"


def write_text(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with open(path, "w", encoding="utf-8", newline="\n") as fh:
        fh.write(text)


def rel(path: Path) -> str:
    try:
        return str(path.relative_to(REPO_ROOT)).replace("\\", "/")
    except ValueError:
        return str(path).replace("\\", "/")
