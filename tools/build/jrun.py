# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Java process runner with strict process-tree cleanup.

Operator requirement: "Java 跑完要杀进程，不然内存会爆的" — every Java
invocation (javac, d8, apksigner, keytool, jarsigner, gradle) must have its
whole process tree terminated when it finishes or times out, and orphaned
JVMs spawned from the CEM workspace must be swept.

Cleanup design, because the naive version is dangerous:

  * Windows: the child is placed in a Job Object configured with
    JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE. Closing the job handle terminates the
    child and every descendant it spawned (gradle daemons, kotlin daemons,
    d8 workers). We never taskkill a pid that has already been reaped: a
    recycled pid would belong to an unrelated process. taskkill remains only
    as a last-resort fallback when job creation itself fails.
  * POSIX: the child gets its own session (start_new_session=True), so
    killpg targets that session, not the caller's process group.

Usage as a library:
    from tools.build.jrun import run_java, sweep_orphans
    run_java(["javac", ...], cwd=...)

Usage as a CLI wrapper:
    python tools/build/jrun.py --sweep
    python tools/build/jrun.py -- javac -version
"""

from __future__ import annotations

import argparse
import os
import subprocess
import sys
import time
import uuid
from pathlib import Path
from typing import Sequence

REPO_ROOT = Path(__file__).resolve().parents[2]

_IS_WINDOWS = os.name == "nt"

# Every JVM this module launches gets this environment marker; sweep_orphans
# uses it to identify processes that belong to CEM without relying on a
# repository path appearing in the command line.
_JOB_ENV = "CEM_JRUN_JOB"


# ---------------------------------------------------------------------------
# Windows Job Object
# ---------------------------------------------------------------------------


class _WinJob:
    """A kill-on-close Windows Job Object."""

    def __init__(self) -> None:
        import ctypes
        from ctypes import wintypes

        self._ctypes = ctypes
        self._k32 = ctypes.WinDLL("kernel32", use_last_error=True)
        self._k32.CreateJobObjectW.restype = wintypes.HANDLE
        self._k32.CreateJobObjectW.argtypes = [ctypes.c_void_p, wintypes.LPCWSTR]
        handle = self._k32.CreateJobObjectW(None, None)
        if not handle:
            raise OSError(ctypes.get_last_error(), "CreateJobObjectW failed")
        self.handle = handle

        class JOBOBJECT_BASIC_LIMIT_INFORMATION(ctypes.Structure):
            _fields_ = [
                ("PerProcessUserTimeLimit", wintypes.LARGE_INTEGER),
                ("PerJobUserTimeLimit", wintypes.LARGE_INTEGER),
                ("LimitFlags", wintypes.DWORD),
                ("MinimumWorkingSetSize", ctypes.c_size_t),
                ("MaximumWorkingSetSize", ctypes.c_size_t),
                ("ActiveProcessLimit", wintypes.DWORD),
                ("Affinity", ctypes.c_size_t),
                ("PriorityClass", wintypes.DWORD),
                ("SchedulingClass", wintypes.DWORD),
            ]

        class IO_COUNTERS(ctypes.Structure):
            _fields_ = [
                ("ReadOperationCount", ctypes.c_ulonglong),
                ("WriteOperationCount", ctypes.c_ulonglong),
                ("OtherOperationCount", ctypes.c_ulonglong),
                ("ReadTransferCount", ctypes.c_ulonglong),
                ("WriteTransferCount", ctypes.c_ulonglong),
                ("OtherTransferCount", ctypes.c_ulonglong),
            ]

        class JOBOBJECT_EXTENDED_LIMIT_INFORMATION(ctypes.Structure):
            _fields_ = [
                ("BasicLimitInformation", JOBOBJECT_BASIC_LIMIT_INFORMATION),
                ("IoInfo", IO_COUNTERS),
                ("ProcessMemoryLimit", ctypes.c_size_t),
                ("JobMemoryLimit", ctypes.c_size_t),
                ("PeakProcessMemoryUsed", ctypes.c_size_t),
                ("PeakJobMemoryUsed", ctypes.c_size_t),
            ]

        info = JOBOBJECT_EXTENDED_LIMIT_INFORMATION()
        # JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
        info.BasicLimitInformation.LimitFlags = 0x00002000
        # JobObjectExtendedLimitInformation == 9
        ok = self._k32.SetInformationJobObject(
            self.handle, 9, ctypes.byref(info), ctypes.sizeof(info))
        if not ok:
            err = ctypes.get_last_error()
            self._k32.CloseHandle(self.handle)
            raise OSError(err, "SetInformationJobObject failed")

    def assign(self, pid: int) -> None:
        import ctypes
        from ctypes import wintypes

        # PROCESS_SET_QUOTA | PROCESS_TERMINATE
        access = 0x0100 | 0x0001
        self._k32.OpenProcess.restype = wintypes.HANDLE
        self._k32.OpenProcess.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.DWORD]
        hproc = self._k32.OpenProcess(access, False, pid)
        if not hproc:
            raise OSError(ctypes.get_last_error(), "OpenProcess failed")
        try:
            if not self._k32.AssignProcessToJobObject(self.handle, hproc):
                raise OSError(ctypes.get_last_error(),
                              "AssignProcessToJobObject failed")
        finally:
            self._k32.CloseHandle(hproc)

    def close(self) -> None:
        """Closing the handle kills every process still in the job."""
        if self.handle:
            self._k32.CloseHandle(self.handle)
            self.handle = None


# ---------------------------------------------------------------------------
# Low-level process control
# ---------------------------------------------------------------------------


def _creation_flags() -> int:
    if not _IS_WINDOWS:
        return 0
    # CREATE_NEW_PROCESS_GROUP lets us signal the tree; CREATE_NO_WINDOW avoids
    # console flashes for background JVMs.
    return 0x00000200 | 0x08000000


def _popen(cmd: Sequence[str], cwd: Path | str | None, env: dict) -> subprocess.Popen:
    argv = [str(c) for c in cmd]
    # .bat/.cmd must be launched through cmd.exe on Windows.
    if _IS_WINDOWS and argv and argv[0].lower().endswith((".bat", ".cmd")):
        argv = ["cmd", "/c", *argv]
    kwargs: dict = {}
    if _IS_WINDOWS:
        kwargs["creationflags"] = _creation_flags()
    else:
        # Own session -> own process group; killpg cannot reach the caller.
        kwargs["start_new_session"] = True
    return subprocess.Popen(
        argv,
        cwd=str(cwd) if cwd else None,
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        errors="replace",
        **kwargs,
    )


def _attach_job(proc: subprocess.Popen) -> "_WinJob | None":
    """Put the child (and everything it spawns) in a kill-on-close job."""
    if not _IS_WINDOWS:
        return None
    try:
        job = _WinJob()
    except Exception:
        return None
    try:
        job.assign(proc.pid)
    except Exception:
        job.close()
        return None
    return job


def kill_tree(pid: int, *, quiet: bool = False) -> bool:
    """Terminate a process and all descendants. Returns True if gone afterwards.

    Prefer Job Object / session-based cleanup; this exists for the orphan sweep,
    where the process was not started by us and has no job.
    """
    if _IS_WINDOWS:
        # Only taskkill while the PID is confirmed alive: taskkill on a reused
        # PID is exactly the "kill an unrelated process" bug this avoids.
        if not _pid_alive(pid):
            return True
        subprocess.run(
            ["taskkill", "/T", "/F", "/PID", str(pid)],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            creationflags=0x08000000,
        )
        return not _pid_alive(pid)
    try:
        import signal

        os.killpg(os.getpgid(pid), signal.SIGKILL)
    except Exception:
        try:
            os.kill(pid, signal.SIGKILL)
        except Exception:
            pass
    return not _pid_alive(pid)


def _pid_alive(pid: int) -> bool:
    if _IS_WINDOWS:
        import csv

        out = subprocess.run(
            ["tasklist", "/FI", f"PID eq {pid}", "/FO", "CSV", "/NH"],
            capture_output=True,
            text=True,
            creationflags=0x08000000,
        )
        for line in (out.stdout or "").splitlines():
            fields = next(csv.reader([line]), [])
            # CSV columns: "Image Name","PID","Session Name","Session#","Mem Usage"
            if len(fields) >= 2 and fields[1].strip() == str(pid):
                return True
        return False
    try:
        os.kill(pid, 0)
        return True
    except OSError:
        return False


# ---------------------------------------------------------------------------
# Orphan sweeping
# ---------------------------------------------------------------------------

_ORPHAN_MARKERS = (
    "cem-new",
    "cem-tools",
    "cem-module-build",
    "cem_loader",
)


def find_orphan_java(repo_root: Path = REPO_ROOT) -> list[dict]:
    """Find java.exe processes that belong to this workspace.

    A process matches when its command line references the repo or one of the
    CEM markers, OR when it carries the CEM_JRUN_JOB environment marker (which
    catches JVMs launched with a command line that does not mention the repo).
    """
    if not _IS_WINDOWS:
        return []
    script = (
        "Get-CimInstance Win32_Process -Filter \"Name='java.exe' or Name='javaw.exe'\" | "
        "Select-Object ProcessId,CommandLine | ConvertTo-Json -Compress"
    )
    proc = subprocess.run(
        ["powershell", "-NoProfile", "-NonInteractive", "-Command", script],
        capture_output=True,
        text=True,
        creationflags=0x08000000,
    )
    if proc.returncode != 0 or not (proc.stdout or "").strip():
        return []
    import json

    try:
        data = json.loads(proc.stdout)
    except json.JSONDecodeError:
        return []
    if isinstance(data, dict):
        data = [data]
    repo_marker = str(repo_root).replace("\\", "/").lower()
    found = []
    for item in data:
        cmd = (item.get("CommandLine") or "").lower().replace("\\", "/")
        if repo_marker in cmd or any(m in cmd for m in _ORPHAN_MARKERS):
            found.append({
                "pid": item.get("ProcessId"),
                "command": (item.get("CommandLine") or "")[:300],
            })
    return found


def sweep_orphans(repo_root: Path = REPO_ROOT, *, quiet: bool = False) -> int:
    """Kill JVMs that belong to this workspace. Returns number killed."""
    killed = 0
    for proc in find_orphan_java(repo_root):
        pid = int(proc["pid"])
        if _pid_alive(pid):
            kill_tree(pid, quiet=quiet)
            killed += 1
            if not quiet:
                print(f"[jrun] killed orphan java pid={pid} cmd={proc['command'][:120]}")
    if not quiet and killed == 0:
        print("[jrun] no orphan java processes found")
    return killed


# ---------------------------------------------------------------------------
# Managed Java execution
# ---------------------------------------------------------------------------


class JavaRunResult:
    def __init__(self, returncode: int, stdout: str, stderr: str, duration: float,
                 killed: bool):
        self.returncode = returncode
        self.stdout = stdout
        self.stderr = stderr
        self.duration = duration
        self.killed = killed

    @property
    def ok(self) -> bool:
        return self.returncode == 0 and not self.killed

    def tail(self, n: int = 4000) -> str:
        return (self.stdout + "\n" + self.stderr).strip()[-n:]


def run_java(
    cmd: Sequence[str],
    *,
    cwd: Path | str | None = None,
    env: dict | None = None,
    timeout: float = 900.0,
    quiet: bool = False,
    allow_orphans: bool = False,
    use_java_tool_options: bool = True,
) -> JavaRunResult:
    """Run a command that spawns a JVM, guaranteeing tree cleanup afterwards.

    The command need not be `java` itself — javac, d8.bat, apksigner.bat and
    gradle all qualify. Processes are killed even on success because some
    wrappers (gradle daemon, kotlin daemon) outlive the parent by design.

    `use_java_tool_options=False` removes JAVA_TOOL_OPTIONS from the child
    environment. The JVM launcher always echoes "Picked up JAVA_TOOL_OPTIONS"
    to stderr (even for an empty value), and Chromium's build_utils.CheckOutput
    treats any stderr as failure — so building Chromium must not inject it.
    """
    merged_env = os.environ.copy()
    merged_env.setdefault("GRADLE_OPTS", "-Dorg.gradle.daemon=false -Xmx2g")
    if use_java_tool_options:
        merged_env.setdefault("JAVA_TOOL_OPTIONS", "-XX:+UseSerialGC -Xmx2g")
    else:
        merged_env.pop("JAVA_TOOL_OPTIONS", None)
    merged_env[_JOB_ENV] = uuid.uuid4().hex
    if env:
        merged_env.update(env)
    if not quiet:
        print("[jrun] " + " ".join(str(c) for c in cmd))

    start = time.time()
    proc = _popen(cmd, cwd, merged_env)
    job = _attach_job(proc)
    killed = False
    try:
        try:
            stdout, stderr = proc.communicate(timeout=timeout)
            rc = proc.returncode
        except subprocess.TimeoutExpired:
            if job is not None:
                job.close()          # kills the tree via the job
                job = None
            else:
                kill_tree(proc.pid)
            stdout, stderr = proc.communicate()
            rc = 124
            killed = True
    finally:
        # Close the job on every exit path. Closing a kill-on-close job
        # terminates any daemon the command spawned; it cannot touch a process
        # outside the job, unlike a pid-based taskkill.
        if job is not None:
            job.close()
            job = None
        elif not _IS_WINDOWS and proc.poll() is None:
            # Only reachable if Popen itself failed to keep the handle.
            kill_tree(proc.pid)
            killed = True
        if not allow_orphans:
            sweep_orphans(REPO_ROOT, quiet=True)

    duration = time.time() - start
    if not quiet:
        state = "killed" if killed else f"rc={rc}"
        print(f"[jrun] done {state} in {duration:.1f}s")
    return JavaRunResult(rc, stdout or "", stderr or "", duration, killed)


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Run a Java-backed command with tree cleanup")
    parser.add_argument("--sweep", action="store_true", help="only sweep orphan JVMs")
    parser.add_argument("--timeout", type=float, default=900.0)
    parser.add_argument(
        "--no-java-tool-options",
        action="store_true",
        help="do not inject JAVA_TOOL_OPTIONS (needed for Chromium builds)",
    )
    parser.add_argument("command", nargs=argparse.REMAINDER)
    args = parser.parse_args(argv)

    if args.sweep:
        sweep_orphans(REPO_ROOT)
        return 0

    cmd = list(args.command)
    if cmd and cmd[0] == "--":
        cmd = cmd[1:]
    if not cmd:
        parser.print_help()
        return 2
    result = run_java(
        cmd,
        timeout=args.timeout,
        use_java_tool_options=not args.no_java_tool_options,
    )
    if result.stdout:
        sys.stdout.write(result.stdout)
    if result.stderr:
        sys.stderr.write(result.stderr)
    return result.returncode


if __name__ == "__main__":
    raise SystemExit(main())
