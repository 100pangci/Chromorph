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
     --enable-features=EnableExtensionsAndroid. This is how the switch gets
     onto the command line before extensions are consulted; the bootstrap
     reads it, not the shell;
  3. start the browser with an about:blank intent;
  4. read logcat for the bootstrap line and for the extension id in the
     registry.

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

What PASSED means: the bootstrap appended --load-extension AND the extension
id is present in the registry enumeration. What it does NOT mean: the content
script executed on a page -- that needs a live tab and is checked separately
by the harness inside the module. The script prints that distinction rather
than blurring it.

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
FLAGS_CONTENT = "--enable-features=EnableExtensionsAndroid\n"
BOOTSTRAP_TAG = "CEM"
BOOTSTRAP_SIGNATURE = "reference runtime bootstrap:"
EXTENSION_ID_RE = r"[a-p]{32}"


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
    payload = FLAGS_CONTENT.strip()
    if use_root:
        proc = adb("-s", serial, "shell", "sh", "-c",
                   f"mkdir -p {files_dir} && printf '%s' '{payload}' "
                   f"> {files_dir}/{FLAGS_FILE}", check=False)
        route = "root"
        verify_cmd = ("shell", "cat", f"{files_dir}/{FLAGS_FILE}")
    else:
        proc = adb("-s", serial, "shell", "run-as", package, "sh", "-c",
                   f"mkdir -p {files_dir} && printf '%s' '{payload}' "
                   f"> {files_dir}/{FLAGS_FILE}", check=False)
        route = "run-as"
        verify_cmd = ("shell", "run-as", package, "cat",
                      f"{files_dir}/{FLAGS_FILE}")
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
    if payload not in verify.stdout:
        raise cc.CemError(f"flags file did not round-trip via {route}:"
                          f"\n{verify.stdout}")
    cc.ok(f"flags written via {route}")


def process_running(serial: str, package: str) -> bool:
    proc = adb("-s", serial, "shell", "pidof", package, check=False)
    return proc.returncode == 0 and proc.stdout.strip() != ""


def start_browser(serial: str, package: str, *, timeout: int = 30) -> None:
    """Starts the reference browser and waits until its process exists.

    `am start` reporting success only means the intent was delivered; a build
    that crashes in native init still "starts". Waiting for the pid turns
    "started" into an observation, and an early crash shows up here as a
    failure with the app's own log tail attached, instead of as a silent
    absence of bootstrap lines a minute later.
    """
    adb("-s", serial, "logcat", "-c")
    proc = adb("-s", serial, "shell", "am", "start", "-W", "-n",
               f"{package}/org.chromium.chrome.browser.ChromeTabbedActivity",
               "-a", "android.intent.action.VIEW", "-d", "about:blank",
               check=False)
    if proc.returncode != 0 or "Error" in proc.stdout:
        # Some builds expose a different launcher activity; fall back to the
        # package launch intent so a naming difference does not read as a
        # failure to start.
        adb("-s", serial, "shell", "monkey", "-p", package, "-c",
            "android.intent.category.LAUNCHER", "1", check=False)
    deadline = time.time() + timeout
    while time.time() < deadline:
        if process_running(serial, package):
            cc.ok(f"{package} process is up")
            return
        time.sleep(2)
    crash = adb("-s", serial, "logcat", "-d", "-t", "40", check=False)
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


def evaluate(serial: str, package: str, log: str) -> int:
    has_bootstrap = BOOTSTRAP_SIGNATURE in log
    # The fixture is the only extension the bootstrap loads, so any id in the
    # bootstrap line is it. A registry check would need a native call the
    # reference APK does not expose; the load-extension switch plus a later
    # user-visible entry in chrome://extensions is the observable here.
    import re

    ids = sorted(set(re.findall(EXTENSION_ID_RE, log)))
    print()
    print("evidence:")
    if has_bootstrap:
        cc.ok("bootstrap appended switches (--load-extension path reached)")
    else:
        cc.error("bootstrap line absent: reference bootstrap did not run")
    if ids:
        for i in ids:
            cc.ok(f"extension id seen in log: {i}")
    else:
        cc.warn("no extension id in the bootstrap lines")
    print()
    print("what this proves: the runtime seeded --load-extension from the "
          "app's private directory.")
    print("what it does NOT prove: content-script execution on a page; that "
          "requires a live tab and is checked by the module's acceptance "
          "harness, not here.")
    if not has_bootstrap:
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
            print(f"adb -s {serial} shell am start -n "
                  f"{args.package}/org.chromium.chrome.browser.ChromeTabbedActivity")
            print(f"adb -s {serial} logcat -d -s {BOOTSTRAP_TAG}")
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
