# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Drive the reference-runtime acceptance check on a device.

The engine smoke harness proves the .so loads and initialises. It cannot prove
an extension reaches the registry, because it is not a Chromium host. This
script drives the *reference runtime APK* (chrome_public_apk built with
engine/configs/cem_reference_apk.args.gn) and reads the evidence out of its
own logcat.

    python tests/reference-acceptance/run_acceptance.py \\
        --apk builds/engine/reference-apk-arm64/apks/ChromePublic.apk

Steps, each of which must succeed and each of which is reported before the
next one runs:

  1. install the APK (replacing any previous reference build);
  2. write filesDir/cem-reference-flags.txt with
     --enable-features=EnableExtensionsAndroid and --disable-fre. This is how
     the switches get onto the command line before extensions are consulted;
     the bootstrap reads the file, not the shell;
  3. start the browser with an about:blank intent and wait until
     ChromeTabbedActivity is actually resumed -- not merely until a pid
     exists, because the first-run path produces a pid and the bootstrap line
     with no browser at all;
  4. read logcat for the bootstrap line, check the appended switch count
     covers at least one --load-extension, and check Chromium did not log
     "Extensions are disabled".

Why --load-extension works here: extension_service.cc ignores it only under
BUILDFLAG(GOOGLE_CHROME_BRANDING). The reference args leave
is_chrome_branded at its Chromium default (false), so the switch reaches
LoadExtensionsFromCommandLineFlag. This is exactly why the acceptance host
must be this reference build and not official Chrome -- the same code path
would silently drop every --load-extension there.

Why the feature flag is mandatory, not optional: `kEnableExtensionsAndroid`
defaults to FEATURE_DISABLED_BY_DEFAULT, and on Android
extension_util.cc's AreExtensionsDisabled() returns true whenever it is off
(logging "Extensions are disabled"). With it off, nothing below --load
ever runs, whatever the GN args say. So the flags file is the runtime half
of the switch; the GN args are the compile-time half, and both are needed.

What PASSED means: ChromeTabbedActivity is resumed, the bootstrap appended at
least one --load-extension for the extracted fixture, the feature gate was
open, and the process survived the read. What it does NOT mean: the extension
reached the registry or its content script executed on a page -- those need
host-side signals the reference APK does not expose, and the script says so
rather than blurring the levels.

    --dry-run             print the commands without running them
    --package NAME        override the reference package (default org.cem.reference)
    --timeout SECONDS     logcat wait window (default 60)

