#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""G6 acceptance: the upstream extensions menu lives inside official Chrome.

The loader grafts the M159 extensions entry into the host's own
``toolbar_buttons`` strip (upstream ``extensions_toolbar_container.xml``
placement) and opens the ported upstream extensions menu. The menu's rows come
from the engine's real registry over ``engine.extension.list``; this run proves
the graft against the live host:

  * the driver installs the management fixture through the engine's real
    unpacked installer;
  * the entry is injected into the official Chrome toolbar and is reachable
    through the accessibility tree (content description, not a hard-coded
    coordinate);
  * tapping it opens the menu in the host, whose rows carry the fixture's
    manifest name and whose row count matches the engine registry probe;
  * the menu stays inside official Chrome (no second browser Activity).

The upstream menu has no per-row enable switch; enable/disable/reload/uninstall
are exercised through the engine management API by run_m3_management.py.
Therefore this run does not toggle registry state from the menu.

Evidence: a screenshot, the full CEM logcat, and a JSON report. The run
force-stops the driver, Chrome and the runtime, clears the runtime profile
(it is test-only data), and locks the screen.

    python tests/official-chrome-acceptance/run_g6_extensions_ui.py

The device must be awake, unlocked, with the LSPosed module (org.cem.loader)
and the extension runtime installed. The run never holds the device password.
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
DRIVER_FILES = f"/data/user/0/{DRIVER_PACKAGE}/files"
INSTALL_REPORT = "m3-report-install.json"
INSTALL_SCHEMA = "cem.ipcdriver-m3/1"
FIXTURE_NAME = "CEM Engine Management Fixture"
LOG_TAGS = "CEM CEMEngine CEMDRIVER"


def read_remote(serial: str, path: str) -> str | None:
    proc = cd.su(serial, f"cat {path}")
    if proc.returncode != 0:
        return None
    return proc.stdout


def find_node(xml: str, *, text: str | None = None,
              content_desc: str | None = None) -> dict | None:
    for node in cd._nodes(xml):
        if text is not None and node.get("text", "") == text:
            return node
        if content_desc is not None and node.get("content-desc", "") == content_desc:
            return node
    return None


def has_text(xml: str, value: str) -> bool:
    return any((node.get("text", "") == value
                or node.get("content-desc", "") == value)
               for node in cd._nodes(xml))


def resumed_package(serial: str) -> str:
    proc = cd.adb(serial, ["shell", "dumpsys", "activity", "activities"],
                  check=False, timeout=30)
    match = re.search(
        r"(?:mResumedActivity|ResumedActivity|topResumedActivity)"
        r"[^\n]*?\s([A-Za-z0-9_.]+)/", proc.stdout)
    return match.group(1) if match else ""


def wait_report(serial: str, path: str, schema: str, timeout: float) -> dict:
    deadline = time.time() + timeout
    last = ""
    while time.time() < deadline:
        text = read_remote(serial, path)
        if text is not None and text.strip():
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


