# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Drive the reference-runtime acceptance check on a device.

This is the harness that answers, with evidence pulled out of the browser
itself, the only question that matters for the extension runtime:

    did the shipped APK load the fixture into a real Chromium extension
    registry, and did that extension actually execute an MV3 content script,
    message its service worker, and round-trip chrome.storage?

It drives the *reference runtime APK* (chrome_public_apk built with
engine/configs/cem_reference_apk.args.gn) -- not official Chrome, whose
extension_service.cc discards --load-extension under GOOGLE_CHROME_BRANDING
and whose extension subsystem is not in the build at all.

Levels
------

Each level is a strict superset of the previous one. The run records every
check with its level; if the requested level is not achieved the exit code is
non-zero. There is no path where a lower level's evidence is printed as if it
proved a higher one.

  seeded       The bootstrap appended the feature switch, the FRE bypass and a
               --load-extension for the extracted fixture into a *resumed*
               browser window, and Chromium did not log "Extensions are
               disabled". Evidence: cr_CEM logcat lines.
  registered   chrome://extensions-internals/ -- the real ExtensionRegistry JSON
               -- contains the fixture under the id derived from its canonical
               path, ENABLED, MV3, with the storage permission, and
               chrome://version/ names a profile under the reference package's
               own private directory (not official Chrome's).
               Evidence: the browser's own registry JSON.
  running      The fixture content script executed in the page's isolated
               world, messaged the MV3 service worker, received the echo
               through the sendMessage callback, read the run id out of
               chrome.storage.local, and wrote a marker carrying a fresh
               per-navigation nonce. The service worker target exists in the
               browser's target list; its chrome.storage.local holds the same
               run id and a fresh start timestamp. Then: a second navigation
               with a different nonce, a warm launch, a cold restart with
               storage preserved, a disable/re-enable cycle, and an uninstall
               confirmed through Chromium's own consent dialog.

Every observation is made over the DevTools socket the browser itself exposes
(`adb forward` -> /json/version -> CDP), never by matching log strings. The
one place logcat is used is the seeded level, where the bootstrap line is the
only evidence that exists; that limit is stated in the report.

Fixture source
--------------

The repository fixture (loader/lsposed/src/main/assets/acceptance/fixture) is
the source of truth for the content script. The installed reference APK was
built before the messaging fix, so its extracted copy still waits for an
onMessage event that never arrives. The bootstrap re-extracts from APK assets
on every cold start, which would overwrite a device-side edit. Therefore the
running level does what a rebuilt APK will do: it copies the repository
fixture into the extracted directory through `run-as`, verifies the SHA-256
read back from the device, and reloads the extension through
chrome.developerPrivate. The report records both the pre-refresh (APK asset)
hash and the refreshed hash, so this is visible, not hidden. Once the
reference APK is rebuilt with the current assets the pre-refresh hash will
match and the refresh step becomes a no-op.

The fixture's content script was itself wrong before 2026-12-09: it waited for
the service worker's reply as a runtime.onMessage event. sendMessage's
callback *is* the reply; there is no second event. That made a perfectly
working runtime report stage=content forever. The fixture now uses the
callback, and this harness requires the resulting stage=done marker with the
run id, the extension id, the storage value, the echo and the nonce, so the
false-failure shape cannot come back unnoticed.

Usage
-----

    python tests/reference-acceptance/run_acceptance.py --level running
    python tests/reference-acceptance/run_acceptance.py --level registered
    python tests/reference-acceptance/run_acceptance.py --level seeded --skip-install

    --dry-run             print the plan and the device commands, touch nothing
    --package NAME        reference package (default org.cem.reference)
    --serial S            adb serial when more than one device is attached
    --timeout SECONDS     browser start / evidence window (default 120)
    --repeat N            extra content-script navigations in the running level
                          (default 1, so two navigations total)
    --skip-install        use the APK already installed on the device
    --use-root            write the flags file as root instead of run-as
    --no-fixture-refresh  run the installed APK's fixture as-is; the running
                          level will then report the old fixture's stage=content
                           marker instead of stage=done, which is the point
    --no-negative-tests   skip disable/re-enable and uninstall checks
    --summary-json PATH   also write a compact, committable summary

Evidence is written to artifacts/reference-acceptance/runs/<run-id>/ and is
never shared between runs: report.json, every registry snapshot as read, the
bootstrap logcat, the Chromium log tail, and the full logcat tail.

Exit codes: 0 the requested level was achieved, 1 it was not, 2 the run could
not start (no device, missing APK, package not installed).
"""

from __future__ import annotations

import argparse
import functools
import hashlib
import html as html_lib
import json
import re
import subprocess
import sys
import threading
import time
import uuid
from dataclasses import dataclass, field
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
THIS_DIR = Path(__file__).resolve().parent
for _p in (str(REPO_ROOT), str(THIS_DIR)):
    if _p not in sys.path:
        sys.path.insert(0, _p)

from tools.lib import cem_common as cc  # noqa: E402
import cdp  # noqa: E402

DEFAULT_PACKAGE = "org.cem.reference"
DEFAULT_APK = (REPO_ROOT / "builds" / "engine" / "reference-apk-arm64"
               / "apks" / "Thorium_Public_arm64.apk")
FLAGS_FILE = "cem-reference-flags.txt"
# --disable-fre is not cosmetic. On a fresh install FirstRunStatus is false,
# so AsyncInitializationActivity.onCreateInternal() hands the launch to
# FirstRunFlowSequencer, which aborts the activity and shows the FRE instead.
# The Application subclass -- and therefore the bootstrap line -- still runs,
# so a run without this switch would report Seeded while no browser profile
# ever existed and --load-extension was never consulted. That is precisely the
# false positive this acceptance run must not produce. The switch is the first
# thing checkIfFirstRunIsNecessary() tests, and it reaches the process through
# the same CommandLine the bootstrap already appends to.
FLAGS_CONTENT = ("--enable-features=EnableExtensionsAndroid\n"
                 "--disable-fre\n")
# org.chromium.base.Log prepends "cr_" to every tag, so the injected
# Log.i("CEM", ...) appears as tag "cr_CEM" in logcat. Filtering on "CEM"
# matches nothing and made a working bootstrap look like it never ran.
BOOTSTRAP_TAG = "cr_CEM"
BOOTSTRAP_SIGNATURE = "reference runtime bootstrap:"
SWITCH_COUNT_RE = r"reference runtime bootstrap: (\d+) switch"
EXTENSIONS_DISABLED_SIGNATURE = "Extensions are disabled"

LEVELS = ("seeded", "registered", "running")
FIXTURE_FILES = ("manifest.json", "background.js", "content.js")
FIXTURE_DIR = (REPO_ROOT / "loader" / "lsposed" / "src" / "main" / "assets"
               / "acceptance" / "fixture")
HTTP_ROOT = THIS_DIR / "http"
EXTENSION_SUBDIR = "files/cem/extensions/hello"
FIXTURE_NAME = "CEM Acceptance Fixture"
FIXTURE_VERSION = "1.1.0"
EVIDENCE_ROOT = REPO_ROOT / "artifacts" / "reference-acceptance" / "runs"


class EnvError(cc.CemError):
    """The run cannot start; this is not an acceptance verdict."""


# ---------------------------------------------------------------------------
# Check recording and level arithmetic
# ---------------------------------------------------------------------------


@dataclass
class Check:
    level: str
    name: str
    status: str  # pass | fail | skip
    detail: str
    required: bool = True
    evidence: dict | None = None

    def as_dict(self) -> dict:
        out = {"level": self.level, "name": self.name,
               "required": self.required, "status": self.status,
               "detail": self.detail}
        if self.evidence is not None:
            out["evidence"] = self.evidence
        return out


class Reporter:
    def __init__(self) -> None:
        self.checks: list[Check] = []

    def record(self, level: str, name: str, status: str, detail: str, *,
               required: bool = True, evidence: dict | None = None) -> Check:
        check = Check(level, name, status, detail, required, evidence)
        self.checks.append(check)
        tag = {"pass": "OK", "fail": "FAIL", "skip": "SKIP"}[status]
        print(f"[{tag}] {name}: {detail}")
        return check

    def passed(self, level: str, name: str, detail: str, *,
               required: bool = True, evidence: dict | None = None) -> Check:
        return self.record(level, name, "pass", detail, required=required,
                           evidence=evidence)

    def failed(self, level: str, name: str, detail: str, *,
               required: bool = True, evidence: dict | None = None) -> Check:
        return self.record(level, name, "fail", detail, required=required,
                           evidence=evidence)

    def skipped(self, level: str, name: str, detail: str, *,
                required: bool = True) -> Check:
        return self.record(level, name, "skip", detail, required=required)

    def check(self, level: str, name: str, ok: bool, detail_ok: str,
              detail_fail: str, *, required: bool = True,
              evidence: dict | None = None) -> Check:
        if ok:
            return self.passed(level, name, detail_ok, required=required,
                               evidence=evidence)
        return self.failed(level, name, detail_fail, required=required,
                           evidence=evidence)

    def level_achieved(self, requested: str) -> str:
        """Highest level whose every required check passed, capped at requested.

        A level with no executed checks is never "achieved": an empty set of
        checks is the vacuous-pass shape this harness exists to prevent.
        """
        achieved = "none"
        for level in LEVELS[: LEVELS.index(requested) + 1]:
            required = [c for c in self.checks
                        if c.level == level and c.required]
            if not required or any(c.status != "pass" for c in required):
                break
            achieved = level
        return achieved


def extension_id_for_path(path: str) -> str:
    """crx_file::id_util::GenerateIdForPath, reproduced.

    SHA-256 of the canonical path bytes, first 16 bytes, each nibble shifted
    into the a-p extension-id alphabet. The caller must pass the canonical
    path: /data/user/0/<pkg> is a symlink to /data/data/<pkg>, and Chromium
    hashes the real path, so the symlinked spelling produces a different id.
    """
    digest = hashlib.sha256(path.encode("utf-8")).digest()
    out = []
    for byte in digest[:16]:
        out.append(chr(ord("a") + (byte >> 4)))
        out.append(chr(ord("a") + (byte & 0x0F)))
    return "".join(out)


_MARKER_ATTR_RE = re.compile(r'data-([A-Za-z0-9_-]+)="([^"]*)"')


def parse_marker(marker_html: str) -> dict:
    """Turn the fixture's marker element into {attribute: value}.

    Attribute values are HTML-escaped by the serializer; unescape so a URL
    with \& is compared to the URL Python built.
    """
    return {key: html_lib.unescape(value)
            for key, value in _MARKER_ATTR_RE.findall(marker_html or "")}


# ---------------------------------------------------------------------------
# adb helpers
# ---------------------------------------------------------------------------


def adb(*args: str, timeout: int = 120, check: bool = True,
        serial: str | None = None) -> subprocess.CompletedProcess:
    cmd = ["adb"]
    if serial:
        cmd += ["-s", serial]
    cmd += list(args)
    proc = subprocess.run(cmd, capture_output=True, text=True,
                          errors="replace", timeout=timeout)
    if check and proc.returncode != 0:
        raise cc.CemError(f"adb {' '.join(args)} failed:\n"
                          f"{proc.stdout}{proc.stderr}")
    return proc


def adb_shell(serial: str, command: str, *, timeout: int = 120,
              check: bool = False) -> subprocess.CompletedProcess:
    """One remote shell command string, quotes preserved for the device sh.

    adb joins its argv with spaces and hands the result to /system/bin/sh.
    Passing the command as a single argument keeps embedded single quotes
    intact, which is what `run-as <pkg> sh -c '...'` needs. Measured: with the
    quotes stripped by an intervening shell, run-as executes only `sh -c pwd`
    and the rest of the line runs as the shell user -- the failure looks like
    a permission error on the app's files.
    """
    return adb("shell", command, timeout=timeout, check=check, serial=serial)


def device_serial() -> str:
    proc = adb("devices")
    serials = [ln.split("\t")[0] for ln in proc.stdout.splitlines()[1:]
               if "\tdevice" in ln]
    if not serials:
        raise EnvError("no device connected (adb devices lists none)")
    return serials[0]


def package_data_dir(package: str) -> str:
    return f"/data/data/{package}"


def package_files_dir(package: str) -> str:
    return f"/data/user/0/{package}/files"


def quote_arg(value: str) -> str:
    return "'" + value.replace("'", "'\\''") + "'"


def check_debuggable(apk: Path) -> None:
    aapt2 = cc.android_build_tools() / ("aapt2.exe" if cc.host_is_windows()
                                        else "aapt2")
    if not aapt2.exists():
        cc.warn(f"aapt2 missing at {aapt2}; cannot pre-check debuggable")
        return
    proc = subprocess.run(
        [str(aapt2), "dump", "xmltree", "--file", "AndroidManifest.xml",
         str(apk)], capture_output=True, text=True, errors="replace")
    text = proc.stdout + proc.stderr
    if "debuggable" not in text:
        raise EnvError(
            f"{cc.rel(apk)} is not android:debuggable; run-as will refuse it. "
            "The reference args set android_custom_env; re-gen with "
            "engine/configs/cem_reference_apk.args.gn and rebuild.")
    cc.ok("APK manifest marks android:debuggable")


def apk_badging(apk: Path) -> dict:
    aapt2 = cc.android_build_tools() / ("aapt2.exe" if cc.host_is_windows()
                                        else "aapt2")
    out = {"package": None, "version_name": None, "label": None}
    if not aapt2.exists():
        return out
    proc = subprocess.run([str(aapt2), "dump", "badging", str(apk)],
                          capture_output=True, text=True, errors="replace")
    text = proc.stdout
    m = re.search(r"package: name='([^']+)' versionCode='[^']*' "
                  r"versionName='([^']*)'", text)
    if m:
        out["package"] = m.group(1)
        out["version_name"] = m.group(2)
    m = re.search(r"application-label:'([^']*)'", text)
    if m:
        out["label"] = m.group(1)
    return out


def installed_apk_sha(serial: str, package: str) -> str | None:
    proc = adb_shell(serial, f"pm path {package}", check=False)
    path = None
    for line in proc.stdout.splitlines():
        if line.startswith("package:"):
            path = line[len("package:"):].strip()
            break
    if not path:
        return None
    # adb runs as the shell user; /data/app/base.apk is root-only. root is an
    # optional observation here (the acceptance claim itself does not use it).
    try:
        proc = adb_shell(serial, f"su -c 'sha256sum {path}'", timeout=20,
                         check=False)
    except subprocess.TimeoutExpired:
        return None
    token = proc.stdout.strip().split()
    if proc.returncode == 0 and token and re.fullmatch(r"[0-9a-f]{64}", token[0]):
        return token[0]
    return None


def install(serial: str, apk: Path) -> None:
    if not apk.is_file():
        raise EnvError(f"APK not found: {apk}")
    check_debuggable(apk)
    cc.info(f"installing {cc.rel(apk)} ({cc.human_size(apk.stat().st_size)})")
    proc = adb("install", "-r", str(apk), timeout=900, check=False, serial=serial)
    if proc.returncode != 0 or "Success" not in proc.stdout:
        raise EnvError(f"install failed:\n{proc.stdout}{proc.stderr}")


def write_flags(serial: str, package: str, *, use_root: bool = False) -> None:
    """Write files/cem-reference-flags.txt and read it back."""
    files_dir = package_files_dir(package)
    lines = [ln.strip() for ln in FLAGS_CONTENT.splitlines() if ln.strip()]
    if use_root:
        proc = adb_shell(
            serial,
            f"printf '%s\\n' {' '.join(quote_arg(ln) for ln in lines)} "
            f"> {files_dir}/{FLAGS_FILE}")
        verify_cmd = f"cat {files_dir}/{FLAGS_FILE}"
    else:
        real_dir = package_data_dir(package)
        proc = adb_shell(
            serial,
            f"run-as {package} sh -c 'cd {real_dir} && mkdir -p files && "
            "printf \"%s\\n\" " + " ".join(quote_arg(ln) for ln in lines)
            + f" > files/{FLAGS_FILE}'")
        verify_cmd = f"run-as {package} cat files/{FLAGS_FILE}"
    if proc.returncode != 0:
        raise EnvError(
            f"cannot write {FLAGS_FILE} for {package}. The non-root route "
            "needs a debuggable app (run-as refuses otherwise).\n"
            f"{proc.stdout}{proc.stderr}")
    verify = adb_shell(serial, verify_cmd)
    for line in lines:
        if line not in verify.stdout:
            raise EnvError(f"flags file is missing {line!r} after the write:"
                           f"\n{verify.stdout}")
    cc.ok(f"flags written via {'root' if use_root else 'run-as'} "
          f"({len(lines)} switch line(s))")


def process_running(serial: str, package: str) -> bool:
    proc = adb_shell(serial, f"pidof {package}")
    return proc.returncode == 0 and proc.stdout.strip() != ""


def resumed_activity(serial: str) -> str:
    proc = adb_shell(serial, "dumpsys activity activities | grep -E "
                     "'(top)?ResumedActivity'")
    return proc.stdout


def launch_activity(serial: str, package: str, *, force_stop: bool,
                    clear_log: bool, timeout: int) -> None:
    if force_stop:
        adb_shell(serial, f"am force-stop {package}")
    if clear_log:
        adb("logcat", "-c", serial=serial)
    start_timeout = max(20, timeout // 3)
    start_failed = True
    try:
        proc = adb(
            "shell", "am", "start", "-W", "-n",
            f"{package}/org.chromium.chrome.browser.ChromeTabbedActivity",
            "-a", "android.intent.action.VIEW", "-d", "about:blank",
            check=False, timeout=start_timeout, serial=serial)
        start_failed = proc.returncode != 0 or "Error" in proc.stdout
    except subprocess.TimeoutExpired:
        cc.warn(f"`am start -W` did not return within {start_timeout}s; "
                "falling back to the package launch intent")
    if start_failed:
        adb_shell(serial, f"monkey -p {package} -c "
                          "android.intent.category.LAUNCHER 1")
    deadline = time.time() + timeout
    saw_process = False
    last = ""
    while time.time() < deadline:
        if process_running(serial, package):
            saw_process = True
            last = resumed_activity(serial)
            if "ChromeTabbedActivity" in last:
                cc.ok(f"{package}/ChromeTabbedActivity is resumed")
                return
        time.sleep(2)
    tail = adb("logcat", "-d", "-t", "80", serial=serial).stdout
    if saw_process:
        raise cc.CemError(
            f"{package} process exists but no ChromeTabbedActivity was "
            f"resumed within {timeout}s (first-run experience or startup "
            f"crash). Last resumed activity: {last.strip()!r}\n"
            f"Last log lines:\n{tail[-2000:]}")
    raise cc.CemError(
        f"{package} did not reach a running process within {timeout}s; the "
        f"build likely crashed at startup. Last log lines:\n{tail[-2000:]}")


def start_browser(serial: str, package: str, *, timeout: int = 90) -> None:
    """Cold start: force-stop first, so the bootstrap line is fresh."""
    launch_activity(serial, package, force_stop=True, clear_log=True,
                    timeout=timeout)


def read_evidence(serial: str, timeout: int) -> str:
    deadline = time.time() + timeout
    last = ""
    while time.time() < deadline:
        last = adb("logcat", "-d", "-s", BOOTSTRAP_TAG, serial=serial).stdout
        if BOOTSTRAP_SIGNATURE in last:
            return last
        time.sleep(2)
    return last


# ---------------------------------------------------------------------------
# Device-side fixture refresh
# ---------------------------------------------------------------------------


def fixture_local_hashes() -> dict[str, str]:
    return {name: cc.sha256_file(FIXTURE_DIR / name) for name in FIXTURE_FILES}


def remote_fixture_hashes(serial: str, package: str) -> dict[str, str]:
    rel = " ".join(f"{EXTENSION_SUBDIR}/{name}" for name in FIXTURE_FILES)
    proc = adb_shell(
        serial,
        f"run-as {package} sh -c 'cd {package_data_dir(package)} && "
        f"sha256sum {rel}'")
    out: dict[str, str] = {}
    if proc.returncode != 0:
        return out
    for line in proc.stdout.splitlines():
        parts = line.split()
        if len(parts) == 2 and re.fullmatch(r"[0-9a-f]{64}", parts[0]):
            out[Path(parts[1]).name] = parts[0]
    return out


def push_fixture(serial: str, package: str, run_id: str) -> dict[str, str]:
    """Copy the repository fixture into the app's extracted extension dir.

    Reading the staging files as runas_app works (measured): /data/local/tmp
    is world-readable, and the copy target is the app's own directory. The
    read-back hashes are the contract: a copy that "succeeded" but left the
    old bytes would otherwise be indistinguishable from a stale extension.
    """
    staging = f"/data/local/tmp/cem-accept-{run_id}"
    adb_shell(serial, f"mkdir -p {staging}")
    for name in FIXTURE_FILES:
        proc = adb("push", str(FIXTURE_DIR / name), f"{staging}/{name}",
                   timeout=60, serial=serial)
        if proc.returncode != 0:
            raise cc.CemError(f"adb push {name} failed:\n{proc.stdout}"
                              f"{proc.stderr}")
    copies = " && ".join(
        f"cp {staging}/{name} {EXTENSION_SUBDIR}/{name}"
        for name in FIXTURE_FILES)
    rel = " ".join(f"{EXTENSION_SUBDIR}/{name}" for name in FIXTURE_FILES)
    proc = adb_shell(
        serial,
        f"run-as {package} sh -c 'cd {package_data_dir(package)} && "
        f"{copies} && sha256sum {rel}'")
    adb_shell(serial, f"rm -rf {staging}")
    if proc.returncode != 0:
        raise cc.CemError(f"fixture copy into {package} failed:\n"
                          f"{proc.stdout}{proc.stderr}")
    remote: dict[str, str] = {}
    for line in proc.stdout.splitlines():
        parts = line.split()
        if len(parts) == 2 and re.fullmatch(r"[0-9a-f]{64}", parts[0]):
            remote[Path(parts[1]).name] = parts[0]
    return remote


# ---------------------------------------------------------------------------
# CDP runtime
# ---------------------------------------------------------------------------


class Runtime:
    """One adb-forwarded DevTools connection, identity-checked."""

    def __init__(self, serial: str, package: str, timeout: float = 60.0):
        self.serial = serial
        self.package = package
        self.timeout = timeout
        self.port: int | None = None
        self.cdp: cdp.CDP | None = None

    def connect(self, *, deadline_s: float | None = None) -> None:
        last: Exception | None = None
        deadline = time.time() + (deadline_s if deadline_s is not None
                                  else self.timeout)
        while time.time() < deadline:
            port = None
            try:
                proc = adb("forward", "tcp:0", "localabstract:"
                           "chrome_devtools_remote", serial=self.serial)
                port = int(proc.stdout.strip())
                client = cdp.CDP("127.0.0.1", port,
                                 timeout=max(self.timeout, 60.0))
                seen = client.version.get("Android-Package")
                if seen != self.package:
                    client.close()
                    raise EnvError(
                        "the DevTools endpoint at this adb forward belongs to "
                        f"{seen!r}, not {self.package!r}; refusing to accept "
                        "another browser's registry as this runtime's evidence")
                self.port = port
                self.cdp = client
                cc.ok(f"CDP connected to {self.package} on forwarded port "
                      f"{port} (Browser {client.version.get('Browser')})")
                return
            except (cdp.CDPError, OSError, EnvError) as exc:
                if port is not None:
                    adb("forward", "--remove", f"tcp:{port}",
                        check=False, serial=self.serial)
                if isinstance(exc, EnvError):
                    raise
                last = exc
                time.sleep(1)
        raise EnvError(f"cannot connect to the reference runtime's DevTools "
                       f"socket within {deadline_s or self.timeout}s: {last}")

    def close(self) -> None:
        if self.cdp is not None:
            try:
                self.cdp.close()
            except Exception:
                pass
            self.cdp = None
        if self.port is not None:
            adb("forward", "--remove", f"tcp:{self.port}", check=False,
                serial=self.serial)
            self.port = None

    def reconnect(self, *, deadline_s: float = 60.0) -> None:
        self.close()
        self.connect(deadline_s=deadline_s)


def page_body(runtime: Runtime, url: str, *, timeout: float = 20.0,
              min_len: int = 1) -> str:
    """Create a tab, read document.body.innerText until it is long enough."""
    c = runtime.cdp
    tid = c.create_target(url)
    page = cdp.Page(c, tid)
    try:
        deadline = time.time() + timeout
        last = ""
        while time.time() < deadline:
            try:
                last = page.eval_value(
                    "document.body ? document.body.innerText : ''") or ""
            except cdp.CDPError:
                last = ""
            if len(last) >= min_len:
                return last
            time.sleep(0.5)
        raise cc.CemError(f"could not read {url} ({len(last)} chars)")
    finally:
        page.close_target()


def registry_snapshot(runtime: Runtime, *, timeout: float = 25.0) -> list[dict]:
    """The real ExtensionRegistry, as chrome://extensions-internals/ prints it."""
    c = runtime.cdp
    tid = c.create_target("chrome://extensions-internals/")
    page = cdp.Page(c, tid)
    try:
        deadline = time.time() + timeout
        last = ""
        while time.time() < deadline:
            try:
                last = page.eval_value(
                    "document.body ? document.body.innerText : ''") or ""
            except cdp.CDPError:
                last = ""
            if last.strip().startswith("["):
                try:
                    data = json.loads(last)
                    if isinstance(data, list):
                        return data
                except ValueError:
                    pass
            time.sleep(0.5)
        raise cc.CemError(
            "chrome://extensions-internals/ did not produce registry JSON: "
            f"{last[:400]!r}")
    finally:
        page.close_target()


def find_extension(snapshot: list[dict], ext_id: str) -> dict | None:
    for entry in snapshot:
        if entry.get("id") == ext_id:
            return entry
    return None


class ExtensionsPage:
    """chrome://extensions/ with chrome.developerPrivate available."""

    def __init__(self, runtime: Runtime):
        self.runtime = runtime
        self.cdp = runtime.cdp
        self.target_id = self.cdp.create_target("chrome://extensions/")
        self.cdp.call("Target.activateTarget", {"targetId": self.target_id})
        self.page = cdp.Page(self.cdp, self.target_id)
        self.wait_api()

    def wait_api(self, timeout: float = 30.0) -> None:
        deadline = time.time() + timeout
        while time.time() < deadline:
            try:
                if self.page.eval_value(
                        "!!(window.chrome && chrome.developerPrivate)"):
                    return
            except cdp.CDPError:
                pass
            time.sleep(1)
        raise cc.CemError("chrome.developerPrivate never became available on "
                          "chrome://extensions/")

    def promise(self, expression: str, *, timeout: float = 30.0):
        raw = self.page.eval_value(expression, await_promise=True,
                                   timeout=timeout)
        if raw is None:
            return None
        try:
            return json.loads(raw)
        except (TypeError, ValueError):
            return raw

    def profile_configuration(self) -> dict:
        return self.promise(
            "new Promise(function(resolve){"
            "chrome.developerPrivate.getProfileConfiguration(function(p){"
            "resolve(JSON.stringify(p));});})") or {}

    def ensure_developer_mode(self) -> dict:
        cfg = self.profile_configuration()
        if cfg.get("inDeveloperMode"):
            return cfg
        self.promise(
            "new Promise(function(resolve){"
            "chrome.developerPrivate.updateProfileConfiguration("
            "{inDeveloperMode:true},function(){resolve(JSON.stringify("
            "{lastError: chrome.runtime.lastError ? "
            "chrome.runtime.lastError.message : null}));});})")
        return self.profile_configuration()

    def info(self, ext_id: str) -> dict | None:
        raw = self.page.eval_value(
            "new Promise(function(resolve){"
            "chrome.developerPrivate.getExtensionsInfo({},function(items){"
            "var e=items.filter(function(x){return x.id===%r;})[0];"
            "resolve(JSON.stringify(e||null));});})" % ext_id,
            await_promise=True)
        return json.loads(raw) if raw else None

    def reload(self, ext_id: str) -> dict:
        return self.promise(
            "new Promise(function(resolve){"
            "chrome.developerPrivate.reload(%r,{failQuietly:true},"
            "function(){resolve(JSON.stringify({lastError: "
            "chrome.runtime.lastError ? chrome.runtime.lastError.message "
            ": null}));});})" % ext_id)

    def set_enabled(self, ext_id: str, enabled: bool) -> dict:
        return self.promise(
            "new Promise(function(resolve){"
            "chrome.management.setEnabled(%r,%s,function(){resolve("
            "JSON.stringify({lastError: chrome.runtime.lastError ? "
            "chrome.runtime.lastError.message : null}));});})"
            % (ext_id, "true" if enabled else "false"))

    def trigger_remove(self, ext_id: str) -> None:
        # Fire and forget: Chromium answers with its own consent dialog and
        # invokes the callback only after the user confirms. The harness
        # confirms through the dialog (see confirm_uninstall_dialog); it does
        # not bypass the consent.
        self.page.eval_value(
            "chrome.developerPrivate.removeMultipleExtensions([%r], "
            "function(){window.__cemRemoved = "
            "(chrome.runtime.lastError ? chrome.runtime.lastError.message "
            ": 'ok');}); 'sent'" % ext_id)

    def webui_rendered(self, ext_id: str, *, timeout: float = 20.0) -> dict:
        expr = (
            "(function(){var app=document.querySelector('extensions-app');"
            "var mgr=app&&app.shadowRoot&&app.shadowRoot.querySelector("
            "'extensions-manager');var list=mgr&&mgr.shadowRoot&&"
            "mgr.shadowRoot.querySelector('extensions-item-list');"
            "var item=list&&list.shadowRoot&&list.shadowRoot.querySelector("
            "'extensions-item[id=\"%s\"]');"
            "return JSON.stringify({app:!!app,manager:!!mgr,list:!!list,"
            "item:!!item,itemId:item&&item.getAttribute('id')||null});})()"
            % ext_id)
        self.cdp.call("Target.activateTarget", {"targetId": self.target_id})
        deadline = time.time() + timeout
        last: dict = {}
        while time.time() < deadline:
            try:
                last = json.loads(self.page.eval_value(expr) or "{}")
            except cdp.CDPError:
                last = {}
            if last.get("item"):
                return last
            time.sleep(1)
        return last

    def close(self) -> None:
        try:
            self.cdp.close_target(self.target_id)
        except Exception:
            pass


# ---------------------------------------------------------------------------
# Running-level navigation
# ---------------------------------------------------------------------------


@dataclass
class NavResult:
    nonce: str
    marker_html: str = ""
    attrs: dict = field(default_factory=dict)
    stage: str = ""
    error: str = ""
    isolated_context: int | None = None
    isolated_unique_id: str | None = None
    direct_message: dict | None = None
    url: str = ""
    # A positive load signal, independent of the extension. Without it a
    # "no marker" navigation cannot be told apart from a navigation that never
    # reached the test page (dead loopback server, dropped adb reverse, error
    # page). The negative checks require it before accepting an absence.
    page_loaded: bool = False
    page_nonce: str = ""


def run_navigation(runtime: Runtime, ext_id: str, base_url: str, nonce: str,
                   *, timeout: float = 35.0) -> NavResult:
    c = runtime.cdp
    url = f"{base_url}/index.html?nonce={nonce}"
    tid = c.create_target(url)
    page = cdp.Page(c, tid)
    result = NavResult(nonce=nonce, url=url)
    try:
        deadline = time.time() + timeout
        while time.time() < deadline:
            try:
                marker = page.eval_value(
                    "(function(){var e=document.getElementById("
                    "'cem-acceptance-marker');return e?e.outerHTML:'';})()"
                ) or ""
            except cdp.CDPError:
                marker = ""
            if marker:
                result.marker_html = marker
                result.attrs = parse_marker(marker)
                result.stage = result.attrs.get("stage", "")
                if result.stage in ("done", "error"):
                    break
            time.sleep(0.5)
        # Positive load proof: the page's own inline script stamps the nonce
        # into #status. This works with and without the extension, so "no
        # marker" can only mean "the extension did not run" once this matches.
        try:
            probe = page.eval_value(
                "(function(){var s=document.getElementById('status');"
                "return JSON.stringify({ready: document.readyState,"
                "nonce: (s && s.getAttribute('data-page-nonce')) || ''});})()")
            info = json.loads(probe) if probe else {}
            result.page_loaded = bool(info.get("ready") == "complete")
            result.page_nonce = info.get("nonce") or ""
        except (cdp.CDPError, ValueError):
            result.page_loaded = False
        if result.stage == "error":
            result.error = result.attrs.get("error", "fixture reported an error")
            return result
        # The isolated world and the direct message probe are independent of
        # the fixture's own reporting path, so they are gathered even when the
        # marker is incomplete: that is what tells the operator whether the
        # extension ran and the fixture's bookkeeping was wrong, or nothing ran.
        contexts = page.execution_contexts(timeout=1.5)
        for ctx in contexts:
            origin = ctx.get("origin") or ""
            aux = ctx.get("auxData") or {}
            if (aux.get("type") == "isolated"
                    and origin == f"chrome-extension://{ext_id}"):
                result.isolated_context = ctx.get("id")
                result.isolated_unique_id = ctx.get("uniqueId")
                break
        if result.isolated_context is not None:
            expr = (
                "new Promise(function(resolve){"
                "chrome.runtime.sendMessage({channel:'cem-acceptance',"
                "type:'hello',run:'direct-probe',nonce:%r},function(r){"
                "resolve(JSON.stringify({lastError: chrome.runtime.lastError "
                "? chrome.runtime.lastError.message : null,response:r}));"
                "});})" % nonce)
            try:
                raw = page.eval_value(
                    expr, await_promise=True, timeout=20,
                    context_id=result.isolated_context,
                    unique_context_id=result.isolated_unique_id)
                result.direct_message = json.loads(raw) if raw else None
            except (cdp.CDPError, ValueError) as exc:
                result.direct_message = {"error": str(exc)}
    finally:
        page.close_target()
    return result


def find_service_worker(runtime: Runtime, ext_id: str,
                        *, timeout: float = 20.0) -> dict | None:
    def probe() -> dict | None:
        for target in runtime.cdp.targets():
            if (target.get("type") == "service_worker"
                    and (target.get("url") or "").startswith(
                        f"chrome-extension://{ext_id}/")):
                return target
        return None
    try:
        return cdp.wait_for(probe, timeout=timeout,
                            description=f"service worker target for {ext_id}")
    except cdp.CDPError:
        return None


def read_extension_storage(runtime: Runtime, target_id: str) -> dict:
    c = runtime.cdp
    session = c.attach(target_id)
    c.call("Runtime.enable", session_id=session)
    expr = (
        "new Promise(function(resolve){chrome.storage.local.get(null,"
        "function(v){resolve(JSON.stringify({lastError: "
        "chrome.runtime.lastError ? chrome.runtime.lastError.message : null,"
        "values: v}));});})")
    res = c.call("Runtime.evaluate",
                 {"expression": expr, "awaitPromise": True,
                  "returnByValue": True}, session_id=session, timeout=30)
    if res.get("exceptionDetails"):
        raise cc.CemError(f"storage read failed: {res['exceptionDetails']}")
    raw = (res.get("result") or {}).get("value")
    return json.loads(raw) if raw else {}


# ---------------------------------------------------------------------------
# Chromium's own uninstall consent dialog
# ---------------------------------------------------------------------------


def confirm_uninstall_dialog(serial: str, package: str,
                             *, timeout: float = 20.0) -> bool:
    """Find and tap the positive button of Chromium's uninstall dialog.

    The dialog is a native window; uiautomator exposes it with stable
    resource ids (measured: <package>:id/positive_button). Matching the id
    rather than the localized text keeps this working on any locale. Tapping
    it is the tester granting the confirmation the API deliberately requires;
    the harness never calls a path that skips it.
    """
    remote = "/sdcard/cem-acceptance-ui.xml"
    deadline = time.time() + timeout
    while time.time() < deadline:
        adb_shell(serial, f"uiautomator dump {remote}", timeout=30)
        proc = adb_shell(serial, f"cat {remote}")
        text = proc.stdout
        if f'resource-id="{package}:id/positive_button"' in text:
            for node in re.findall(r"<node[^>]*/>", text):
                if (f'resource-id="{package}:id/positive_button"'
                        not in node):
                    continue
                m = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',
                              node)
                if not m:
                    continue
                x1, y1, x2, y2 = (int(v) for v in m.groups())
                adb_shell(serial, f"input tap {(x1 + x2) // 2} "
                                   f"{(y1 + y2) // 2}")
                adb_shell(serial, f"rm -f {remote}")
                return True
        time.sleep(1)
    adb_shell(serial, f"rm -f {remote}")
    return False


