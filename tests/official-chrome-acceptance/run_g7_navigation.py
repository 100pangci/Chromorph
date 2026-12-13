#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""G7 acceptance: native management-page navigation on the real host.

Official Chrome owns the tab, its history and its page lifecycle; the loader
only converts the host's registered ``chrome-native://extensions/`` URL into a
runtime page and mirrors runtime route changes by NavigationEntry identity.
This run asserts the navigation contract against the live host:

  * the extensions menu's "manage extensions" opens a real host tab through
    the host's TabCreator;
  * the runtime page reports its own NavigationEntry identity and the loader
    records it;
  * a second management tab gets an independent runtime page, and Back
    destroys the host proxies while keeping the runtime pages for reuse;
  * on this official-Chrome build the host exposes no navigation-commit Java
    surface and several NativePage slots share one shape. The loader must
    report the capability unavailable / refuse to choose instead of
    substituting URL equality or a first candidate. The checks below assert
    that fail-closed evidence, not a navigation success the host cannot
    support.

The device must be awake and unlocked with the LSPosed module and the
extension runtime installed. The run force-stops Chrome and the runtime and
locks the screen.

    python tests/official-chrome-acceptance/run_g7_navigation.py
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
LOG_TAGS = "CEM CEMEngine CEMDRIVER"
PAGE_LABEL = "Chromorph extensions page"
MANAGE_ROW = ("管理扩展程序", "Manage extensions")
ENTRY_LABEL = ("扩展程序", "Extensions")
RELOAD_SLOT_REFUSAL = "refusing to choose"
IDENTITY_FAIL_CLOSED = "0 commit-shaped methods"


def wait_tail(serial: str, needles: list[str], before_len: int,
              timeout: float) -> str:
    """Waits for ``needles`` in order inside log text added after before_len."""
    deadline = time.time() + timeout
    last = ""
    while time.time() < deadline:
        text = cd.logcat(serial, LOG_TAGS)
        tail = text[before_len:] if len(text) >= before_len else text
        pos = 0
        matched = True
        for needle in needles:
            index = tail.find(needle, pos)
            if index < 0:
                matched = False
                break
            pos = index + len(needle)
        if matched:
            return tail
        last = tail
        time.sleep(0.4)
    raise cd.ProbeError("timed out waiting for " + repr(needles)
                        + "; tail=" + repr(last[-400:]))


def find_node(xml: str, *, text: str | None = None,
              content_desc: str | None = None) -> dict | None:
    for node in cd._nodes(xml):
        if text is not None and node.get("text", "") == text:
            return node
        if content_desc is not None and node.get("content-desc", "") == content_desc:
            return node
    return None


def open_menu(serial: str, timeout: float = 30) -> tuple[dict | None, str]:
    """Taps the injected toolbar entry until the extensions menu is visible."""
    deadline = time.time() + timeout
    last = ""
    while time.time() < deadline:
        xml = cd.ui_xml(serial)
        entry = find_node(xml, content_desc=ENTRY_LABEL[0]) \
            or find_node(xml, content_desc=ENTRY_LABEL[1])
        if entry is None:
            last = "no toolbar entry node"
            time.sleep(0.5)
            continue
        if not cd._tap_bounds(serial, entry["bounds"]):
            last = "tap failed at " + entry["bounds"]
            time.sleep(0.5)
            continue
        time.sleep(2)
        xml = cd.ui_xml(serial)
        manage = find_node(xml, text=MANAGE_ROW[0]) \
            or find_node(xml, text=MANAGE_ROW[1])
        if manage is not None:
            return manage, "menu visible; manage row " + manage["bounds"]
        last = "menu row absent after tap"
        time.sleep(0.5)
    raise cd.ProbeError("extensions menu never opened: " + last)


def tap_manage(serial: str) -> None:
    manage, _ = open_menu(serial)
    cd._tap_bounds(serial, manage["bounds"])


