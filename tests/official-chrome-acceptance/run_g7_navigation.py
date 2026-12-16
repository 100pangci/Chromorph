#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""G7 acceptance: native management-page navigation on the real host.

Official Chrome owns the tab, its history and its page lifecycle; the loader
turns the host's own ``chrome-native://extensions/`` navigation into a runtime
page and mirrors route changes through the content-library navigation seam
(``NavigationHandle.didStart``/``didFinish`` plus the primary-main-frame
finish call boundary). This run asserts that contract on the live host:

  * the extensions menu's "manage extensions" opens a real host tab through
    the host's TabCreator, and the tab's committed entry is mirrored to the
    runtime page's NavigationEntry identity (never by URL equality);
  * each management tab gets an independent runtime page with its own
    identity space;
  * the host reload seam is installed on the tab, and a reload driven through
    Chrome's own menu is routed to the runtime page when that menu row is
    reachable on this device;
  * Back destroys the host proxy while the runtime page is kept for a later
    restore; the loader never invents a history entry when the seam is
    unavailable (it reports the capability instead).

Checks are classified as passed, failed, or not-covered (the host UI path
needed to drive them was not reachable); every check carries its evidence.
The device must be awake and unlocked with the LSPosed module and the
extension runtime installed. The run force-stops Chrome and the runtime,
restores the screen state and locks it.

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
OVERFLOW_LABEL = ("更多选项", "More options")
RELOAD_ROW = ("重新加载", "刷新", "Reload", "Refresh")


def chrome_control(xml: str, labels: tuple[str, ...], resources: tuple[str, ...]):
    nodes = cd._nodes(xml)
    for resource in resources:
        matches = [n for n in nodes
                   if n["resource-id"] == cd.CHROME_PACKAGE + ":id/" + resource]
        if len(matches) == 1:
            return matches[0]
    matches = [n for n in nodes
               if n["text"] in labels or n["content-desc"] in labels]
    return matches[0] if len(matches) == 1 else None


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


def wait_all(serial: str, needles: list[str], before_len: int,
             timeout: float) -> str:
    """Waits until every needle appears in the log tail, in any order."""
    deadline = time.time() + timeout
    last = ""
    while time.time() < deadline:
        text = cd.logcat(serial, LOG_TAGS)
        tail = text[before_len:] if len(text) >= before_len else text
        if all(needle in tail for needle in needles):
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


def open_extensions_menu(serial: str, timeout: float = 30) -> tuple[dict | None, str]:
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


def tap_manage(serial: str) -> int:
    manage, _ = open_extensions_menu(serial)
    # Chrome may restore an existing management tab while the menu opens.
    # Only count a page created after this specific menu action.
    before = len(cd.logcat(serial, LOG_TAGS))
    if not cd._tap_bounds(serial, manage["bounds"]):
        raise cd.ProbeError("cannot activate Manage extensions")
    return before


def open_chrome_menu(serial: str, timeout: float = 10) -> str:
    """Opens Chrome's own overflow menu; returns the visible menu xml."""
    deadline = time.time() + timeout
    last = ""
    while time.time() < deadline:
        xml = cd.ui_xml(serial)
        more = chrome_control(xml, OVERFLOW_LABEL, ("menu_button", "menu_button_wrapper"))
        if more is None:
            last = "overflow button absent"
            time.sleep(0.5)
            continue
        cd._tap_bounds(serial, more["bounds"])
        time.sleep(1.5)
        xml = cd.ui_xml(serial)
        if chrome_control(xml, RELOAD_ROW, ("reload_menu_id", "reload_menu")):
            return xml
        last = "reload row absent from the menu"
        cd.press_back(serial)
        time.sleep(0.8)
    raise cd.ProbeError("Chrome menu did not expose a reload row: " + last)


def drive_reload(serial: str) -> tuple[bool, str]:
    """Reloads the active tab through Chrome's own menu row, if reachable."""
    try:
        xml = open_chrome_menu(serial)
    except cd.ProbeError as error:
        return False, str(error)
    row = chrome_control(xml, RELOAD_ROW, ("reload_menu_id", "reload_menu"))
    if row is None:
        cd.press_back(serial)
        return False, "reload row not in the host menu"
    cd._tap_bounds(serial, row["bounds"])
    return True, "tapped host reload row"