# ---------------------------------------------------------------------------
# The run
# ---------------------------------------------------------------------------


def prepare_device(serial: str) -> None:
    adb_shell(serial, "input keyevent KEYCODE_WAKEUP")
    adb_shell(serial, "wm dismiss-keyguard")
    adb_shell(serial, "svc power stayon true")
    time.sleep(1)


def device_facts(serial: str) -> dict:
    def prop(name: str) -> str:
        return adb_shell(serial, f"getprop {name}").stdout.strip()
    return {"model": prop("ro.product.model"),
            "android": prop("ro.build.version.release"),
            "abi": prop("ro.product.cpu.abi")}


def evidence_dir_for(run_id: str) -> Path:
    path = EVIDENCE_ROOT / run_id
    suffix = 0
    while path.exists():
        suffix += 1
        path = EVIDENCE_ROOT / f"{run_id}-{suffix}"
    path.mkdir(parents=True, exist_ok=False)
    return path


class AcceptRun:
    def __init__(self, args, serial: str, run_id: str, evidence: Path):
        self.args = args
        self.serial = serial
        self.run_id = run_id
        self.evidence = evidence
        self.rep = Reporter()
        self.runtime: Runtime | None = None
        self.http_server: ThreadingHTTPServer | None = None
        self.http_thread: threading.Thread | None = None
        self.http_port: int | None = None
        self.base_url = ""
        self.extension_id = extension_id_for_path(
            f"{package_data_dir(args.package)}/{EXTENSION_SUBDIR}")
        self.evidence_data: dict = {
            "extension_id_expected": self.extension_id,
            "extension_path_expected": f"{package_data_dir(args.package)}/"
                                       f"{EXTENSION_SUBDIR}",
            "registry_snapshots": {},
            "markers": [],
            "command_lines": [],
            "storage": {},
            "fixture_hashes": {},
            "device_properties": {},
        }
        self.report: dict = {}

    # -- evidence helpers ---------------------------------------------------

    def save_snapshot(self, label: str, data: list[dict]) -> None:
        cc.save_json(self.evidence / f"registry-{label}.json", data)
        self.evidence_data["registry_snapshots"][label] = {
            "extension_count": len(data),
            "fixture": find_extension(data, self.extension_id),
        }

    def save_marker(self, label: str, nav: NavResult) -> None:
        self.evidence_data["markers"].append({
            "label": label, "nonce": nav.nonce, "stage": nav.stage,
            "attrs": nav.attrs, "error": nav.error, "url": nav.url,
            "isolated_context": nav.isolated_context,
        })

    # -- phases -------------------------------------------------------------

    def phase_seeded(self) -> bool:
        args = self.args
        log = read_evidence(self.serial, args.timeout)
        (self.evidence / "logcat-bootstrap.txt").write_text(
            log, encoding="utf-8", newline="\n")
        counts = [int(m) for m in re.findall(SWITCH_COUNT_RE, log)]
        appended = max(counts) if counts else 0
        flag_lines = sum(1 for ln in FLAGS_CONTENT.splitlines() if ln.strip())
        expected_min = flag_lines + 1
        ok_bootstrap = BOOTSTRAP_SIGNATURE in log
        self.rep.check(
            "seeded", "seeded.bootstrap", ok_bootstrap,
            f"bootstrap line present; appended {appended} switch(es)",
            "bootstrap line absent: the reference bootstrap did not run, so "
            "--load-extension was never seeded",
            evidence={"appended_switches": appended,
                      "log": "logcat-bootstrap.txt"})
        self.rep.check(
            "seeded", "seeded.switch_count", appended >= expected_min,
            f"{appended} switch(es) >= {expected_min} (flags plus one "
            "--load-extension)",
            f"only {appended} switch(es) appended; expected at least "
            f"{expected_min} -- the fixture directory was not seen, so no "
            "--load-extension was added")
        chromium = adb("logcat", "-d", "-s", "chromium",
                       serial=self.serial).stdout
        disabled = EXTENSIONS_DISABLED_SIGNATURE in chromium
        self.rep.check(
            "seeded", "seeded.feature_gate", not disabled,
            "chromium did not log 'Extensions are disabled'",
            "chromium logged 'Extensions are disabled': the feature flag did "
            "not reach the FeatureList and --load-extension is never consulted")
        resumed = resumed_activity(self.serial)
        self.rep.check(
            "seeded", "seeded.activity_resumed",
            "ChromeTabbedActivity" in resumed and "ResumedActivity" in resumed,
            "ChromeTabbedActivity is resumed",
            f"ChromeTabbedActivity is not the resumed activity: "
            f"{resumed.strip()!r}")
        self.rep.check(
            "seeded", "seeded.process_alive",
            process_running(self.serial, args.package),
            f"{args.package} is still running",
            f"{args.package} died after the bootstrap line")
        return all(c.status == "pass" for c in self.rep.checks
                   if c.level == "seeded")

    def phase_registered(self) -> bool:
        assert self.runtime and self.runtime.cdp
        args = self.args
        try:
            snapshot = registry_snapshot(self.runtime)
        except (cc.CemError, cdp.CDPError) as exc:
            self.rep.failed("registered", "registered.registry_read",
                            f"cannot read the registry: {exc}")
            return False
        self.save_snapshot("initial", snapshot)
        self.rep.passed(
            "registered", "registered.registry_read",
            f"registry enumeration returned {len(snapshot)} extension(s)",
            evidence={"extensions": [
                {"id": e.get("id"), "name": e.get("name"),
                 "location": e.get("location"),
                 "registry_status": e.get("registry_status")}
                for e in snapshot]})
        entry = find_extension(snapshot, self.extension_id)
        self.rep.check(
            "registered", "registered.fixture_present", entry is not None,
            f"fixture id {self.extension_id} is in the registry",
            f"fixture id {self.extension_id} is absent from the registry "
            f"(ids present: {[e.get('id') for e in snapshot]})")
        if entry is None:
            return False
        path = entry.get("path") or ""
        location = entry.get("location")
        status = entry.get("registry_status")
        disabled_reasons = entry.get("disable_reasons") or []
        manifest_ok = entry.get("manifest_version") == 3
        permissions = ((entry.get("permissions") or {}).get("active") or {})
        api_permissions = permissions.get("api") or []
        self.rep.check(
            "registered", "registered.fields",
            path == self.evidence_data["extension_path_expected"]
            and location in ("COMMAND_LINE", "UNPACKED")
            and status == "ENABLED"
            and not disabled_reasons
            and manifest_ok
            and "storage" in api_permissions,
            f"{entry.get('name')} {FIXTURE_VERSION}: location={location} "
            f"status={status} MV3 storage={('storage' in api_permissions)} "
            f"path={path}",
            "registry fields do not match: "
            f"location={location} status={status} "
            f"disable_reasons={disabled_reasons} "
            f"manifest_version={entry.get('manifest_version')} "
            f"api={api_permissions} path={path}",
            evidence={"entry": entry})
        profile = self.read_profile()
        profile_path = profile.get("path", "")
        isolated = bool(profile_path) and (
            profile_path.startswith(f"/data/user/0/{args.package}/")
            or profile_path.startswith(f"/data/data/{args.package}/"))
        owned = (profile.get("owner_uid") is not None
                 and profile.get("owner_uid") == profile.get("app_uid"))
        self.rep.check(
            "registered", "registered.profile_isolated",
            isolated and owned and "com.android.chrome" not in profile_path,
            f"engine profile is {profile_path} (owner uid "
            f"{profile.get('owner_uid')} = app uid {profile.get('app_uid')})",
            f"engine profile is not the app's own directory: {profile}",
            evidence=profile)
        command_line = self.read_command_line()
        has_load_extension = (
            f"--load-extension={package_files_dir(args.package)}/"
            f"cem/extensions/hello" in command_line
            or f"--load-extension={package_data_dir(args.package)}/"
               f"cem/extensions/hello" in command_line)
        self.rep.check(
            "registered", "registered.load_extension_switch",
            has_load_extension,
            "the browser command line carries --load-extension for the "
            "extracted fixture",
            "the command line does not carry --load-extension for the "
            "fixture; the registry entry must be coming from somewhere else",
            evidence={"command_line": command_line})
        return all(c.status == "pass" for c in self.rep.checks
                   if c.level in ("seeded", "registered"))

    def read_profile(self) -> dict:
        """The engine host's profile directory, and who owns it.

        chrome://version fills in the profile path on desktop; the Android
        build leaves that row blank (measured: the row exists, the value is
        empty), so the page cannot prove isolation by itself. The directory
        itself can: it lives under the package's private data and is owned by
        the app's uid, which is exactly the isolation claim. The page is still
        read first because it is the authoritative source when it is present.
        """
        body = page_body(self.runtime, "chrome://version/", timeout=25)
        (self.evidence / "version-page.txt").write_text(
            body, encoding="utf-8", newline="\n")
        m = re.search(r"(/data/[^\s\"']+/app_chrome/[^\s\"']+)", body)
        path = m.group(1) if m else ""
        evidence = {"source": "chrome://version", "path": path}
        if path:
            return evidence
        pkg = self.args.package
        data_dir = package_data_dir(pkg)
        rel = "app_chrome/Default"
        proc = adb_shell(
            self.serial,
            f"run-as {pkg} sh -c 'cd {data_dir} && "
            f"ls -ld {rel} && stat -c %u {rel}'")
        evidence["source"] = "run-as stat"
        evidence["stat"] = (proc.stdout + proc.stderr).strip()
        if proc.returncode == 0:
            evidence["path"] = f"{data_dir}/{rel}"
            nums = re.findall(r"(?m)^(\d+)$", proc.stdout)
            if nums:
                evidence["owner_uid"] = int(nums[-1])
        uid = adb_shell(self.serial, f"run-as {pkg} id -u")
        if uid.returncode == 0 and uid.stdout.strip().isdigit():
            evidence["app_uid"] = int(uid.stdout.strip())
        return evidence

    def read_command_line(self) -> str:
        body = page_body(self.runtime, "chrome://version/", timeout=25)
        # `--load-extension=` is the switch this level's claim rests on, so it
        # is searched for first across the whole body. A per-line scan that
        # accepts `--enable-features=` as an answer returns that switch early
        # when the localized page word-wraps the command line, and the
        # fallback below then never runs -- the reviewer caught exactly that.
        for line in body.splitlines():
            if "--load-extension=" in line:
                self.evidence_data["command_lines"].append(line.strip())
                return line.strip()
        idx = body.find("--load-extension=")
        if idx >= 0:
            return body[max(0, idx - 80): idx + 200]
        for line in body.splitlines():
            if "--enable-features=" in line:
                self.evidence_data["command_lines"].append(line.strip())
                return line.strip()
        # The page may word-wrap; keep the raw body length in the evidence so
        # "switch absent" can be told apart from "page did not render".
        self.evidence_data.setdefault("notes", []).append(
            "chrome://version did not render --load-extension=; body length "
            f"{len(body)}")
        return ""

    # -- running ------------------------------------------------------------

    def start_http(self) -> None:
        handler = functools.partial(_QuietHandler, directory=str(HTTP_ROOT))
        self.http_server = ThreadingHTTPServer(("127.0.0.1", 0), handler)
        self.http_port = self.http_server.server_address[1]
        self.http_thread = threading.Thread(target=self.http_server.serve_forever,
                                            daemon=True)
        self.http_thread.start()
        proc = adb("reverse", f"tcp:{self.http_port}", f"tcp:{self.http_port}",
                   serial=self.serial, check=False)
        if proc.returncode != 0:
            raise EnvError(f"adb reverse failed: {proc.stdout}{proc.stderr}")
        self.base_url = f"http://127.0.0.1:{self.http_port}"
        cc.ok(f"test page server on {self.base_url} (adb reverse active)")

    def stop_http(self) -> None:
        if self.http_port is not None:
            adb("reverse", "--remove", f"tcp:{self.http_port}", check=False,
                serial=self.serial)
            self.http_port = None
        if self.http_server is not None:
            self.http_server.shutdown()
            self.http_server.server_close()
            self.http_server = None
        self.http_thread = None

    def refresh_fixture(self) -> bool:
        local = fixture_local_hashes()
        before = remote_fixture_hashes(self.serial, self.args.package)
        self.evidence_data["fixture_hashes"].setdefault("local", local)
        self.evidence_data["fixture_hashes"].setdefault("remote_before", before)
        remote = push_fixture(self.serial, self.args.package, self.run_id)
        self.evidence_data["fixture_hashes"]["remote_after"] = remote
        ok = all(remote.get(name) == local[name] for name in FIXTURE_FILES)
        self.rep.check(
            "running", "running.fixture_source", ok,
            f"repository fixture copied into the app and read back byte-for-"
            f"byte ({', '.join(f'{n}:{local[n][:8]}' for n in FIXTURE_FILES)})",
            f"fixture copy did not round-trip: local={local} remote={remote}",
            evidence={"local": local, "apk_extracted_before": before,
                      "remote_after": remote})
        if not ok:
            return False
        try:
            ext = ExtensionsPage(self.runtime)
        except (cc.CemError, cdp.CDPError) as exc:
            self.rep.failed("running", "running.extension_page",
                            f"chrome://extensions/ is not usable: {exc}")
            return False
        try:
            cfg = ext.ensure_developer_mode()
            self.rep.check(
                "running", "running.developer_mode",
                bool(cfg.get("inDeveloperMode")),
                "developer mode is on (required to reload the unpacked copy)",
                f"developer mode is off after the update request: {cfg}")
            result = ext.reload(self.extension_id)
            last_error = (result or {}).get("lastError") if isinstance(result, dict) else None
            self.rep.check(
                "running", "running.reload", last_error is None,
                "chrome.developerPrivate.reload accepted the fixture",
                f"reload reported: {result}")
            if last_error is None:
                deadline = time.time() + 25
                entry = None
                while time.time() < deadline:
                    entry = find_extension(
                        registry_snapshot(self.runtime), self.extension_id)
                    if (entry and entry.get("location") == "UNPACKED"
                            and entry.get("registry_status") == "ENABLED"):
                        break
                    entry = None
                    time.sleep(1)
                self.rep.check(
                    "running", "running.unpacked_enabled", entry is not None,
                    "registry now holds the reloaded fixture as UNPACKED, "
                    "ENABLED",
                    "the reloaded fixture did not become UNPACKED/ENABLED in "
                    "the registry")
        finally:
            ext.close()
        return all(c.status == "pass" for c in self.rep.checks
                   if c.level == "running" and c.required)

    def navigation_checks(self, labels: list[tuple[str, str]],
                          *, expected_run: str | None = None) -> list[NavResult]:
        results: list[NavResult] = []
        for label, nonce in labels:
            try:
                nav = run_navigation(self.runtime, self.extension_id,
                                     self.base_url, nonce)
            except (cc.CemError, cdp.CDPError) as exc:
                self.rep.failed("running", f"running.{label}",
                                f"navigation failed: {exc}")
                continue
            self.save_marker(label, nav)
            results.append(nav)
            attrs = nav.attrs
            run_id = attrs.get("run", "")
            fields_ok = (
                nav.stage == "done"
                and attrs.get("runtime") == self.extension_id
                and attrs.get("nonce") == nonce
                and bool(run_id)
                and attrs.get("storage") == run_id
                and attrs.get("echo") == "sw-alive"
                and (attrs.get("fromtab") or "").lstrip("-").isdigit()
                and f"nonce={nonce}" in (attrs.get("href") or ""))
            detail_fail = (
                "marker did not reach the full contract: "
                f"stage={nav.stage!r} error={nav.error!r} "
                f"runtime={attrs.get('runtime')!r} "
                f"nonce={attrs.get('nonce')!r} run={run_id!r} "
                f"storage={attrs.get('storage')!r} "
                f"echo={attrs.get('echo')!r} fromtab={attrs.get('fromtab')!r}")
            if not fields_ok and nav.stage == "content":
                detail_fail += (
                    " -- stage=content is the pre-fix fixture shape: the old "
                    "content script waited for an onMessage echo instead of "
                    "using the sendMessage callback; check "
                    "remote_before/remote_after in the fixture evidence and "
                    "--no-fixture-refresh")
            self.rep.check("running", f"running.{label}", fields_ok,
                           f"marker done for nonce {nonce}, run {run_id}",
                           detail_fail, evidence=attrs)
            if expected_run is not None and run_id and run_id != expected_run:
                self.rep.failed(
                    "running", f"running.{label}_run_id",
                    f"run id changed from {expected_run} to {run_id}; a "
                    "reinstall would do that, but no install happened")
            isolated_ok = nav.isolated_context is not None
            self.rep.check(
                "running", f"running.{label}_isolated_world", isolated_ok,
                f"content script ran in the extension's isolated world "
                f"(context {nav.isolated_context})",
                "no isolated execution context with the extension origin was "
                "found on the page; a plain page script cannot provide this")
            direct = nav.direct_message or {}
            response = direct.get("response") or {}
            direct_ok = (
                direct.get("lastError") is None
                and response.get("type") == "echo"
                and response.get("echo") == "sw-alive"
                and bool(response.get("run")))
            self.rep.check(
                "running", f"running.{label}_direct_message", direct_ok,
                "a direct sendMessage probe from the isolated world received "
                "the service worker's echo",
                f"direct messaging probe failed: {direct}")
        return results

    def read_storage_when_ready(self, run_id: str,
                                *, timeout: float = 10.0) -> dict:
        """The SW writes its start timestamp asynchronously after replying.

        sendResponse reaches the page before storage.set completes, so a
        storage read immediately after the marker can legitimately be missing
        the start key. Retry until the write is observable instead of calling
        a correct runtime flaky.
        """
        sw = find_service_worker(self.runtime, self.extension_id,
                                 timeout=timeout)
        if not sw:
            return {}
        deadline = time.time() + timeout
        storage: dict = {}
        while time.time() < deadline:
            try:
                storage = read_extension_storage(self.runtime, sw["targetId"])
            except (cc.CemError, cdp.CDPError) as exc:
                storage = {"error": str(exc)}
            values = storage.get("values") or {}
            starts = values.get("cem_sw_starts") or {}
            if (storage.get("lastError") is None
                    and values.get("cem_run_id") == run_id
                    and isinstance(starts.get(run_id), (int, float))):
                return storage
            time.sleep(0.5)
        return storage

    def phase_running(self) -> bool:
        args = self.args
        assert self.runtime and self.runtime.cdp
        self.start_http()
        try:
            if args.fixture_refresh:
                if not self.refresh_fixture():
                    return False
            else:
                self.rep.skipped(
                    "running", "running.fixture_source",
                    "--no-fixture-refresh: using the APK-extracted fixture")
                self.rep.skipped(
                    "running", "running.developer_mode",
                    "--no-fixture-refresh: the extension is not reloaded")
                self.rep.skipped(
                    "running", "running.reload",
                    "--no-fixture-refresh: the extension is not reloaded")
            labels = [("navigation_1", uuid.uuid4().hex)]
            for i in range(args.repeat):
                labels.append((f"navigation_{i + 2}", uuid.uuid4().hex))
            navs = self.navigation_checks(labels)
            if not navs:
                return False
            run_id = navs[0].attrs.get("run", "")
            self.evidence_data["run_id_observed"] = run_id
            # Service worker target + storage round trip.
            sw = find_service_worker(self.runtime, self.extension_id)
            self.rep.check(
                "running", "running.service_worker_target", sw is not None,
                "the browser's target list contains the fixture's MV3 service "
                "worker",
                "no service_worker target for the fixture appeared")
            if sw:
                storage = self.read_storage_when_ready(run_id)
                values = storage.get("values") or {}
                starts = values.get("cem_sw_starts") or {}
                storage_ok = (
                    storage.get("lastError") is None
                    and values.get("cem_run_id") == run_id
                    and isinstance(starts.get(run_id), (int, float)))
                self.evidence_data["storage"]["after_first_navigation"] = values
                self.rep.check(
                    "running", "running.storage_roundtrip", storage_ok,
                    "chrome.storage.local holds the same run id and a start "
                    "timestamp written by the service worker",
                    f"storage contents do not match the marker: {storage}")
            else:
                self.rep.failed("running", "running.storage_roundtrip",
                                "no service worker target to read storage from")
            # Event listeners are registry state, not log text.
            deadline = time.time() + 20
            listener_entry = None
            while time.time() < deadline:
                snap = registry_snapshot(self.runtime)
                entry = find_extension(snap, self.extension_id)
                listeners = (entry or {}).get("event_listeners") or {}
                if listeners.get("count"):
                    listener_entry = entry
                    break
                time.sleep(1)
            self.rep.check(
                "running", "running.event_listeners",
                listener_entry is not None,
                "the registry reports live extension event listeners",
                "the registry reports no event listeners for the fixture "
                "after its service worker ran",
                evidence=(listener_entry or {}).get("event_listeners"))
            # Repeat navigation (fresh nonce) if the caller asked for more.
            if len(navs) > 1:
                bad = [nav for nav in navs[1:]
                       if not (nav.stage == "done"
                               and nav.attrs.get("run") == run_id)]
                nonces = [nav.nonce for nav in navs]
                self.rep.check(
                    "running", "running.repeat_navigation",
                    not bad and len(set(nonces)) == len(nonces),
                    f"{len(navs)} navigations with distinct nonces all reached "
                    f"stage=done under run {run_id}",
                    "repeat navigations did not reproduce the contract: "
                    + "; ".join(f"{n.nonce}: stage={n.stage!r} {n.error!r}"
                                for n in (bad or navs)))
            # Warm launch: the process and extension must survive without a
            # cold start.
            try:
                launch_activity(self.serial, args.package, force_stop=False,
                                clear_log=False, timeout=args.timeout)
                warm_nonce = uuid.uuid4().hex
                warm = run_navigation(self.runtime, self.extension_id,
                                      self.base_url, warm_nonce)
                self.save_marker("warm_start", warm)
                self.rep.check(
                    "running", "running.warm_start",
                    warm.stage == "done"
                    and warm.attrs.get("nonce") == warm_nonce
                    and warm.attrs.get("run") == run_id,
                    "a warm launch kept the extension running (fresh nonce, "
                    "same run id)",
                    f"warm launch broke the fixture: stage={warm.stage!r} "
                    f"attrs={warm.attrs}")
            except (cc.CemError, cdp.CDPError) as exc:
                self.rep.failed("running", "running.warm_start",
                                f"warm launch failed: {exc}")
            # WebUI rendering (E2 evidence, informational for this level).
            try:
                ext_page = ExtensionsPage(self.runtime)
                try:
                    rendered = ext_page.webui_rendered(self.extension_id)
                finally:
                    ext_page.close()
                self.rep.check(
                    "running", "webui.upstream_manager", bool(rendered.get("item")),
                    f"upstream chrome://extensions WebUI rendered the fixture "
                    f"item ({rendered.get('itemId')})",
                    f"chrome://extensions WebUI did not render the fixture "
                    f"item: {rendered}", required=False)
            except (cc.CemError, cdp.CDPError) as exc:
                self.rep.failed("running", "webui.upstream_manager",
                                f"WebUI probe failed: {exc}", required=False)
            # Cold restart: registry, storage and content script must recover.
            storage_before = {}
            try:
                sw = find_service_worker(self.runtime, self.extension_id)
                if sw:
                    storage_before = read_extension_storage(
                        self.runtime, sw["targetId"]).get("values") or {}
            except (cc.CemError, cdp.CDPError):
                pass
            started_at = (storage_before.get("cem_sw_starts") or {}).get(run_id)
            self.runtime.close()
            start_browser(self.serial, args.package, timeout=args.timeout)
            self.runtime.connect(deadline_s=90)
            snap = registry_snapshot(self.runtime)
            self.save_snapshot("after_restart", snap)
            entry = find_extension(snap, self.extension_id)
            self.rep.check(
                "running", "running.restart_registered",
                entry is not None
                and entry.get("registry_status") == "ENABLED",
                "after a cold restart the fixture is registered and ENABLED "
                "again",
                f"after the restart the fixture is missing or disabled: {entry}")
            if args.fixture_refresh:
                self.refresh_fixture()
            restart_nonce = uuid.uuid4().hex
            restart_nav = run_navigation(self.runtime, self.extension_id,
                                         self.base_url, restart_nonce)
            self.save_marker("after_restart", restart_nav)
            self.rep.check(
                "running", "running.restart_recovery",
                restart_nav.stage == "done"
                and restart_nav.attrs.get("run") == run_id
                and restart_nav.attrs.get("nonce") == restart_nonce,
                "after the cold restart a fresh navigation reached stage=done "
                "with the same persisted run id",
                f"restart recovery failed: stage={restart_nav.stage!r} "
                f"attrs={restart_nav.attrs} error={restart_nav.error!r}")
            storage_after = self.read_storage_when_ready(run_id).get(
                "values") or {}
            started_after = (storage_after.get("cem_sw_starts") or {}).get(run_id)
            self.evidence_data["storage"]["after_restart"] = storage_after
            self.rep.check(
                "running", "running.restart_storage",
                storage_after.get("cem_run_id") == run_id
                and isinstance(started_after, (int, float))
                and (not isinstance(started_at, (int, float))
                     or started_after >= started_at),
                "chrome.storage survived the restart with the same run id and "
                "a fresh service-worker start timestamp",
                f"storage did not recover: before={started_at!r} "
                f"after={started_after!r} values={storage_after}")
            if not args.negative_tests:
                self.rep.skipped("running", "negative.disable",
                                 "--no-negative-tests")
                self.rep.skipped("running", "negative.re_enable",
                                 "--no-negative-tests")
                self.rep.skipped("running", "negative.uninstall",
                                 "--no-negative-tests")
                return all(c.status == "pass" for c in self.rep.checks
                           if c.level == "running" and c.required)
            self.negative_disable(restart_nav, run_id)
            self.negative_uninstall(restart_nav)
        finally:
            self.stop_http()
        return all(c.status == "pass" for c in self.rep.checks
                   if c.level == "running" and c.required)

    def negative_disable(self, baseline: NavResult, run_id: str) -> None:
        args = self.args
        ext = None
        try:
            ext = ExtensionsPage(self.runtime)
        except (cc.CemError, cdp.CDPError) as exc:
            self.rep.failed("running", "negative.disable",
                            f"chrome://extensions/ unavailable: {exc}")
            self.rep.skipped("running", "negative.re_enable",
                             "disable could not be attempted")
            return
        try:
            result = ext.set_enabled(self.extension_id, False)
            last_error = (result or {}).get("lastError") if isinstance(result, dict) else None
            if last_error is not None:
                self.rep.failed("running", "negative.disable",
                                f"setEnabled(false) reported {last_error}")
                return
            entry = None
            deadline = time.time() + 20
            while time.time() < deadline:
                entry = find_extension(
                    registry_snapshot(self.runtime), self.extension_id)
                if entry and entry.get("registry_status") == "DISABLED":
                    break
                entry = None
                time.sleep(1)
            self.rep.check(
                "running", "negative.disable", entry is not None,
                "the registry reports the fixture DISABLED after "
                "chrome.management.setEnabled(false)",
                "the fixture did not become DISABLED in the registry")
            nonce = uuid.uuid4().hex
            nav = run_navigation(self.runtime, self.extension_id,
                                 self.base_url, nonce, timeout=12)
            self.save_marker("disabled", nav)
            self.rep.check(
                "running", "negative.disabled_no_marker",
                nav.page_loaded and nav.page_nonce == nonce
                and nav.stage == "" and nav.isolated_context is None,
                "a page loaded with the extension disabled has no fixture "
                "marker and no extension isolated world (page itself loaded, "
                "nonce stamped)",
                f"a disabled extension still produced evidence, or the page "
                f"never loaded: loaded={nav.page_loaded} "
                f"page_nonce={nav.page_nonce!r} expected={nonce!r} "
                f"stage={nav.stage!r} attrs={nav.attrs}")
            result = ext.set_enabled(self.extension_id, True)
            last_error = (result or {}).get("lastError") if isinstance(result, dict) else None
            self.rep.check(
                "running", "negative.re_enable", last_error is None,
                "chrome.management.setEnabled(true) re-enabled the fixture",
                f"setEnabled(true) reported {last_error}")
            nonce = uuid.uuid4().hex
            nav = run_navigation(self.runtime, self.extension_id,
                                 self.base_url, nonce)
            self.save_marker("reenabled", nav)
            self.rep.check(
                "running", "negative.re_enabled_marker",
                nav.stage == "done"
                and nav.attrs.get("nonce") == nonce
                and nav.attrs.get("run") == run_id,
                "after re-enable a fresh page reached stage=done again",
                f"re-enable did not restore execution: stage={nav.stage!r} "
                f"attrs={nav.attrs}")
        finally:
            ext.close()

    def negative_uninstall(self, baseline: NavResult) -> None:
        args = self.args
        ext = None
        try:
            ext = ExtensionsPage(self.runtime)
            ext.trigger_remove(self.extension_id)
            # The tab that owns the uninstall dialog must stay open until the
            # user confirms: closing the target dismisses the dialog and the
            # removal never happens (measured). So the page is closed at the
            # end of the whole check, not right after firing the request.
            confirmed = confirm_uninstall_dialog(self.serial, args.package)
            self.rep.check(
                "running", "negative.uninstall_consent", confirmed,
                "Chromium's own uninstall consent dialog was shown and "
                "confirmed",
                "Chromium's uninstall confirmation dialog did not appear; the "
                "harness does not bypass the consent gate")
            if not confirmed:
                return
            entry = None
            deadline = time.time() + 30
            while time.time() < deadline:
                entry = find_extension(registry_snapshot(self.runtime),
                                       self.extension_id)
                if entry is None:
                    break
                time.sleep(1)
            self.rep.check(
                "running", "negative.uninstall", entry is None,
                "the fixture is absent from the registry after the confirmed "
                "uninstall",
                "the fixture is still in the registry after a confirmed "
                "uninstall")
            nonce = uuid.uuid4().hex
            nav = run_navigation(self.runtime, self.extension_id,
                                 self.base_url, nonce, timeout=12)
            self.save_marker("uninstalled", nav)
            self.rep.check(
                "running", "negative.uninstalled_no_marker",
                nav.page_loaded and nav.page_nonce == nonce
                and nav.stage == "" and nav.isolated_context is None,
                "a page loaded after the uninstall has no fixture marker and "
                "no extension isolated world (page itself loaded, nonce "
                "stamped)",
                f"the uninstalled extension still produced evidence, or the "
                f"page never loaded: loaded={nav.page_loaded} "
                f"page_nonce={nav.page_nonce!r} expected={nonce!r} "
                f"stage={nav.stage!r} attrs={nav.attrs}")
        except (cc.CemError, cdp.CDPError) as exc:
            self.rep.failed("running", "negative.uninstall",
                            f"uninstall check failed: {exc}")
            return
        finally:
            if ext is not None:
                try:
                    ext.close()
                except Exception:
                    pass
        # A command-line extension is re-seeded on the next cold start. Prove
        # it, because otherwise the harness could not run a second time on this
        # device without a reinstall, and because it is the cheap real check
        # that the bootstrap is still the installation source.
        self.runtime.close()
        start_browser(self.serial, args.package, timeout=args.timeout)
        self.runtime.connect(deadline_s=90)
        snap = registry_snapshot(self.runtime)
        self.save_snapshot("after_uninstall_restart", snap)
        entry = find_extension(snap, self.extension_id)
        self.rep.check(
            "running", "negative.uninstall_reseeded",
            entry is not None and entry.get("registry_status") == "ENABLED",
            "the next cold start re-seeded the fixture from the command line, "
            "so the device is left in a working state",
            f"the fixture did not come back after the restart: {entry}")
        if args.fixture_refresh and entry is not None:
            self.refresh_fixture()
            nonce = uuid.uuid4().hex
            nav = run_navigation(self.runtime, self.extension_id,
                                 self.base_url, nonce)
            self.save_marker("final", nav)
            self.rep.check(
                "running", "negative.final_state",
                nav.stage == "done",
                "the final state runs the fixture again (stage=done)",
                f"the final state does not run the fixture: "
                f"stage={nav.stage!r} error={nav.error!r}")

    # -- report -------------------------------------------------------------

    def build_report(self, requested: str, started_at: str,
                     finished_at: str) -> dict:
        achieved = self.rep.level_achieved(requested)
        return {
            "schema": "cem.reference-acceptance/2",
            "run_id": self.run_id,
            "started_at": started_at,
            "finished_at": finished_at,
            "level_requested": requested,
            "level_achieved": achieved,
            "result": "pass" if achieved == requested else "fail",
            "device": self.evidence_data.get("device_properties", {}),
            "apk": self.evidence_data.get("apk", {}),
            "fixture": {
                "extension_id": self.extension_id,
                "extension_path": self.evidence_data["extension_path_expected"],
                "hashes": self.evidence_data.get("fixture_hashes", {}),
                "run_id_observed": self.evidence_data.get("run_id_observed"),
            },
            "checks": [c.as_dict() for c in self.rep.checks],
            "evidence": self.evidence_data,
            "notes": self.evidence_data.get("notes", []),
        }

    def write_summary(self, path: Path, report: dict) -> None:
        # The compact summary is meant to be committed. Device model and ABI
        # are identifying enough that the acceptance run keeps them in the
        # full report (under the ignored run directory) and not here; the
        # Android release and the artifact hashes are what a reader needs to
        # judge reproducibility.
        device = report.get("device") or {}
        compact = {
            "schema": "cem.reference-acceptance-summary/1",
            "run_id": report["run_id"],
            "level_requested": report["level_requested"],
            "level_achieved": report["level_achieved"],
            "result": report["result"],
            "device": {"android": device.get("android")},
            "apk_sha256": (report.get("apk") or {}).get("sha256"),
            "fixture": report.get("fixture"),
            "checks": [{"name": c["name"], "status": c["status"],
                        "required": c["required"]}
                       for c in report["checks"]],
        }
        cc.save_json(path, compact)


