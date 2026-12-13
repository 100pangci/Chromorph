#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""G6 acceptance: upstream extension action buttons and badges in the toolbar.

The loader appends manifest action buttons next to the upstream extensions
entry inside the host's ``toolbar_buttons`` strip. Each button's icon comes
from the runtime's real ``ExtensionActionIconFactory``; badge text/colors come
from the runtime's real ``ExtensionAction``. The test fixture's worker sets a
badge at startup and changes it from ``action.onClicked``, so the run proves
both the data path and the live refresh.

Sequence:

  * the runtime profile is reset so the fresh-profile pin-by-default policy
    applies to this run;
  * the acceptance driver installs the fixture and waits with the engine
    session open;
  * Chrome starts and the loader injects the action button;
  * the accessibility tree exposes the button by its action title and the
    badge text by its own content description;
  * tapping the button dispatches ``action.onClicked`` through the runtime and
    the worker writes ``g6_action_clicks`` to ``chrome.storage.local``;
  * the worker's badge update becomes visible without reopening Chrome;
  * the cleanup activity uninstalls the fixture.

Evidence: driver reports, screenshot, full logcat, and a JSON summary. The
run force-stops the driver, Chrome and the runtime, then locks the screen.

    python tests/official-chrome-acceptance/run_g6_action_badge.py