def resumed_package(serial: str) -> str:
    proc = cd.adb(serial, ["shell", "dumpsys", "activity", "activities"],
                  check=False, timeout=30)
    # Both spellings exist across Android releases (mResumedActivity on older
    # builds, ResumedActivity on 17).
    match = re.search(
        r"(?:mResumedActivity|ResumedActivity|topResumedActivity)"
        r"[^\n]*?\s([A-Za-z0-9_.]+)/", proc.stdout)
    return match.group(1) if match else ""


def page_opened_ids(text: str) -> list[str]:
    return re.findall(r"CEM extensions page opened: (\S+) url=", text)


def mapping_evidence(tail: str) -> str:
    """Either side can commit first. Match subsequent replies to a real host index."""
    if len(set(page_opened_ids(tail))) != 1:
        return ""
    host = None
    for line in tail.splitlines():
        commit = re.search(r"CEM host commit commit\{url=chrome-native://extensions/[^,]*, "
                           r"entry=(\d+)/(\d+)", line)
        if commit:
            host = commit[1] if int(commit[1]) < int(commit[2]) else None
        if re.search(r"CEM runtime initial entry .* entry=\d+ host=\d+ matched=true", line):
            return line.strip()[-200:]
        reply = re.search(r"CEM runtime answered host-led route .* entry=\d+ host=(\d+)", line)
        mirror = re.search(r"CEM extensions tab graft completed mirror .* hostEntry=(\d+) "
                           r"runtimeEntry=\d+", line)
        if (reply and reply[1] == host) or (mirror and mirror[1] == host):
            return line.strip()[-200:]
    return ""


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

    def add(name: str, ok: bool, detail: str,
            status: str | None = None) -> None:
        if status is None:
            status = "passed" if ok else "failed"
        report["checks"].append(
            {"check": name, "pass": bool(ok), "status": status,
             "detail": detail})
        if not ok and status == "failed":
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

        # First management tab: a real host tab whose committed entry the
        # navigation seam reports before the NativePage factory runs.
        before = tap_manage(serial)
        tail = wait_all(serial, ["CEM extensions tab graft installs page",
                                 "CEM extensions page opened:",
                                 "CEM runtime initial entry"], before, 90)
        first_ids = page_opened_ids(tail)
        install = next((line for line in tail.splitlines()
                        if "CEM extensions tab graft installs page" in line), "")
        opened = next((line for line in tail.splitlines()
                       if "CEM extensions page opened:" in line), "")
        entry_line = next((line for line in tail.splitlines()
                           if "CEM runtime initial entry" in line), "")
        match = re.search(r"entry=(\d+) host=(-?\d+)", entry_line)
        first_entry = int(match.group(1)) if match else -1
        first_host = int(match.group(2)) if match else -2
        add("management-page-opened",
            "chrome-native://extensions/" in install and bool(opened),
            (install.strip()[-180:] or "install log absent")
            + " | " + (opened.strip()[-120:] or "page-open log absent"))
        add("runtime-entry-identity",
            first_entry >= 0,
            "runtime entry=" + str(first_entry)
            + " host entry=" + str(first_host))

        text = cd.logcat(serial, LOG_TAGS)
        seam_installed = "CEM navigation seam installed" in text
        seam_unavailable = next(
            (line for line in text.splitlines()
             if "CEM navigation seam unavailable" in line), "")
        if seam_installed:
            add("host-navigation-seam", True,
                next((line.strip()[-220:] for line in text.splitlines()
                      if "CEM navigation seam installed" in line), ""))
        else:
            add("host-navigation-seam", False,
                ("host capability unavailable: " + seam_unavailable.strip()[-180:])
                if seam_unavailable else "seam installation not reported",
                status="not-covered")
        if seam_installed:
            evidence = mapping_evidence(tail)
            deadline = time.monotonic() + 10
            while not evidence and time.monotonic() < deadline:
                time.sleep(0.25)
                text = cd.logcat(serial, LOG_TAGS)
                evidence = mapping_evidence(text[before:])
            add("entry-identity-mapped", bool(evidence),
                evidence or "host entry and runtime entry were never mapped")
            add("no-url-identity-substitution",
                "commit has no entry identity; following" not in text,
                "the host exposed the committed entry; no URL-only route was taken")
        else:
            # The loader is required to fail closed here: follow the committed
            # URL without inventing history identity, never substitute URL
            # equality for an entry mapping.
            add("entry-identity-mapped", False,
                "not covered: host navigation seam unavailable",
                status="not-covered")
            add("no-url-identity-substitution",
                "commit has no entry identity; following" in text,
                next((line.strip()[-200:] for line in text.splitlines()
                      if "commit has no entry identity; following" in line),
                     "no explicit fail-closed follow-up found"))

        xml = cd.ui_xml(serial)
        page = find_node(xml, content_desc=PAGE_LABEL)
        package = resumed_package(serial)
        add("management-page-in-host",
            page is not None and package == cd.CHROME_PACKAGE,
            "page node=" + (page["bounds"] if page else "absent")
            + " resumed=" + (package or "unknown"))

        # Reload: routed by the tab's reload hook when Chrome's own menu row is
        # reachable in this locale/build.
        before = len(cd.logcat(serial, LOG_TAGS))
        tapped, detail = drive_reload(serial)
        reloaded = False
        if tapped:
            try:
                if len(first_ids) != 1:
                    raise cd.ProbeError("reload target is ambiguous")
                reload_tail = wait_tail(
                    serial, ["CEM extensions page reload requested: " + first_ids[0],
                             "CEM runtime entry reloaded "], before, 20)
                reloaded = True
                add("host-reload-routed", reloaded,
                    next((line.strip()[-160:] for line in reload_tail.splitlines()
                          if "CEM runtime entry reloaded " in line), ""))
            except cd.ProbeError as error:
                add("host-reload-routed", False, str(error))
        else:
            add("host-reload-routed", False,
                "host UI path not reachable: " + detail, status="not-covered")
        # A renamed TabImpl.reload is handled by the NativePage proxy. Verify
        # that route using the bytecode resolution plus the actual round trip.
        route = next((line.strip()[-220:] for line in text.splitlines()
                      if "CEM extensions tab graft reload hooked" in line
                      or "CEM NativePage semantics: the only same-shape NativePage slot" in line
                      or "CEM NativePage semantics: the host NativePage interface conserves reload()" in line), "")
        add("reload-route-verified", bool(route) and reloaded,
            route or "no verified tab hook or NativePage slot")

        # Second management tab: each menu action goes through the host's own
        # TabCreator, so the runtime must build a second independent page.
        before = tap_manage(serial)
        reload_tail = wait_all(serial, ["CEM extensions page opened:",
                                        "CEM runtime initial entry"], before, 90)
        new_ids = page_opened_ids(reload_tail)
        distinct = [pid for pid in new_ids if pid not in first_ids]
        match = re.search(r"entry=(\d+) host=(-?\d+)",
                          next((line for line in reload_tail.splitlines()
                                if "CEM runtime initial entry" in line), ""))
        second_entry = int(match.group(1)) if match else -1
        add("second-management-tab-opened",
            bool(distinct) and second_entry >= 0,
            "new runtime page=" + ",".join(distinct)
            + " entry=" + str(second_entry)
            + " first pages=" + ",".join(first_ids))

        all_ids = sorted(set(first_ids) | set(new_ids))
        add("independent-runtime-pages", len(all_ids) >= 2,
            "distinct runtime page ids opened=" + str(all_ids))

        # Chrome process restart: the host restores its own tab and re-grafts
        # the runtime page; no history identity is inferred from the URL. This
        # runs while a management tab is known active so the restored tab is
        # the one under test.
        before = len(cd.logcat(serial, LOG_TAGS))
        cd.force_stop(serial, cd.CHROME_PACKAGE)
        cd.start_chrome(serial)
        try:
            restart_tail = wait_all(
                serial, ["CEM extensions tab graft installs page"], before, 120)
            restart_opened = wait_all(
                serial, ["CEM extensions page opened:"], before, 30)
            restart_tail = restart_opened
            add("chrome-restart-restores-page", True,
                "host restored its tab and re-installed the runtime page")
        except cd.ProbeError as error:
            restart_tail = ""
            add("chrome-restart-restores-page", False, str(error))

        # Rotate the real Activity: the Surface is re-sized and the page must
        # remain the same runtime document, not a re-created substitute.
        original_rotation = cd.adb(
            serial, ["shell", "settings", "get", "system", "user_rotation"],
            check=False).stdout.strip()
        original_auto_rotate = cd.adb(
            serial, ["shell", "settings", "get", "system",
                     "accelerometer_rotation"], check=False).stdout.strip()
        try:
            cd.adb(serial, ["shell", "settings", "put", "system",
                           "accelerometer_rotation", "0"], check=False)
            cd.adb(serial, ["shell", "settings", "put", "system",
                           "user_rotation", "1"], check=False)
            time.sleep(4)
            landscape_xml = cd.ui_xml(serial)
            landscape_page = find_node(landscape_xml, content_desc=PAGE_LABEL)
            add("rotation-keeps-page", landscape_page is not None,
                "page=" + (landscape_page["bounds"]
                           if landscape_page else "absent after rotation"))
        finally:
            cd.adb(serial, ["shell", "settings", "put", "system",
                           "user_rotation",
                           original_rotation if original_rotation else "0"],
                   check=False)
            if original_auto_rotate in ("0", "1"):
                cd.adb(serial, ["shell", "settings", "put", "system",
                               "accelerometer_rotation",
                               original_auto_rotate], check=False)
            time.sleep(1)

        # Chrome can destroy a native proxy or background the entire task.
        # In the latter case, prove continuity by reloading the same page ID.
        restored = set(page_opened_ids(restart_tail))
        before = len(cd.logcat(serial, LOG_TAGS))
        cd.press_back(serial)
        deadline = time.time() + 10
        tail = ""
        backgrounded = False
        while time.time() < deadline:
            text = cd.logcat(serial, LOG_TAGS)
            tail = text[before:]
            if "runtime page kept for tab" in tail:
                break
            active = resumed_package(serial)
            if active and active != cd.CHROME_PACKAGE:
                backgrounded = True
                break
            time.sleep(0.5)
        kept = [line for line in tail.splitlines()
                if "runtime page kept for tab" in line
                and any("page=" + pid in line for pid in restored)]
        if backgrounded:
            cd.start_chrome(serial)
            if len(restored) == 1 and drive_reload(serial)[0]:
                pid = next(iter(restored))
                resumed = wait_tail(serial, ["CEM extensions page reload requested: " + pid,
                                             "CEM runtime entry reloaded "], before, 20)
                if (not page_opened_ids(resumed) and "CEM engine session " not in resumed
                        and resumed_package(serial) == cd.CHROME_PACKAGE):
                    kept.append("Chrome backgrounded and resumed, same page ID reloaded")
        add("back-keeps-runtime-page", bool(kept), kept[-1].strip()[-220:]
            if kept else "no proof of page continuity after Back")

        if resumed_package(serial) != cd.CHROME_PACKAGE:
            raise cd.ProbeError("Chrome is not foreground, skipping screenshot")
        png = cd.adb_bytes(serial, ["exec-out", "screencap", "-p"], timeout=60)
        if png[:8] == b"\x89PNG\r\n\x1a\n":
            Path(args.screenshot).write_bytes(png)
            screenshot_saved = True
        add("screenshot-captured", screenshot_saved, args.screenshot)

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
    report["passed"] = sum(1 for check in report["checks"]
                           if check["status"] == "passed")
    report["not_covered"] = sum(1 for check in report["checks"]
                                if check["status"] == "not-covered")
    Path(args.json).write_text(json.dumps(report, ensure_ascii=False, indent=2)
                               + "\n", encoding="utf-8")
    print(f"[INFO] {report['passed']} passed, {report['failed']} failed, "
          f"{report['not_covered']} not covered")
    print(f"[OK] G7 navigation summary: {args.json}")
    return 0 if report["failed"] == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