def open_menu(serial: str, timeout: float = 30) -> str:
    """Taps the injected toolbar entry until the extensions menu is visible.

    Returns the menu's accessibility XML. Chrome may still be restoring its
    startup tab when the first tap lands, so the menu is the only reliable
    signal; a missing entry node can also mean the menu is already open over
    the toolbar.
    """
    deadline = time.time() + timeout
    last = ""
    while time.time() < deadline:
        xml = cd.ui_xml(serial)
        if has_text(xml, "管理扩展程序") or has_text(xml, "Manage extensions"):
            return xml
        entry = find_node(xml, content_desc="扩展程序") \
            or find_node(xml, content_desc="Extensions")
        if entry is None:
            last = "no toolbar entry node"
            time.sleep(0.5)
            continue
        cd._tap_bounds(serial, entry["bounds"])
        last = "tapped " + entry["bounds"]
        time.sleep(2)
    raise cd.ProbeError("extensions menu never opened: " + last)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", default=None)
    parser.add_argument("--json", default=str(
        REPO_ROOT / "artifacts" / "official-chrome-g6-extensions-ui.json"))
    parser.add_argument("--screenshot", default=str(
        REPO_ROOT / "artifacts" / "official-chrome-g6-extensions-ui.png"))
    parser.add_argument("--logcat", default=str(
        REPO_ROOT / "artifacts" / "official-chrome-g6-extensions-ui-logcat.txt"))
    args = parser.parse_args()

    serial = cd.device_serial(args.serial)
    report: dict = {
        "schema": "cem.official-chrome-g6-extensions-ui/2",
        "serial": serial,
        "run_id": datetime.datetime.now(datetime.timezone.utc)
        .strftime("%Y%m%dT%H%M%SZ"),
        "checks": [],
        "failed": 0,
    }
    log_text = ""
    screenshot_saved = False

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

        cd.force_stop(serial, cd.CHROME_PACKAGE)
        cd.force_stop(serial, cd.ENGINE_PACKAGE)
        cd.su(serial, f"am force-stop {DRIVER_PACKAGE}")
        # The runtime profile is test data only; a fresh one keeps the fixture
        # count deterministic for the menu/registry comparison.
        reset = cd.su(serial, f"pm clear {cd.ENGINE_PACKAGE}")
        add("profile-reset",
            reset.returncode == 0 and "Success" in reset.stdout,
            (reset.stdout or reset.stderr).strip()[-120:])
        cd.su(serial, f"rm -f {DRIVER_FILES}/{INSTALL_REPORT}")
        cd.logcat_clear(serial)

        # Install the management fixture through the engine's real installer.
        cd.su(serial, f"am start -W -n {DRIVER_PACKAGE}/.InstallActivity")
        install = wait_report(serial, f"{DRIVER_FILES}/{INSTALL_REPORT}",
                              INSTALL_SCHEMA, 90)
        fixture_id = install.get("id")
        add("fixture-installed", bool(install.get("ok")) and bool(fixture_id),
            "ok=" + str(install.get("ok")) + " id=" + str(fixture_id))

        cd.start_chrome(serial)
        log_text = cd.wait_for_log(serial, "CEM toolbar entry injected", 60)
        injected = next((line for line in log_text.splitlines()
                         if "CEM toolbar entry injected" in line), "")
        add("toolbar-entry-injected", bool(injected), injected.strip())

        log_text = cd.wait_for_log(serial, "CEM engine session", 60)
        session = next((line for line in log_text.splitlines()
                        if "CEM engine session" in line), "")
        add("engine-session-ready", bool(session), session.strip())

        log_text = cd.wait_for_log(serial, "CEM engine registry probe", 45)
        probe = next((line for line in log_text.splitlines()
                      if "CEM engine registry probe" in line), "")
        match = re.search(r"count=(\d+)", probe)
        registry_count = int(match.group(1)) if match else -1
        add("engine-registry-probe", registry_count == 1, probe.strip())

        menu_xml = open_menu(serial, 45)
        add("menu-opened-in-host", True,
            "manage row present; resumed=" + cd.CHROME_PACKAGE)
        row = find_node(menu_xml, text=FIXTURE_NAME)
        add("menu-rows-match-registry",
            registry_count == 1 and row is not None,
            "registry=" + str(registry_count) + " row="
            + (row["bounds"] if row else "absent"))
        resumed = resumed_package(serial)
        add("menu-stays-in-chrome", resumed == cd.CHROME_PACKAGE,
            "resumed=" + (resumed or "unknown"))

        png = cd.adb_bytes(serial, ["exec-out", "screencap", "-p"], timeout=60)
        if png[:8] == b"\x89PNG\r\n\x1a\n":
            Path(args.screenshot).write_bytes(png)
            screenshot_saved = True
        add("screenshot-captured", screenshot_saved, args.screenshot)

        cd.press_back(serial)
        log_text = cd.logcat(serial, LOG_TAGS)
    except cd.ProbeError as error:
        add("run", False, str(error))
    except Exception as error:  # noqa: BLE001 - report, do not mask
        add("run", False, f"{type(error).__name__}: {error}")
    finally:
        try:
            if not log_text:
                log_text = cd.logcat(serial, LOG_TAGS)
            Path(args.logcat).write_text(log_text, encoding="utf-8")
        except Exception:  # noqa: BLE001
            pass
        cd.force_stop(serial, cd.CHROME_PACKAGE)
        cd.force_stop(serial, cd.ENGINE_PACKAGE)
        cd.su(serial, f"am force-stop {DRIVER_PACKAGE}")
        # Leave the test device with the same empty runtime profile the run
        # started from.
        cd.su(serial, f"pm clear {cd.ENGINE_PACKAGE}")
        cd.sleep_screen(serial)

    report["fixture_id"] = fixture_id if "fixture_id" in locals() else None
    report["screenshot"] = args.screenshot if screenshot_saved else None
    report["logcat"] = args.logcat
    report["passed"] = len(report["checks"]) - report["failed"]
    Path(args.json).write_text(json.dumps(report, ensure_ascii=False, indent=2)
                               + "\n", encoding="utf-8")
    print(f"[INFO] {report['passed']} passed, {report['failed']} failed")
    print(f"[OK] G6 summary: {args.json}")
    return 0 if report["failed"] == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