class _QuietHandler(SimpleHTTPRequestHandler):
    def log_message(self, fmt, *args):  # noqa: A003 - stdlib signature
        pass

    def end_headers(self):
        self.send_header("Cache-Control", "no-store")
        super().end_headers()


# ---------------------------------------------------------------------------
# Entry point
# ---------------------------------------------------------------------------


def parse_args(argv=None):
    p = argparse.ArgumentParser(
        description=__doc__,
        formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--apk", type=Path, default=DEFAULT_APK)
    p.add_argument("--package", default=DEFAULT_PACKAGE)
    p.add_argument("--serial", default=None)
    p.add_argument("--level", choices=LEVELS, default="running")
    p.add_argument("--timeout", type=int, default=120)
    p.add_argument("--repeat", type=int, default=1,
                   help="extra content-script navigations (default 1)")
    p.add_argument("--dry-run", action="store_true")
    p.add_argument("--skip-install", action="store_true")
    p.add_argument("--use-root", action="store_true")
    p.add_argument("--no-fixture-refresh", dest="fixture_refresh",
                   action="store_false")
    p.add_argument("--no-negative-tests", dest="negative_tests",
                   action="store_false")
    p.add_argument("--summary-json", type=Path, default=None)
    p.add_argument("--run-id", default=None)
    p.set_defaults(fixture_refresh=True, negative_tests=True)
    return p.parse_args(argv)


def dry_run(args, serial: str) -> int:
    print("planned acceptance run")
    print(f"  level       : {args.level}")
    print(f"  package     : {args.package}")
    print(f"  apk         : {args.apk} "
          f"({'present' if args.apk.is_file() else 'MISSING'})")
    print(f"  serial      : {serial or '<first device>'}")
    print(f"  install     : {'no (--skip-install)' if args.skip_install else 'yes'}")
    print(f"  flags file  : {FLAGS_CONTENT!r}")
    print(f"  bootstrap   : force-stop, logcat -c, am start -W, wait for "
          f"ChromeTabbedActivity resumed")
    if args.level in ("registered", "running"):
        print(f"  registry    : chrome://extensions-internals/ over CDP; "
              f"expected id {extension_id_for_path(package_data_dir(args.package) + '/' + EXTENSION_SUBDIR)}")
        print(f"  profile     : chrome://version/; must be under "
              f"{args.package}'s private directory")
    if args.level == "running":
        print(f"  fixture     : copy {', '.join(FIXTURE_FILES)} via run-as, "
              f"verify SHA-256, reload through chrome.developerPrivate")
        print("  navigation  : http://127.0.0.1:<port>/index.html?nonce=... "
              "(adb reverse, fresh nonce per navigation)")
        print(f"  negatives   : {'yes' if args.negative_tests else 'no'}")
    print("  evidence    : artifacts/reference-acceptance/runs/<run-id>/")
    return 0


def main(argv=None) -> int:
    args = parse_args(argv)
    if args.dry_run:
        try:
            serial = args.serial or device_serial()
        except EnvError:
            serial = ""
        return dry_run(args, serial)

    try:
        serial = args.serial or device_serial()
    except EnvError as exc:
        cc.error(str(exc))
        # A requested committable summary on an environment failure must not
        # leave the previous run's file in place: it would read as this run's
        # verdict. Record the failure explicitly instead.
        if args.summary_json:
            try:
                cc.save_json(args.summary_json, {
                    "schema": "cem.reference-acceptance-summary/1",
                    "run_id": None,
                    "level_requested": args.level,
                    "level_achieved": "none",
                    "result": "environment",
                    "device": {},
                    "apk_sha256": None,
                    "fixture": None,
                    "checks": [{"name": "environment", "status": "fail",
                                "required": True}],
                })
            except OSError as write_exc:
                cc.warn(f"could not write {args.summary_json}: {write_exc}")
        return 2
    cc.info(f"device: {serial}")
    run_id = args.run_id or (time.strftime("%Y%m%dT%H%M%SZ", time.gmtime())
                             + "-" + uuid.uuid4().hex[:6])
    evidence = evidence_dir_for(run_id)
    started_at = cc.timestamp()
    run = AcceptRun(args, serial, run_id, evidence)
    exit_code = 0
    try:
        run.evidence_data["device_properties"] = device_facts(serial)
        if not args.skip_install:
            if not args.apk.is_file():
                raise EnvError(f"APK not found: {args.apk}")
            run.evidence_data["apk"] = {
                "path": cc.rel(args.apk),
                "sha256": cc.sha256_file(args.apk),
                "size": args.apk.stat().st_size,
                "badging": apk_badging(args.apk),
            }
            install(serial, args.apk)
            run.evidence_data["apk"]["installed_sha256"] = installed_apk_sha(
                serial, args.package)
        else:
            run.evidence_data["apk"] = {
                "path": cc.rel(args.apk),
                "sha256": cc.sha256_file(args.apk) if args.apk.is_file() else None,
                "size": args.apk.stat().st_size if args.apk.is_file() else None,
                "installed_sha256": installed_apk_sha(serial, args.package),
            }
            if not args.apk.is_file():
                run.evidence_data.setdefault("notes", []).append(
                    "--skip-install with the APK absent: the local artifact "
                    "hash is not recorded")
        installed = adb_shell(serial, f"pm path {args.package}")
        if not installed.stdout.strip():
            raise EnvError(f"{args.package} is not installed; run without "
                           "--skip-install")
        if args.use_root:
            if adb_shell(serial, "id").stdout.find("uid=0(root)") < 0:
                raise EnvError("--use-root was passed but adbd is not root")
        prepare_device(serial)
        write_flags(serial, args.package, use_root=args.use_root)
        start_browser(serial, args.package, timeout=args.timeout)
        seeded_ok = run.phase_seeded()
        if not seeded_ok and args.level != "seeded":
            for level in LEVELS[1: LEVELS.index(args.level) + 1]:
                run.rep.skipped(
                    level, f"{level}.skipped",
                    "seeded level failed; higher levels were not attempted")
            raise cc.CemError("seeded level not achieved")
        if args.level in ("registered", "running"):
            run.runtime = Runtime(serial, args.package)
            run.runtime.connect(deadline_s=90)
            registered_ok = run.phase_registered()
            if not registered_ok and args.level == "running":
                run.rep.skipped(
                    "running", "running.skipped",
                    "registered level failed; the running level was not "
                    "attempted")
                raise cc.CemError("registered level not achieved")
            if args.level == "running":
                run.phase_running()
    except EnvError as exc:
        cc.error(str(exc))
        run.rep.failed(args.level, f"{args.level}.environment",
                       str(exc), required=True)
        exit_code = 2
    except (cc.CemError, cdp.CDPError, OSError) as exc:
        cc.error(str(exc))
        run.rep.failed(args.level, f"{args.level}.fatal", str(exc))
        exit_code = 1
    finally:
        try:
            if run.runtime is not None:
                run.runtime.close()
            run.stop_http()
        except Exception:
            pass
        finished_at = cc.timestamp()
        report = run.build_report(args.level, started_at, finished_at)
        for name, cmd in (
                ("logcat-chromium.txt", ("logcat", "-d", "-s", "chromium")),
                ("logcat-full-tail.txt", ("logcat", "-d", "-t", "4000"))):
            try:
                text = adb(*cmd, serial=serial, check=False, timeout=60).stdout
            except (subprocess.SubprocessError, OSError):
                text = ""
            (evidence / name).write_text(text, encoding="utf-8", newline="\n")
        cc.save_json(evidence / "report.json", report)
        if args.summary_json:
            run.write_summary(args.summary_json, report)
        achieved = report["level_achieved"]
        print()
        print(f"requested level: {args.level}")
        print(f"level achieved : {achieved}")
        print(f"evidence       : {cc.rel(evidence)}")
        desired = LEVELS.index(args.level)
        got = LEVELS.index(achieved) if achieved in LEVELS else -1
        if exit_code == 0 and got < desired:
            exit_code = 1
        if exit_code == 0:
            cc.ok(f"acceptance level '{args.level}' achieved")
        else:
            cc.error(f"acceptance level '{args.level}' NOT achieved "
                     f"(reached: {achieved})")
    return exit_code


if __name__ == "__main__":
    raise SystemExit(main())