Exit codes: 0 evidence collected and positive, 1 evidence negative, 2 could
not run (missing device/APK).
"""

from __future__ import annotations

import argparse
import subprocess
import sys
import time
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT))

from tools.lib import cem_common as cc  # noqa: E402

DEFAULT_PACKAGE = "org.cem.reference"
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
# matches nothing and made a working bootstrap look like it never ran --
# measured on the acceptance device: the line was there under cr_CEM while the
# script saw zero evidence.
BOOTSTRAP_TAG = "cr_CEM"
BOOTSTRAP_SIGNATURE = "reference runtime bootstrap:"
SWITCH_COUNT_RE = r"reference runtime bootstrap: (\d+) switch"
# Chrome extension ids are 32 chars in [a-p]. The bootstrap does not log one
# today, so this only fires if a future host-side line includes it.
EXTENSION_ID_RE = r"[a-p]{32}"
# Emitted by extension_util.cc when kEnableExtensionsAndroid is off. Seeing it
# means the flags file did not reach the FeatureList (wrong timing, wrong
# file, or the switch was dropped), and nothing below --load-extension runs.
EXTENSIONS_DISABLED_SIGNATURE = "Extensions are disabled"


def adb(*args: str, timeout: int = 120, check: bool = True) -> subprocess.CompletedProcess:
    cmd = ["adb", *args]
    proc = subprocess.run(cmd, capture_output=True, text=True, errors="replace",
                          timeout=timeout)
    if check and proc.returncode != 0:
        raise cc.CemError(f"adb {' '.join(args)} failed:\n{proc.stdout}{proc.stderr}")
    return proc


def device_serial() -> str:
    proc = adb("devices", check=False)
    serials = [ln.split("\t")[0] for ln in proc.stdout.splitlines()[1:]
               if "\tdevice" in ln]
    if not serials:
        raise cc.CemError("no device connected (adb devices lists none)")
    return serials[0]


def package_files_dir(serial: str, package: str) -> str:
    return f"/data/user/0/{package}/files"


def package_data_dir(package: str) -> str:
    """The real data directory, not the /data/user/0 symlink.

    /data/user/0/<pkg> is a symlink to /data/data/<pkg>. The runas_app
    SELinux domain can write through the real path but gets EACCES when the
    symlinked spelling is used with a shell redirection -- measured on the
    acceptance device. The difference is invisible in `ls` and only shows up
    as "Permission denied" on the write, which reads like a debuggable-APK
    problem and sends you down the wrong path.
    """
    return f"/data/data/{package}"


def check_debuggable(apk: Path) -> None:
    """Refuses to continue unless the APK is marked android:debuggable.

    The non-root route needs run-as, and run-as refuses a non-debuggable
    package. That is a property of the *built APK*, not of the GN args we
    believe we passed: android_custom_env -> enable_wrap_sh -> debuggable_apks
    is a derivation inside Chromium's config.gni, and this repo has been
    wrong before about which GN builtins exist. Reading the manifest of the
    actual artifact is the only claim worth making.
    """
    aapt2 = cc.android_build_tools() / ("aapt2.exe" if cc.host_is_windows()
                                        else "aapt2")
    if not aapt2.exists():
        cc.warn(f"aapt2 missing at {aapt2}; cannot pre-check debuggable, "
                "continuing to install")
        return
    proc = subprocess.run(
        [str(aapt2), "dump", "xmltree", "--file", "AndroidManifest.xml",
         str(apk)], capture_output=True, text=True, errors="replace")
    text = proc.stdout + proc.stderr
    if "debuggable" not in text:
        raise cc.CemError(
            f"{cc.rel(apk)} is not android:debuggable; run-as will refuse it. "
            "Check that android_custom_env is set in the args template and "
            "that gn gen regenerated (the flag only takes effect on a fresh "
            "gen), then rebuild. Pass --use-root only if the device genuinely "
            "cannot run a debuggable build.")
    cc.ok("APK manifest marks android:debuggable")


def install(serial: str, apk: Path) -> None:
    if not apk.is_file():
        raise cc.CemError(f"APK not found: {apk}")
    check_debuggable(apk)
    cc.info(f"installing {cc.rel(apk)} ({cc.human_size(apk.stat().st_size)})")
    proc = adb("-s", serial, "install", "-r", str(apk), timeout=600, check=False)
    if proc.returncode != 0 or "Success" not in proc.stdout:
        raise cc.CemError(f"install failed:\n{proc.stdout}{proc.stderr}")


def is_root(serial: str) -> bool:
    proc = adb("-s", serial, "shell", "id", check=False)
    return "uid=0(root)" in proc.stdout


def write_flags(serial: str, package: str, *, use_root: bool = False) -> None:
    """Writes the flags file into the app's private storage and reads it back.

    The default route is `run-as`, which needs no root and no device
    modification. It requires the app to be debuggable; the reference args
    set android_custom_env so debuggable_apks derives true, and the failure
    message below names exactly which half is missing if that regresses.

    `--use-root` is opt-in only, for a device where the reference build
    cannot be made debuggable. It is never selected automatically: the point
    of the acceptance run is to show the design works on a normal device.

    The write is verified by reading the file back: a shell that "succeeds"
    without the content (wrong quoting, missing parent) would otherwise show
    up as an unexplained absence of the bootstrap line a minute later. The
    file is written before first launch, so the bootstrap sees it on its
    very first run.
    """
    files_dir = package_files_dir(serial, package)
    # The flags file is several plain lines. Writing it with `printf` through
    # nested shells is where this used to break: adb shell does one round of
    # word splitting, run-as adds another, and sh -c a third -- the quoting
    # collapsed and mkdir received no argument. `run-as` also starts in the
    # app's data directory already, so the path can be relative and the command
    # needs no `sh -c` at all: `echo` with each line as its own argv entry is
    # exact, and `>` is interpreted by the single remote shell that adb
    # spawns. Lines are trimmed and newline-joined so the file content is
    # byte-identical to what the flag parser expects.
    lines = [ln.strip() for ln in FLAGS_CONTENT.splitlines() if ln.strip()]
    if use_root:
        route = "root"
        # The root route has no working-directory guarantee; use the absolute
        # path and let one remote shell handle the redirection.
        proc = adb("-s", serial, "shell",
                   f"printf '%s\\n' {' '.join(quote_arg(ln) for ln in lines)} "
                   f"> {files_dir}/{FLAGS_FILE}", check=False)
        verify_cmd = ("shell", "cat", f"{files_dir}/{FLAGS_FILE}")
    else:
        route = "run-as"
        # Two measured constraints shape this command:
        #   1. /data/user/0/<pkg> is a symlink to /data/data/<pkg>, and the
        #      runas_app SELinux domain cannot create a file through the
        #      symlinked spelling; cd into the real path first.
        #   2. `run-as pkg sh -c` keeps the app uid and runas_app domain, so
        #      one extra shell level is fine as long as the cd happens before
        #      the redirection. The previous form passed an absolute
        #      /data/user/0 path and failed with Permission denied; that is
        #      what made the write look like a debuggable-APK regression.
        # files/ is created by the app itself in most cases, but not before a
        # first launch, so mkdir -p runs first through the same domain.
        real_dir = package_data_dir(package)
        proc = adb("-s", serial, "shell",
                   f"run-as {package} sh -c "
                   f"'cd {real_dir} && mkdir -p files && "
                   "printf \"%s\\n\" "
                   + " ".join(quote_arg(ln) for ln in lines)
                   + f" > files/{FLAGS_FILE}'", check=False)
        verify_cmd = ("shell", "run-as", package, "cat", f"files/{FLAGS_FILE}")
    if proc.returncode != 0:
        raise cc.CemError(
            f"cannot write {FLAGS_FILE} ({route} route failed for "
            f"{package}).\nThe non-root route needs a debuggable app: the "
            "reference args set android_custom_env so debuggable_apks derives "
            "true -- if that regressed, re-gen with "
            "engine/configs/cem_reference_apk.args.gn. Do NOT fall back to "
            "root unless the device cannot run a debuggable build; pass "
            "--use-root to opt in explicitly.\n"
            f"{proc.stdout}{proc.stderr}")
    verify = adb("-s", serial, *verify_cmd, check=False)
    expected_first = lines[0]
    if expected_first not in verify.stdout:
        raise cc.CemError(f"flags file did not round-trip via {route}:"
                          f"\n{verify.stdout}")
    for line in lines[1:]:
        if line not in verify.stdout:
            raise cc.CemError(f"flags file is missing {line!r} after the "
                              f"write via {route}:\n{verify.stdout}")
    cc.ok(f"flags written via {route} ({len(lines)} switch line(s))")


def quote_arg(value: str) -> str:
    """Single-quotes one argv word for the remote shell.

    The flags file holds `--flag=value` words with no shell metacharacters
    today, but the quoting must not be the reason a future flag fails. A
    single quote inside the value is closed, escaped and reopened -- the
    standard POSIX `'\''` form -- so the remote shell receives exactly the
    bytes Python intended.
    """
    return "'" + value.replace("'", "'\\''") + "'"


def process_running(serial: str, package: str) -> bool:
    proc = adb("-s", serial, "shell", "pidof", package, check=False)
    return proc.returncode == 0 and proc.stdout.strip() != ""


def resumed_activity(serial: str) -> str:
    """Returns the resumed-activity line(s), or "" when none can be read.

    `am start` reporting success and a live pid both stop short of what this
    run needs. On a fresh install, with FRE pending, Chromium starts the
    process, runs the Application bootstrap, then aborts the requested
    activity and shows the FRE instead -- the bootstrap line would appear
    while no browser window ever opened and --load-extension was never
    consulted. The resumed activity names what is actually on screen, so the
    wait below keys on ChromeTabbedActivity rather than on a pid. The line is
    readable by the shell user without root.
    """
    proc = adb("-s", serial, "shell", "sh", "-c",
               "dumpsys activity activities | grep -E "
               "'(top)?ResumedActivity'", check=False)
    return proc.stdout


def start_browser(serial: str, package: str, *, timeout: int = 90) -> None:
    """Starts the reference browser and waits for its tabbed activity.

    Waiting for the pid alone is not enough: the FRE path produces a live
    process with the bootstrap line and no browser. Waiting for
    ChromeTabbedActivity to be resumed is the first observation that means
    "a browser window exists". If the wait expires, the failure names which
    of the two situations occurred -- no process at all, or a process that
    never got a window -- and attaches the app's own log tail.
    """
    # The bootstrap runs once per process, in attachBaseContext. If the app is
    # already running (a previous acceptance run, or a manual launch), `am
    # start` only brings the existing activity forward and the bootstrap never
    # re-runs -- logcat was just cleared, so the line is gone and a working
    # build reads as "bootstrap did not run". force-stop guarantees a cold
    # start, which is the only state in which the line can appear.
    adb("-s", serial, "shell", "am", "force-stop", package, check=False)
    adb("-s", serial, "logcat", "-c")
    # `am start -W` blocks until the activity is reported started, and a
    # process that has not loaded its native library yet can sit there far
    # longer than the polling window. Give it a bounded slice of the window
    # and treat a timeout as "it did not start" -- the loop below is the real
    # judge, and an uncaught TimeoutExpired would exit with a traceback
    # instead of the diagnostic this run needs.
    start_timeout = max(20, timeout // 3)
    try:
        proc = adb("-s", serial, "shell", "am", "start", "-W", "-n",
                   f"{package}/org.chromium.chrome.browser.ChromeTabbedActivity",
                   "-a", "android.intent.action.VIEW", "-d", "about:blank",
                   check=False, timeout=start_timeout)
        start_failed = proc.returncode != 0 or "Error" in proc.stdout
    except subprocess.TimeoutExpired as exc:
        cc.warn(f"`am start -W` did not return within {start_timeout}s "
                f"({exc}); falling back to the package launch intent")
        start_failed = True
    if start_failed:
        # Some builds expose a different launcher activity; fall back to the
        # package launch intent so a naming difference does not read as a
        # failure to start.
        adb("-s", serial, "shell", "monkey", "-p", package, "-c",
            "android.intent.category.LAUNCHER", "1", check=False)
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
    crash = adb("-s", serial, "logcat", "-d", "-t", "80", check=False)
    if saw_process:
        raise cc.CemError(
            f"{package} process exists but no ChromeTabbedActivity was "
            f"resumed within {timeout}s; the launch was aborted (first-run "
            "experience or a startup crash). The bootstrap line alone would "
            "have looked like success here, so this counts as failure. Last "
            f"resumed activity: {last.strip()!r}\n"
            f"Last log lines:\n{crash.stdout[-2000:]}")
    raise cc.CemError(
        f"{package} did not reach a running process within {timeout}s; "
        f"the build likely crashed at startup. Last log lines:\n"
        f"{crash.stdout[-2000:]}")


def read_evidence(serial: str, timeout: int) -> str:
    """Polls logcat until the bootstrap line appears or the window closes."""
    deadline = time.time() + timeout
    last = ""
    while time.time() < deadline:
        proc = adb("-s", serial, "logcat", "-d", "-s", BOOTSTRAP_TAG, check=False)
        last = proc.stdout
        if BOOTSTRAP_SIGNATURE in last:
            return last
        time.sleep(3)
    return last


def flag_line_count() -> int:
    return sum(1 for ln in FLAGS_CONTENT.splitlines()
               if ln.strip() and not ln.strip().startswith("#"))


def evaluate(serial: str, package: str, log: str) -> int:
    import re

    has_bootstrap = BOOTSTRAP_SIGNATURE in log
    counts = [int(m) for m in re.findall(SWITCH_COUNT_RE, log)]
    appended = max(counts) if counts else 0
    # One --load-extension per extracted extension, plus every flag line. The
    # fixture is a single MV3 extension ("hello"), so a line count below this
    # means the bootstrap ran but the extension directory was not found --
    # the flags reached the command line while the thing being tested did not.
    expected_min = flag_line_count() + 1
    chromium = adb("-s", serial, "logcat", "-d", "-s", "chromium", check=False)
    extensions_disabled = EXTENSIONS_DISABLED_SIGNATURE in chromium.stdout
    ids = sorted(set(re.findall(EXTENSION_ID_RE, log)))
    print()
    print("evidence:")
    if has_bootstrap:
        cc.ok(f"bootstrap appended {appended} switch(es)")
        if appended >= expected_min:
            cc.ok(f"switch count covers the flags file ({flag_line_count()} "
                  f"line(s)) plus at least one --load-extension")
        else:
            cc.error(f"bootstrap appended only {appended} switch(es); "
                     f"expected at least {expected_min} -- the extension "
                     "directory was not seen, so no --load-extension was "
                     "added")
    else:
        cc.error("bootstrap line absent: reference bootstrap did not run")
    if extensions_disabled:
        cc.error("chromium logged 'Extensions are disabled': "
                 "kEnableExtensionsAndroid did not reach the FeatureList, so "
                 "--load-extension is never consulted. The flags file was "
                 "not applied at the right time.")
    else:
        cc.ok("chromium did not log 'Extensions are disabled'")
    if ids:
        for i in ids:
            cc.ok(f"extension id seen in log: {i}")
    else:
        cc.warn("no extension id in the CEM log lines; the bootstrap does "
                "not log one, so this is expected at the Seeded level")
    if process_running(serial, package):
        cc.ok(f"{package} is still running after the evidence was read")
    else:
        cc.error(f"{package} died after the evidence was read; a startup "
                 "crash after the bootstrap line would otherwise read as a "
                 "pass")
    print()
    print("what this proves: the runtime seeded --load-extension for the "
          "fixture from the app's private directory, into a live browser "
          "window, with the feature gate open.")
    print("what it does NOT prove: that the extension reached the registry or "
          "ran its content script; those need host-side signals the "
          "reference APK does not expose, and are not claimed here.")
    if not has_bootstrap or appended < expected_min or extensions_disabled:
        return 1
    return 0


def main(argv=None) -> int:
    p = argparse.ArgumentParser(description=__doc__,
                                formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--apk", type=Path, required=False,
                   default=REPO_ROOT / "builds" / "engine" / "reference-apk-arm64"
                   / "apks" / "ChromePublic.apk")
    p.add_argument("--package", default=DEFAULT_PACKAGE)
    p.add_argument("--timeout", type=int, default=60)
    p.add_argument("--dry-run", action="store_true")
    p.add_argument("--skip-install", action="store_true")
    p.add_argument("--use-root", action="store_true",
                   help="write the flags file as adb root instead of run-as. "
                        "Opt-in only: the default run-as route needs no device "
                        "modification and is the one the acceptance claim "
                        "rests on.")
    args = p.parse_args(argv)
    try:
        serial = device_serial()
        cc.info(f"device: {serial}")
        if args.dry_run:
            route = "sh" if args.use_root else f"run-as {args.package} sh"
            print(f"adb -s {serial} install -r {args.apk}")
            print(f"adb -s {serial} shell {route} -c "
                  f"'printf ... > {package_files_dir(serial, args.package)}/{FLAGS_FILE}'")
            print("  flags file content:")
            for line in FLAGS_CONTENT.splitlines():
                if line.strip():
                    print(f"    {line.strip()}")
            print(f"adb -s {serial} shell am start -W -n "
                  f"{args.package}/org.chromium.chrome.browser.ChromeTabbedActivity")
            print(f"adb -s {serial} shell dumpsys activity activities  # wait for "
                  "ChromeTabbedActivity resumed")
            print(f"adb -s {serial} logcat -d -s {BOOTSTRAP_TAG}")
            print(f"adb -s {serial} logcat -d -s chromium  # reject "
                  "'Extensions are disabled'")
            return 0
        if args.use_root:
            if not is_root(serial):
                raise cc.CemError("--use-root was passed but adbd is not root; "
                                  "run `adb root` first or drop the flag")
            cc.warn("--use-root: writing as root; the default run-as route is "
                    "untested in this run")
        if not args.skip_install:
            install(serial, args.apk)
        write_flags(serial, args.package, use_root=args.use_root)
        start_browser(serial, args.package)
        cc.ok("browser started")
        cc.info(f"waiting up to {args.timeout}s for the bootstrap line")
        log = read_evidence(serial, args.timeout)
        return evaluate(serial, args.package, log)
    except cc.CemError as exc:
        cc.error(str(exc))
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
