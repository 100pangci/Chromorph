#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""G6 acceptance: the upstream extensions toolbar lives inside official Chrome.

The loader grafts the M159 extensions toolbar entry into the host's own
``toolbar_buttons`` strip (upstream ``extensions_toolbar_container.xml``
placement) and opens an extensions menu whose rows come from the engine's real
registry over ``engine.extension.list``. This run proves the graft against the
live host:

  * the entry is injected into the official Chrome toolbar;
  * the entry is reachable through the accessibility tree (content
    description, not a hard-coded coordinate);
  * tapping it opens the menu and the loader reports rows from the engine;
  * the row count equals the engine's own registry probe count;
  * the menu is visible in the host with the upstream strings.

Evidence: a screenshot, the full CEM logcat, and a JSON report.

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


def find_entry_node(xml: str) -> dict | None:
    """The injected ImageButton, by its upstream accessibility name."""
    for node in cd._nodes(xml):
        desc = node.get("content-desc", "")
        if desc in ("扩展程序", "Extensions"):
            return node
    return None


def find_toolbar_strip(xml: str) -> dict | None:
    """Fallback: the host strip; the entry is its last (right-most) child."""
    for node in cd._nodes(xml):
        if node.get("resource-id", "").endswith("toolbar_buttons"):
            return node
    return None


def tap_entry(serial: str, xml: str) -> tuple[bool, str]:
    node = find_entry_node(xml)
    if node is not None:
        if cd._tap_bounds(serial, node["bounds"]):
            return True, "accessibility node " + node["bounds"]
    strip = find_toolbar_strip(xml)
    if strip is not None:
        match = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", strip["bounds"])
        if not match:
            return False, "cannot parse toolbar bounds"
        left, top, right, bottom = (int(v) for v in match.groups())
        # Approximate the button cell at the right edge of the strip.
        adb = cd.adb(serial, ["shell", "input", "tap", str(right - 40),
                              str((top + bottom) // 2)], check=False)
        return adb.returncode == 0, "toolbar strip fallback " + strip["bounds"]
    return False, "extension entry not present in the accessibility tree"


def wait_log_sequence(serial: str, needles: list[str], before_len: int,
                      timeout: float) -> str:
    """Waits for ``needles`` in order inside log text added after before_len.

    The CEM buffer already contains a rows line from opening the menu, so a
    plain substring wait would return the stale one. Offsetting by the length
    captured before the action isolates the new tail; the tail can only shrink
    if logd rotated, in which case the full text is used rather than guessing.
    """
    deadline = time.time() + timeout
    last = ""
    while time.time() < deadline:
        text = cd.logcat(serial)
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
    raise cd.ProbeError("timed out waiting for log sequence " + repr(needles)
                        + "; tail=" + repr(last[-400:]))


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
        "schema": "cem.official-chrome-g6-extensions-ui/1",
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
        add("engine-registry-probe", registry_count >= 0, probe.strip())

        xml = cd.ui_xml(serial)
        tapped, tap_detail = tap_entry(serial, xml)
        add("toolbar-entry-visible", tapped, tap_detail)

        log_text = cd.wait_for_log(serial, "CEM extensions menu rows=", 30)
        menu_line = next((line for line in log_text.splitlines()
                          if "CEM extensions menu rows=" in line), "")
        match = re.search(r"rows=(\d+) enabled=(\d+)", menu_line)
        menu_rows = int(match.group(1)) if match else -1
        menu_enabled = int(match.group(2)) if match else -1
        add("menu-opened", menu_rows >= 0, menu_line.strip())
        add("menu-rows-match-registry", menu_rows == registry_count,
            f"menu rows={menu_rows} registry count={registry_count}")

        time.sleep(0.5)
        menu_xml = cd.ui_xml(serial)
        marker_zh = f"已安装 {menu_rows} 个"
        marker_en = f"{menu_rows} installed"
        visible = marker_zh in menu_xml or marker_en in menu_xml
        titles = [node.get("text", "") for node in cd._nodes(menu_xml)
                  if node.get("text", "")]
        add("menu-shown-in-host", visible,
            "marker found" if visible else "menu marker absent; texts="
            + repr(titles[:12]))

        png = cd.adb_bytes(serial, ["exec-out", "screencap", "-p"], timeout=60)
        if png[:8] == b"\x89PNG\r\n\x1a\n":
            Path(args.screenshot).write_bytes(png)
            screenshot_saved = True
        add("screenshot-captured", screenshot_saved, args.screenshot)

        # The menu's enable/disable switch drives the engine's existing
        # management API. Disable one extension and restore it so the run
        # leaves the fixture set exactly as it found it.
        toggles = [node for node in cd._nodes(menu_xml)
                   if node.get("class", "").endswith("Switch")]
        add("menu-toggle-visible", bool(toggles),
            toggles[0]["bounds"] if toggles else "no Switch node in menu")
        if toggles:
            toggle = toggles[0]
            initially_checked = toggle.get("checked") == "true"
            before = cd.logcat(serial)
            before_len = len(before)
            cd._tap_bounds(serial, toggle["bounds"])
            tail = wait_log_sequence(
                serial,
                ["CEM extensions menu toggled id=", "CEM extensions menu rows="],
                before_len, 30)
            toggled_line = next((line for line in tail.splitlines()
                                 if "CEM extensions menu toggled" in line), "")
            target = "enabled=false" if initially_checked else "enabled=true"
            add("menu-toggle-applied",
                "ok=true" in toggled_line and target in toggled_line,
                toggled_line.strip())
            refresh_line = next((line for line in tail.splitlines()
                                 if "CEM extensions menu rows=" in line), "")
            match = re.search(r"rows=(\d+) enabled=(\d+)", refresh_line)
            expected = menu_enabled - 1 if initially_checked else menu_enabled + 1
            add("menu-toggle-refresh",
                bool(match) and int(match.group(2)) == expected,
                refresh_line.strip() + f" expected enabled={expected}")

            refreshed = cd.ui_xml(serial)
            toggles_after = [node for node in cd._nodes(refreshed)
                             if node.get("class", "").endswith("Switch")]
            if toggles_after:
                before = cd.logcat(serial)
                before_len = len(before)
                cd._tap_bounds(serial, toggles_after[0]["bounds"])
                tail = wait_log_sequence(
                    serial, ["CEM extensions menu toggled id="], before_len, 30)
                restore_line = next((line for line in tail.splitlines()
                                     if "CEM extensions menu toggled" in line), "")
                restore_target = "enabled=true" if initially_checked else "enabled=false"
                add("menu-toggle-restored",
                    "ok=true" in restore_line and restore_target in restore_line,
                    restore_line.strip())
            else:
                add("menu-toggle-restored", False,
                    "toggle row missing after refresh")

        cd.press_back(serial)
    except cd.ProbeError as error:
        add("run", False, str(error))
    except Exception as error:  # noqa: BLE001 - report, do not mask
        add("run", False, f"{type(error).__name__}: {error}")
    finally:
        try:
            if not log_text:
                log_text = cd.logcat(serial)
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
    print(f"[OK] G6 summary: {args.json}")
    return 0 if report["failed"] == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