def resumed_package(serial: str) -> str:
    proc = cd.adb(serial, ["shell", "dumpsys", "activity", "activities"],
                  check=False, timeout=30)
    # Both spellings exist across Android releases (mResumedActivity on older
    # builds, ResumedActivity on 17).
    match = re.search(
        r"(?:mResumedActivity|ResumedActivity|topResumedActivity)"
        r"[^\n]*?\s([A-Za-z0-9_.]+)/", proc.stdout)
    return match.group(1) if match else ""


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", default=None)
    parser.add_argument("--json", default=str(
        REPO_ROOT / "artifacts" / "official-chrome-g7-navigation.json"))
    parser.add_argument("--screenshot", default=str(
        REPO_ROOT / "artifacts" / "official-chrome-g7-navigation.png"))
    parser.add_argument("--logcat", default=str(
        REPO_ROOT / "artifacts" / "official-chrome-g7-navigation-logcat.txt"))
    args = parser.parse_args()

    serial = cd.device_serial(args.serial)
    report: dict = {
        "schema": "cem.official-chrome-g7-navigation/1",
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
        cd.logcat_clear(serial)
        cd.start_chrome(serial)
        try:
            cd.wait_for_log(serial, "CEM toolbar entry injected", 60)
            add("toolbar-entry-injected", True, "host toolbar carries the entry")
        except cd.ProbeError as error:
            add("toolbar-entry-injected", False, str(error))
            raise

        # First management tab.
        before = len(cd.logcat(serial, LOG_TAGS))
        tap_manage(serial)
        tail = wait_tail(serial,
                         ["CEM extensions tab graft installs page",
                          "CEM runtime initial entry"], before, 60)
        install = next((line for line in tail.splitlines()
                        if "CEM extensions tab graft installs page" in line), "")
        entry_line = next((line for line in tail.splitlines()
                           if "CEM runtime initial entry" in line), "")
        match = re.search(r"entry=(\d+) host=(-?\d+)", entry_line)
        first_entry = int(match.group(1)) if match else -1
        first_host = int(match.group(2)) if match else -2
        add("management-page-opened", "chrome-native://extensions/" in install,
            install.strip()[-200:])
        add("runtime-entry-identity", first_entry >= 0,
            "runtime entry=" + str(first_entry) + " host entry=" + str(first_host))

        xml = cd.ui_xml(serial)
        page = find_node(xml, content_desc=PAGE_LABEL)
        package = resumed_package(serial)
        add("management-page-in-host",
            page is not None and package == cd.CHROME_PACKAGE,
            "page node=" + (page["bounds"] if page else "absent")
            + " resumed=" + (package or "unknown"))

        # Second management tab: each menu action goes through the host's own
        # TabCreator, so the runtime must build a second independent page.
        before = len(cd.logcat(serial, LOG_TAGS))
        tap_manage(serial)
        tail = wait_tail(serial,
                         ["CEM extensions tab graft installs page",
                          "CEM runtime initial entry"], before, 60)
        entry_line = next((line for line in tail.splitlines()
                           if "CEM runtime initial entry" in line), "")
        match = re.search(r"entry=(\d+) host=(-?\d+)", entry_line)
        second_entry = int(match.group(1)) if match else -1
        add("second-management-tab-opened",
            second_entry >= 0 and second_entry != first_entry,
            "first entry=" + str(first_entry) + " second entry="
            + str(second_entry))

        # Host commit identity: official Chrome 158 has no commit-shaped
        # method, so the loader disables entry identity. A URL is never used
        # as a substitute, and the same-shape NativePage slots stay undecided.
        log_text = cd.logcat(serial, LOG_TAGS)
        add("host-navigation-identity-fail-closed", IDENTITY_FAIL_CLOSED in log_text
            and "entry identity disabled" in log_text,
            "loader reported the commit surface unavailable")
        add("nativepage-slots-fail-closed", RELOAD_SLOT_REFUSAL in log_text
            and "multiple same-shape NativePage slots" in log_text,
            "loader refused to pick an unverified NativePage slot")
        add("no-url-identity-false-success",
            "CEM extensions tab graft completed mirror" not in log_text
            and "CEM runtime route without entry identity ignored" not in log_text,
            "no mirror completed and no identityless runtime event accepted")

        png = cd.adb_bytes(serial, ["exec-out", "screencap", "-p"], timeout=60)
        if png[:8] == b"\x89PNG\r\n\x1a\n":
            Path(args.screenshot).write_bytes(png)
            screenshot_saved = True
        add("screenshot-captured", screenshot_saved, args.screenshot)

        # Back: the host owns the tab lifecycle, so the NativePage proxies are
        # destroyed; the runtime pages stay alive for reuse by a later show.
        before = len(cd.logcat(serial, LOG_TAGS))
        cd.press_back(serial)
        deadline = time.time() + 20
        tail = ""
        while time.time() < deadline:
            text = cd.logcat(serial, LOG_TAGS)
            tail = text[before:] if len(text) >= before else text
            if "runtime page kept for tab" in tail:
                break
            time.sleep(0.5)
        kept = [line for line in tail.splitlines()
                if "runtime page kept for tab" in line]
        page_ids = {pid for line in kept
                    for pid in re.findall(r"page=([0-9a-f-]+)", line)}
        add("back-keeps-runtime-page", bool(kept), kept[-1].strip()[-220:]
            if kept else "no proxy-destroyed log after Back")
        add("independent-runtime-pages", len(page_ids) >= 2,
            "distinct runtime page ids after Back=" + str(sorted(page_ids)))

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
        cd.sleep_screen(serial)

    report["screenshot"] = args.screenshot if screenshot_saved else None
    report["logcat"] = args.logcat
    report["passed"] = len(report["checks"]) - report["failed"]
    Path(args.json).write_text(json.dumps(report, ensure_ascii=False, indent=2)
                               + "\n", encoding="utf-8")
    print(f"[INFO] {report['passed']} passed, {report['failed']} failed")
    print(f"[OK] G7 navigation summary: {args.json}")
    return 0 if report["failed"] == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