The device must be awake and unlocked with an acceptance runtime (the ACL
admits ``dev.cem.ipcdriver``) and the rebuilt LSPosed module installed.
"""

from __future__ import annotations

import argparse
import datetime
import json
import re
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import cem_device as cd  # noqa: E402

REPO_ROOT = cd.REPO_ROOT
MODULE_PACKAGE = "org.cem.loader"
DRIVER_PACKAGE = "dev.cem.ipcdriver"
DRIVER_ACTIVITY = DRIVER_PACKAGE + "/.ActionBadgeActivity"
CLEANUP_ACTIVITY = DRIVER_PACKAGE + "/.ActionBadgeCleanupActivity"
DRIVER_FILES = f"/data/user/0/{DRIVER_PACKAGE}/files"
DRIVER_APK = REPO_ROOT / "builds/tests/ipc-driver/ipc-driver-debug.apk"
REPORT_NAME = "g6-report-action-badge.json"
CLEANUP_REPORT_NAME = "g6-report-action-badge-cleanup.json"
SCHEMA = "cem.ipcdriver-g6-action/1"
CLEANUP_SCHEMA = "cem.ipcdriver-g6-action-cleanup/1"
ACTION_TITLE = "CEM Action Badge Fixture"
# The driver logs under its own tag; without it every wait on a CEMDRIVER
# marker would time out even though the phase succeeded.
LOG_TAGS = "CEM CEMEngine CEMDRIVER"


def read_remote(serial: str, path: str) -> str | None:
    proc = cd.su(serial, f"cat {path}")
    if proc.returncode != 0:
        return None
    return proc.stdout


def clear_remote(serial: str, path: str) -> None:
    cd.su(serial, f"rm -f {path}")


def install_driver(serial: str, apk: Path) -> str:
    if not apk.is_file():
        raise cd.ProbeError(
            f"driver APK missing at {apk}; build it with "
            "python tests/ipc-driver/build_driver_apk.py")
    proc = cd.adb(serial, ["install", "-r", str(apk)], check=False,
                  timeout=180)
    if proc.returncode != 0 or "Success" not in proc.stdout:
        raise cd.ProbeError(
            f"cannot install the driver: {proc.stdout}\n{proc.stderr}")
    return proc.stdout.strip().splitlines()[-1]


def start_activity(serial: str, activity: str) -> None:
    proc = cd.su(serial, f"am start -W -n {activity}")
    if proc.returncode != 0 or "Error" in proc.stdout:
        raise cd.ProbeError(
            f"cannot start {activity}: {proc.stdout}\n{proc.stderr}")


def wait_report(serial: str, name: str, schema: str, previous: str | None,
                timeout: float) -> dict:
    path = f"{DRIVER_FILES}/{name}"
    deadline = time.time() + timeout
    last = ""
    while time.time() < deadline:
        text = read_remote(serial, path)
        if text is not None and text.strip() and text != previous:
            try:
                report = json.loads(text)
            except json.JSONDecodeError:
                last = text
                time.sleep(0.5)
                continue
            if isinstance(report, dict) and report.get("schema") == schema:
                return report
        time.sleep(0.5)
    raise cd.ProbeError(
        f"timed out waiting for {path}; last content: {last[:400]!r}")


def wait_log(serial: str, needle: str, timeout: float,
             previous_len: int = 0) -> str:
    deadline = time.time() + timeout
    last = ""
    while time.time() < deadline:
        text = cd.logcat(serial, LOG_TAGS)
        tail = text[previous_len:] if len(text) >= previous_len else text
        if needle in tail:
            return tail
        last = tail
        time.sleep(0.4)
    raise cd.ProbeError(
        f"timed out waiting for log {needle!r}; tail={last[-400:]!r}")


def find_node(xml: str, *, content_desc: str | None = None,
              text: str | None = None) -> dict | None:
    for node in cd._nodes(xml):
        if content_desc is not None and node.get("content-desc", "") == content_desc:
            return node
        if text is not None and node.get("text", "") == text:
            return node
    return None


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", default=None)
    parser.add_argument("--json", default=str(
        REPO_ROOT / "artifacts" / "official-chrome-g6-action-badge.json"))
    parser.add_argument("--screenshot", default=str(
        REPO_ROOT / "artifacts" / "official-chrome-g6-action-badge.png"))
    parser.add_argument("--logcat", default=str(
        REPO_ROOT / "artifacts" / "official-chrome-g6-action-badge-logcat.txt"))
    args = parser.parse_args()

    serial = cd.device_serial(args.serial)
    report: dict = {
        "schema": "cem.official-chrome-g6-action-badge/1",
        "serial": serial,
        "run_id": datetime.datetime.now(datetime.timezone.utc)
        .strftime("%Y%m%dT%H%M%SZ"),
        "checks": [],
        "failed": 0,
    }
    log_text = ""
    screenshot_saved = False
    fixture_id = None

    def add(name: str, ok: bool, detail: str) -> None:
        report["checks"].append({"check": name, "pass": bool(ok), "detail": detail})
        if not ok:
            report["failed"] += 1
        print(("PASS " if ok else "FAIL ") + name + " — " + detail)

    try:
        cd.require_unlocked(serial)
        for package, label in ((MODULE_PACKAGE, "loader module"),
                               (cd.ENGINE_PACKAGE, "extension runtime")):
            if not cd.package_installed(serial, package):
                add("prerequisite-" + label.replace(" ", "-"), False,
                    package + " is not installed")
                raise cd.ProbeError(package + " is not installed")

        install_line = install_driver(serial, DRIVER_APK)
        add("driver-installed", True, install_line)

        cd.force_stop(serial, cd.CHROME_PACKAGE)
        cd.force_stop(serial, cd.ENGINE_PACKAGE)
        cd.su(serial, f"am force-stop {DRIVER_PACKAGE}")
        # The runtime profile persists the chrome://extensions "pin new
        # extensions by default" switch. A switch turned off in an earlier
        # session would keep this run's freshly installed fixture out of the
        # toolbar even though install-time pinning itself is correct. Reset the
        # profile so the run starts from the fresh-profile state where
        # extensions.pinned_by_default takes its registered default of true.
        reset = cd.su(serial, f"pm clear {cd.ENGINE_PACKAGE}")
        reset_ok = reset.returncode == 0 and "Success" in reset.stdout
        add("profile-reset", reset_ok,
            (reset.stdout or reset.stderr).strip()[-200:])
        if not reset_ok:
            raise cd.ProbeError(
                "cannot reset the extension runtime profile: "
                + (reset.stdout or reset.stderr)[:400])
        clear_remote(serial, f"{DRIVER_FILES}/{REPORT_NAME}")
        clear_remote(serial, f"{DRIVER_FILES}/{CLEANUP_REPORT_NAME}")
        cd.logcat_clear(serial)

        # Earlier failed runs leave their fixture installed; every one of them
        # declares the same action title, so a stale button would be
        # indistinguishable from the fixture under test and could consume the
        # toolbar's action slots. Remove them through the real uninstall API
        # before installing this run's fixture.
        start_activity(serial, CLEANUP_ACTIVITY)
        preclean = wait_report(serial, CLEANUP_REPORT_NAME, CLEANUP_SCHEMA,
                               None, 90)
        add("fixture-preclean", bool(preclean.get("ok")),
            "preclean ok=" + str(preclean.get("ok"))
            + " removed=" + str(preclean.get("removed")))
        # The post-test cleanup must produce a fresh report, not read this one.
        clear_remote(serial, f"{DRIVER_FILES}/{CLEANUP_REPORT_NAME}")
        if not preclean.get("ok"):
            raise cd.ProbeError(
                "cannot remove leftover action/badge fixtures: "
                + json.dumps(preclean, ensure_ascii=False)[:400])

        # The driver installs the fixture, then waits for the toolbar click.
        start_activity(serial, DRIVER_ACTIVITY)
        log_text = wait_log(serial, "CEMDRIVER action badge ready", 90)
        ready = next((line for line in log_text.splitlines()
                      if "CEMDRIVER action badge ready" in line), "")
        match = re.search(r"id=(\S+) text=(\S+) icon=(\w+)", ready)
        if match:
            fixture_id = match.group(1)
        add("fixture-badge-ready",
            bool(match) and match.group(2) == "G6" and match.group(3) == "true",
            ready.strip())

        cd.start_chrome(serial)
        log_text = wait_log(serial, "CEM toolbar entry injected", 60)
        add("toolbar-entry-injected", True,
            next((line for line in log_text.splitlines()
                  if "CEM toolbar entry injected" in line), "").strip())

        log_text = wait_log(serial, "CEM toolbar actions count=", 60)
        action_line = next((line for line in log_text.splitlines()
                            if "CEM toolbar actions count=" in line), "")
        add("action-button-injected",
            bool(fixture_id) and fixture_id in action_line
            and "badge=G6" in action_line and "icon=ok" in action_line,
            action_line.strip())

        xml = cd.ui_xml(serial)
        button = find_node(xml, content_desc=ACTION_TITLE)
        add("action-button-reachable", button is not None,
            button["bounds"] if button else "no node with content-desc "
            + repr(ACTION_TITLE))
        badge = find_node(xml, content_desc="G6")
        add("badge-visible", badge is not None,
            badge["bounds"] if badge else "no G6 badge node")

        png = cd.adb_bytes(serial, ["exec-out", "screencap", "-p"], timeout=60)
        if png[:8] == b"\x89PNG\r\n\x1a\n":
            Path(args.screenshot).write_bytes(png)
            screenshot_saved = True
        add("screenshot-captured", screenshot_saved, args.screenshot)

        if button is None:
            raise cd.ProbeError("action button is not reachable")
        tapped = cd._tap_bounds(serial, button["bounds"])
        add("action-button-tapped", tapped, button["bounds"])

        # The worker may need to start again after going idle; the badge is
        # browser-side state and answers immediately, while a storage read
        # would wait for that startup and can consume the click's dispatch
        # window. Wait for the click's badge change first, then for the
        # worker's independent storage record.
        log_text = wait_log(serial, "CEMDRIVER action badge updated", 150)
        update_line = next((line for line in log_text.splitlines()
                            if "CEMDRIVER action badge updated" in line), "")
        add("runtime-badge-updated", "text=G6+" in update_line,
            update_line.strip())

        log_text = wait_log(serial, "CEMDRIVER action click observed", 90)
        click_line = next((line for line in log_text.splitlines()
                           if "CEMDRIVER action click observed" in line), "")
        click_match = re.search(
            r"CEMDRIVER action click observed clicks=(\d+)", click_line)
        observed_clicks = int(click_match.group(1)) if click_match else 0
        add("worker-observed-click", observed_clicks > 0,
            click_line.strip() or "no click-observed log line")

        # The loader polls the runtime every few seconds; wait for the live
        # badge ("G6+") to replace "G6" in the host toolbar.
        deadline = time.time() + 20
        updated = False
        while time.time() < deadline:
            refreshed = cd.ui_xml(serial)
            if find_node(refreshed, content_desc="G6+") is not None \
                    or find_node(refreshed, text="G6+") is not None:
                updated = True
                break
            time.sleep(1)
        add("host-badge-refreshed", updated,
            "G6+ badge node present" if updated else "G6+ badge node missing")

        driver = wait_report(serial, REPORT_NAME, SCHEMA, None, 30)
        report["driver_report"] = driver
        add("driver-report-ok", bool(driver.get("ok")),
            "driver ok=" + str(driver.get("ok")))
        add("driver-badge-icon", bool(driver.get("badge_matches"))
            and bool(driver.get("icon_present")),
            "badge_matches=" + str(driver.get("badge_matches"))
            + " icon_present=" + str(driver.get("icon_present")))
        add("driver-click-observed", bool(driver.get("click_observed")),
            "clicks=" + str((driver.get("observed") or {}).get(
                "g6_action_clicks")))
        add("driver-badge-updated", bool(driver.get("badge_updated")),
            "badge_updated=" + str(driver.get("badge_updated")))

        # Cleanup: remove the fixture and prove the runtime no longer lists it.
        start_activity(serial, CLEANUP_ACTIVITY)
        cleanup = wait_report(serial, CLEANUP_REPORT_NAME, CLEANUP_SCHEMA,
                              None, 60)
        report["cleanup_report"] = cleanup
        add("fixture-uninstalled", bool(cleanup.get("ok")),
            "cleanup ok=" + str(cleanup.get("ok")))

        cd.press_back(serial)
    except cd.ProbeError as error:
        add("run", False, str(error))
    except Exception as error:  # noqa: BLE001 - report, do not mask
        add("run", False, f"{type(error).__name__}: {error}")
    finally:
        try:
            log_text = cd.logcat(serial, LOG_TAGS)
            Path(args.logcat).write_text(log_text, encoding="utf-8")
        except Exception:  # noqa: BLE001
            pass
        cd.su(serial, f"am force-stop {DRIVER_PACKAGE}")
        cd.force_stop(serial, cd.CHROME_PACKAGE)
        cd.force_stop(serial, cd.ENGINE_PACKAGE)
        cd.sleep_screen(serial)

    report["fixture_id"] = fixture_id
    report["screenshot"] = args.screenshot if screenshot_saved else None
    report["logcat"] = args.logcat
    report["passed"] = len(report["checks"]) - report["failed"]
    Path(args.json).write_text(json.dumps(report, ensure_ascii=False, indent=2)
                               + "\n", encoding="utf-8")
    print(f"[INFO] {report['passed']} passed, {report['failed']} failed")
    print(f"[OK] G6 action/badge summary: {args.json}")
    return 0 if report["failed"] == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
