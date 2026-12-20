#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""G7 acceptance: RemotePage interaction through native Android surfaces.

The chrome://extensions management page and extension action popups are
rendered by the independent extension runtime into a host Surface. This run
proves the interaction boundary on the live host:

  * the page's accessibility tree comes from the runtime's real
    ``WebContentsAccessibilityImpl`` and is served to TalkBack through the
    host's ``AccessibilityNodeProvider``;
  * with TalkBack and touch exploration enabled, an accessibility service
    invokes ACTION_CLICK through that provider to focus the page editor;
  * the host IME binds to a real ``InputConnection`` created by the page's
    ``ImeAdapterImpl``; a platform InputMethodService (test driver) delivers
    commitText/setComposingText/deleteSurrounding/setSelection through it;
  * long-press selection drives Chromium's real selection state and the host
    ActionMode runs WebContentsImpl editing commands (select all/copy/cut/
    paste);
  * hardware key events reach the page through the host view's key path;
  * the same boundary serves an extension action popup, whose own JavaScript
    records the edited text in chrome.storage.local.

The test-only IME driver (tests/ime-driver) is enabled for the run and the
previous default IME and accessibility-service list are restored afterwards.
The run never reads or writes the device password, force-stops its processes
and locks the screen.

    python tests/official-chrome-acceptance/run_g7_interaction.py

The device must be awake and unlocked, with the LSPosed module and the
extension runtime installed or installed through this run's APK arguments.
"""

from __future__ import annotations

import argparse
import base64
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
POPUP_ACTIVITY = DRIVER_PACKAGE + "/.ActionPopupActivity"
POPUP_CLEANUP_ACTIVITY = DRIVER_PACKAGE + "/.ActionPopupCleanupActivity"
POPUP_REPORT = "m3-report-action-popup.json"
POPUP_SCHEMA = "cem.ipcdriver-g7-popup/1"
POPUP_CLEANUP_REPORT = "m3-report-action-popup-cleanup.json"
POPUP_CLEANUP_SCHEMA = "cem.ipcdriver-g7-popup-cleanup/1"
IME_PACKAGE = "dev.cem.ime"
IME_ID = IME_PACKAGE + "/.ScriptedIme"
MENU_SERVICE_COMPONENT = IME_PACKAGE + "/.MenuAccessibilityService"
TALKBACK_COMPONENT = ("com.google.android.marvin.talkback/"
                      "com.google.android.marvin.talkback.TalkBackService")
FIXTURE_NAME = "CEM Engine Management Fixture"
POPUP_FIXTURE_NAME = "CEM Action Popup Fixture"
PAGE_LABEL = "Chromorph extensions page"
MANAGE_ROWS = ("管理扩展程序", "Manage extensions")
ENTRY_LABELS = ("扩展程序", "Extensions")
LOG_TAGS = "CEM CEMEngine CEMDRIVER CEMIME ChromorphExtRuntime"

DEFAULT_MODULE_APK = (REPO_ROOT / "builds" / "cem-module"
                      / "cem-loader-{}-debug.apk".format(json.loads(
                          (REPO_ROOT / "version.json").read_text(encoding="utf-8"))["version_name"]))
DEFAULT_ENGINE_APK = (REPO_ROOT / "builds" / "engine" / "extension-apk-arm64"
                      / "apks" / "ChromorphExtensionRuntime.apk")
DEFAULT_DRIVER_APK = REPO_ROOT / "builds" / "tests" / "ipc-driver" / "ipc-driver-debug.apk"
DEFAULT_IME_APK = REPO_ROOT / "builds" / "tests" / "ime-driver" / "ime-driver-debug.apk"

ACTION_SELECT_ALL = ("全选", "Select all")
ACTION_CUT = ("剪切", "Cut")
ACTION_COPY = ("复制", "Copy")
ACTION_PASTE = ("粘贴", "Paste")

# Driver roundtrip times (broadcast + adb + IME execution + log delivery),
# recorded as bounded interaction-latency evidence. They are an upper bound
# that includes the test harness itself, never a pure in-process measurement.
IME_LATENCIES: list[float] = []


# ---------------------------------------------------------------------------
# Device helpers
# ---------------------------------------------------------------------------

def read_remote(serial: str, path: str) -> str | None:
    proc = cd.su(serial, f"cat {path}")
    if proc.returncode != 0:
        return None
    return proc.stdout


def clear_remote(serial: str, path: str) -> None:
    cd.su(serial, f"rm -f {path}")


def install_apk(serial: str, apk: Path, label: str) -> str:
    if not apk.is_file():
        raise cd.ProbeError(f"{label} APK missing at {apk}")
    proc = cd.adb(serial, ["install", "-r", str(apk)], check=False, timeout=240)
    if proc.returncode != 0 or "Success" not in proc.stdout:
        raise cd.ProbeError(
            f"cannot install {label}: {proc.stdout}\n{proc.stderr}")
    return proc.stdout.strip().splitlines()[-1]


def wait_report(serial: str, name: str, schema: str, timeout: float) -> dict:
    path = f"{DRIVER_FILES}/{name}"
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


def start_activity(serial: str, activity: str) -> None:
    proc = cd.su(serial, f"am start -W -n {activity}")
    if proc.returncode != 0 or "Error" in proc.stdout:
        raise cd.ProbeError(
            f"cannot start {activity}: {proc.stdout}\n{proc.stderr}")


def find_node(xml: str, *, text: str | None = None,
              content_desc: str | None = None,
              clazz: str | None = None) -> dict | None:
    for node in cd._nodes(xml):
        if text is not None and node.get("text", "") == text:
            return node
        if content_desc is not None and node.get("content-desc", "") == content_desc:
            return node
        if clazz is not None and clazz in node.get("class", ""):
            return node
    return None


def has_text(xml: str, value: str) -> bool:
    return any(value in node.get("text", "")
               or value in node.get("content-desc", "")
               for node in cd._nodes(xml))


def find_editable(xml: str, within: tuple[int, int, int, int] | None = None) -> dict | None:
    """Finds an editable virtual node, optionally inside one screen rect."""
    for node in cd._nodes(xml):
        if ("EditText" not in node.get("class", "")
                or node.get("resource-id", "").endswith(":id/url_bar")):
            continue
        if within is not None:
            match = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]",
                             node.get("bounds", ""))
            if not match:
                continue
            left, top, right, bottom = (int(v) for v in match.groups())
            cx, cy = (left + right) // 2, (top + bottom) // 2
            if not (within[0] <= cx <= within[2]
                    and within[1] <= cy <= within[3]):
                continue
        return node
    return None


def bounds_rect(bounds: str) -> tuple[int, int, int, int] | None:
    """Parses a uiautomator bounds string into (left, top, right, bottom)."""
    match = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", bounds or "")
    if not match:
        return None
    return tuple(int(v) for v in match.groups())


def chrome_nodes(serial: str) -> str:
    """Query the bound service without disconnecting TalkBack via uiautomator."""
    result = cd.adb(serial, ["shell", "am", "broadcast", "-n",
                             IME_PACKAGE + "/.CommandReceiver",
                             "--es", "cmd", "chrome_nodes"], timeout=35)
    match = re.search(r'data="([A-Za-z0-9+/=]+)"', result.stdout)
    if not match:
        raise cd.ProbeError("Chrome accessibility driver did not return a snapshot")
    return base64.b64decode(match.group(1), validate=True).decode("utf-8")


def page_editor(serial: str, page_rect: tuple[int, int, int, int] | None) -> dict | None:
    """Finds the page's editable AX node inside the page content area.

    The host window also contains Chrome's omnibox, which is a real
    ``EditText``; scoping to the content rect keeps the acceptance script on
    the runtime page's own editor. The content rect is re-read on every call
    because showing the IME resizes or pans the host content area.
    """
    xml = chrome_nodes(serial)
    node = find_node(xml, content_desc=PAGE_LABEL)
    rect = bounds_rect(node["bounds"]) if node else page_rect
    return find_editable(xml, rect)


def _inside(bounds: str, rect: tuple[int, int, int, int]) -> bool:
    """Whether a uiautomator bounds string names a node inside a screen rect."""
    match = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", bounds or "")
    if not match:
        return False
    left, top, right, bottom = (int(v) for v in match.groups())
    cx, cy = (left + right) // 2, (top + bottom) // 2
    return rect[0] <= cx <= rect[2] and rect[1] <= cy <= rect[3]


def resumed_package(serial: str) -> str:
    proc = cd.adb(serial, ["shell", "dumpsys", "activity", "activities"],
                  check=False, timeout=30)
    match = re.search(
        r"(?:mResumedActivity|ResumedActivity|topResumedActivity)"
        r"[^\n]*?\s([A-Za-z0-9_.]+)/", proc.stdout)
    return match.group(1) if match else ""


def log_text(serial: str) -> str:
    return cd.logcat(serial, LOG_TAGS)


def log_checkpoint(serial: str) -> str:
    # Preserve only a short suffix in memory. The byte length of the logcat
    # ring is not monotonic. Missing or ambiguous anchors cannot prove input.
    text = log_text(serial)
    # Long layout records can have identical suffixes. Include the start of
    # each record (timestamp and process) rather than slicing the payload.
    anchor = ''.join(text.splitlines(keepends=True)[-3:])
    if not anchor or text.count(anchor) != 1:
        raise cd.ProbeError('no unique log checkpoint')
    return anchor


def wait_log_after(serial: str, needle: str, before_len: int | str,
                   timeout: float) -> str:
    deadline = time.time() + timeout
    last = ""
    while time.time() < deadline:
        text = log_text(serial)
        if isinstance(before_len, str):
            if not before_len or text.count(before_len) != 1:
                raise cd.ProbeError('lost log checkpoint')
            tail = text.partition(before_len)[2]
        else:
            tail = text[before_len:] if len(text) >= before_len else text
        if needle in tail:
            return tail
        last = tail
        time.sleep(0.4)
    raise cd.ProbeError(
        f"timed out waiting for log {needle!r}; tail={last[-400:]!r}")


def wait_log(serial: str, needle: str, timeout: float,
             before_len: int = 0) -> str:
    return wait_log_after(serial, needle, before_len, timeout)


def wait_ax_snapshot(serial: str, page_id: str | None, timeout: float) -> str:
    """Waits for a non-empty runtime AX snapshot line, optionally per page."""
    deadline = time.time() + timeout
    pattern = re.compile(r"CEM remote page AX snapshot: page=(\S+) nodes=(\d+)")
    last = ""
    while time.time() < deadline:
        last = log_text(serial)
        for line in last.splitlines():
            match = pattern.search(line)
            if not match or int(match.group(2)) <= 0:
                continue
            if page_id is None or match.group(1) == page_id:
                return line
        time.sleep(0.5)
    raise cd.ProbeError(
        "no non-empty AX snapshot" + ("" if page_id is None
                                     else f" for page {page_id}")
        + f"; tail={last[-500:]!r}")


def secure_get(serial: str, name: str) -> str:
    proc = cd.adb(serial, ["shell", "settings", "get", "secure", name],
                  check=False)
    return proc.stdout.strip()


def secure_put(serial: str, name: str, value: str) -> None:
    cd.adb(serial, ["shell", "settings", "put", "secure", name, value],
           check=False)


def secure_delete(serial: str, name: str) -> None:
    cd.adb(serial, ["shell", "settings", "delete", "secure", name], check=False)


def set_enabled_services(serial: str, base: str,
                         extras: tuple[str, ...]) -> None:
    components = [part for part in base.split(":") if part and part != "null"]
    for component in extras:
        if component not in components:
            components.append(component)
    secure_put(serial, "enabled_accessibility_services", ":".join(components))
    secure_put(serial, "accessibility_enabled", "1")


def enable_talkback(serial: str) -> None:
    current = secure_get(serial, "enabled_accessibility_services")
    set_enabled_services(serial, current,
                         (TALKBACK_COMPONENT, MENU_SERVICE_COMPONENT))


def wait_a11y_service(serial: str, component: str, timeout: float) -> bool:
    deadline = time.time() + timeout
    while time.time() < deadline:
        text = cd.su(serial, "dumpsys accessibility", timeout=30).stdout
        if component.split("/")[-1] in text and "touchExplorationEnabled=true" in text:
            return True
        time.sleep(1)
    return False


def restore_setting(serial: str, name: str, original: str) -> None:
    if original in ("", "null"):
        secure_delete(serial, name)
    else:
        secure_put(serial, name, original)


def set_ime(serial: str, ime_id: str) -> str:
    cd.adb(serial, ["shell", "ime", "enable", ime_id], check=False)
    cd.adb(serial, ["shell", "ime", "set", ime_id], check=False)
    return secure_get(serial, "default_input_method")


def ime_exec(serial: str, command: str, *, timeout: float = 15,
             **extras) -> str:
    """Broadcasts one command to the scripted IME; returns its result line."""
    marker = "CEMIME exec cmd=" + command + " "
    before = sum(1 for line in log_text(serial).splitlines()
                 if marker in line)
    started = time.time()
    args = ["shell", "am", "broadcast", "-n", IME_PACKAGE + "/.CommandReceiver",
            "--es", "cmd", command]
    for key, value in extras.items():
        args.extend(["--es" if isinstance(value, str) else "--ei",
                     key, str(value)])
    proc = cd.adb(serial, args, check=False, timeout=30)
    if proc.returncode != 0 or "Broadcast completed" not in proc.stdout:
        raise cd.ProbeError(
            f"IME command broadcast failed: {proc.stdout}{proc.stderr}")
    deadline = time.time() + timeout
    last = ""
    while time.time() < deadline:
        last = log_text(serial)
        lines = [line for line in last.splitlines() if marker in line]
        if len(lines) > before:
            IME_LATENCIES.append(time.time() - started)
            return lines[before]
        time.sleep(0.3)
    raise cd.ProbeError(
        f"IME command {command!r} produced no result; tail={last[-400:]!r}")


def a11y_dump(serial: str, timeout: float = 15) -> str:
    """Asks the service to report Chrome's editing controls and editor bounds.

    The floating ActionMode panel is a separate, non-focusable window that
    ``uiautomator dump`` (active window only) does not include; an
    accessibility service with flagRetrieveInteractiveWindows does.
    """
    before = len(log_text(serial))
    proc = cd.adb(serial, ["shell", "am", "broadcast",
                           "-n", IME_PACKAGE + "/.CommandReceiver",
                           "--es", "cmd", "a11y_dump"],
                  check=False, timeout=30)
    if proc.returncode != 0 or "Broadcast completed" not in proc.stdout:
        raise cd.ProbeError(
            f"a11y dump broadcast failed: {proc.stdout}{proc.stderr}")
    deadline = time.time() + timeout
    last = ""
    while time.time() < deadline:
        last = log_text(serial)
        tail = last[before:] if len(last) >= before else last
        header_at = tail.rfind("CEMIME a11y windows count=")
        if header_at >= 0 and (tail.rfind("CEMIME a11y node") > header_at
                               or tail.rfind("CEMIME a11y editable") > header_at):
            # The dump lines follow the header; give the service a moment to
            # finish logging before parsing.
            time.sleep(0.3)
            last = log_text(serial)
            return last[before:] if len(last) >= before else last
        time.sleep(0.3)
    raise cd.ProbeError(f"a11y dump produced no window log; tail={last[-300:]!r}")


def _a11y_click_once(serial: str, label: str,
                     timeout: float = 10) -> tuple[bool, str]:
    marker = "CEMIME a11y click label=" + label + " "
    before = sum(1 for line in log_text(serial).splitlines()
                 if marker in line)
    proc = cd.adb(serial, ["shell", "am", "broadcast",
                           "-n", IME_PACKAGE + "/.CommandReceiver",
                           "--es", "cmd", "a11y_click",
                           "--es", "text", label],
                  check=False, timeout=30)
    if proc.returncode != 0 or "Broadcast completed" not in proc.stdout:
        return False, "broadcast failed: " + proc.stdout.strip()[-120:]
    deadline = time.time() + timeout
    while time.time() < deadline:
        lines = [line for line in log_text(serial).splitlines()
                 if marker in line]
        if len(lines) > before:
            line = lines[before]
            return "ok=true" in line, line.strip()
        time.sleep(0.3)
    return False, "no result for " + label


def a11y_click(serial: str, labels: tuple[str, ...],
               timeout: float = 10) -> tuple[bool, str]:
    """Activates an ActionMode item through accessibility.

    The platform floating toolbar collapses items that do not fit into an
    overflow button; when the tab labels are not in the tree, open the
    localized overflow entry ("更多选项"/"More options") and look again.
    """
    last = ""
    for label in labels:
        ok, detail = _a11y_click_once(serial, label, timeout)
        if ok:
            return True, detail
        last = detail
    for overflow in ("更多选项", "More options", "More"):
        ok, detail = _a11y_click_once(serial, overflow, 5)
        if not ok:
            continue
        for label in labels:
            ok, detail = _a11y_click_once(serial, label, timeout)
            if ok:
                return True, detail
            last = detail
        break
    return False, "no actionable label among " + ", ".join(labels) \
        + "; last=" + last


def action_menu_labels(serial: str) -> list[str]:
    tail = a11y_dump(serial)
    present = []
    for label in (ACTION_SELECT_ALL + ACTION_CUT + ACTION_COPY + ACTION_PASTE):
        if label in tail:
            present.append(label)
    return present


def tap_bounds(serial: str, bounds: str) -> bool:
    return cd._tap_bounds(serial, bounds)


def activate_node(serial: str, node: dict) -> None:
    """Invoke the real Android AX action while TalkBack is bound.

    Injected adb taps can bypass touch exploration on production devices.
    Resolve a unique control in Chrome instead of clicking screen pixels.
    """
    result = cd.adb(serial, ["shell", "am", "broadcast", "-n",
                             IME_PACKAGE + "/.CommandReceiver",
                             "--es", "cmd", "activate_node",
                             "--es", "class", node["class"],
                             "--es", "bounds", node["bounds"]], timeout=30)
    if 'data="activated"' not in result.stdout:
        raise cd.ProbeError("Chrome AX control absent, ambiguous or click rejected")


def long_press_bounds(serial: str, bounds: str, duration_ms: int = 900) -> bool:
    match = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", bounds or "")
    if not match:
        return False
    left, top, right, bottom = (int(v) for v in match.groups())
    x = (left + right) // 2
    y = (top + bottom) // 2
    proc = cd.adb(serial, ["shell", "input", "swipe", str(x), str(y),
                           str(x), str(y), str(duration_ms)], check=False)
    return proc.returncode == 0


# ---------------------------------------------------------------------------
# Main
# ---------------------------------------------------------------------------

def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", default=None)
    parser.add_argument("--json", default=str(
        REPO_ROOT / "artifacts" / "official-chrome-g7-interaction.json"))
    parser.add_argument("--screenshot", default=str(
        REPO_ROOT / "artifacts" / "official-chrome-g7-interaction.png"))
    parser.add_argument("--logcat", default=str(
        REPO_ROOT / "artifacts" / "official-chrome-g7-interaction-logcat.txt"))
    parser.add_argument("--module-apk", default=str(DEFAULT_MODULE_APK))
    parser.add_argument("--engine-apk", default=str(DEFAULT_ENGINE_APK))
    parser.add_argument("--driver-apk", default=str(DEFAULT_DRIVER_APK))
    parser.add_argument("--ime-apk", default=str(DEFAULT_IME_APK))
    parser.add_argument("--skip-install", action="store_true")
    parser.add_argument("--keep-profile", action="store_true",
                        help="Use an already isolated runtime profile without clearing app data")
    args = parser.parse_args()

    serial = cd.device_serial(args.serial)
    report: dict = {
        "schema": "cem.official-chrome-g7-interaction/1",
        "serial": serial,
        "run_id": datetime.datetime.now(datetime.timezone.utc)
        .strftime("%Y%m%dT%H%M%SZ"),
        "checks": [],
        "failed": 0,
    }
    failures = 0
    log_capture = ""
    screenshot_saved = False
    original_ime = None
    original_enabled_imes = None
    original_services = None
    original_accessibility = None
    page_id = None
    popup_id = None

    def add(name: str, ok: bool, detail: str,
            status: str | None = None) -> None:
        nonlocal failures
        if status is None:
            status = "passed" if ok else "failed"
        report["checks"].append(
            {"check": name, "pass": bool(ok), "status": status,
             "detail": detail})
        if not ok:
            failures += 1
            report["failed"] = failures
        print(("PASS " if ok else "FAIL ") + name + " — " + detail)

    try:
        cd.require_unlocked(serial)
        original_ime = secure_get(serial, "default_input_method")
        original_enabled_imes = secure_get(serial, "enabled_input_methods")
        original_services = secure_get(serial, "enabled_accessibility_services")
        original_accessibility = secure_get(serial, "accessibility_enabled")
        package_dump = cd.adb(serial, ["shell", "dumpsys", "package",
                                       cd.CHROME_PACKAGE],
                              check=False, timeout=30).stdout
        match = re.search(r"versionName=(\S+)", package_dump)
        report["device"] = {
            "chrome": match.group(1) if match else "",
            "locale": cd.adb(serial, ["shell", "getprop", "persist.sys.locale"],
                             check=False).stdout.strip(),
        }

        cd.force_stop(serial, cd.CHROME_PACKAGE)
        cd.force_stop(serial, cd.ENGINE_PACKAGE)
        cd.force_stop(serial, DRIVER_PACKAGE)
        cd.force_stop(serial, IME_PACKAGE)
        if not args.skip_install:
            for apk, label in ((Path(args.module_apk), "loader module"),
                               (Path(args.engine_apk), "extension runtime"),
                               (Path(args.driver_apk), "acceptance driver"),
                               (Path(args.ime_apk), "IME driver")):
                line = install_apk(serial, apk, label)
                add("installed-" + label.replace(" ", "-"), True, line)

        for package, label in ((MODULE_PACKAGE, "loader module"),
                               (cd.ENGINE_PACKAGE, "extension runtime"),
                               (IME_PACKAGE, "IME driver"),
                               (DRIVER_PACKAGE, "acceptance driver")):
            ok = cd.package_installed(serial, package)
            add("prerequisite-" + label.replace(" ", "-"), ok,
                package + (" installed" if ok else " missing"))
            if not ok:
                raise cd.ProbeError(package + " is not installed")

        cd.force_stop(serial, cd.CHROME_PACKAGE)
        cd.force_stop(serial, cd.ENGINE_PACKAGE)
        cd.force_stop(serial, DRIVER_PACKAGE)
        report["profile_reset_requested"] = not args.keep_profile
        if not args.keep_profile:
            reset = cd.su(serial, f"pm clear {cd.ENGINE_PACKAGE}")
            reset_ok = reset.returncode == 0 and "Success" in reset.stdout
            add("profile-reset", reset_ok, (reset.stdout or reset.stderr).strip()[-120:])
            if not reset_ok:
                raise cd.ProbeError("runtime profile reset failed")
        clear_remote(serial, f"{DRIVER_FILES}/{INSTALL_REPORT}")
        clear_remote(serial, f"{DRIVER_FILES}/{POPUP_REPORT}")
        clear_remote(serial, f"{DRIVER_FILES}/{POPUP_CLEANUP_REPORT}")
        cd.logcat_clear(serial)

        # --- The management fixture is installed by the engine's real
        # unpacked installer, through the driver.
        cd.su(serial, f"am start -W -n {DRIVER_PACKAGE}/.InstallActivity")
        install = wait_report(serial, INSTALL_REPORT, INSTALL_SCHEMA, 90)
        add("management-fixture-installed",
            bool(install.get("ok")) and bool(install.get("id")),
            "ok=" + str(install.get("ok")) + " id=" + str(install.get("id")))

        cd.start_chrome(serial)
        wait_log(serial, "CEM toolbar entry injected", 60)
        add("toolbar-entry-injected", True, "host toolbar carries the entry")
        wait_log(serial, "CEM engine session", 60)

        # --- Open chrome://extensions as a real host tab.
        from run_g7_navigation import open_extensions_menu
        manage, _ = open_extensions_menu(serial)
        before = len(log_text(serial))
        tap_bounds(serial, manage["bounds"])
        wait_log_after(serial, "CEM extensions tab graft installs page",
                       before, 60)
        # The interaction subscription is established when the engine session
        # attaches, before the page is opened; look for it in the whole run.
        try:
            wait_log(serial, "CEM page interaction subscribed", 15)
            subscribed = True
        except cd.ProbeError:
            subscribed = False
        add("interaction-channel-subscribed", subscribed,
            "runtime page interaction events are authorized on the host"
            if subscribed else "interaction event subscription is missing")
        add("management-page-opened", True,
            "native page grafted into a real host tab")

        xml = cd.ui_xml(serial)
        page_node = find_node(xml, content_desc=PAGE_LABEL)
        add("management-page-in-host",
            page_node is not None and resumed_package(serial) == cd.CHROME_PACKAGE,
            "page=" + (page_node["bounds"] if page_node else "absent")
            + " resumed=" + (resumed_package(serial) or "unknown"))
        page_rect = bounds_rect(page_node["bounds"]) if page_node else None

        # The host passes its current Locale/theme through the engine bind
        # intent; the runtime applies it before starting its native stack and
        # the upstream WebUI renders with that configuration. The host locale
        # on this device is zh-Hans-CN, so the page's own strings must be the
        # upstream Chinese resources, not loader-provided text.
        try:
            wait_log(serial, "Host configuration applied:", 20)
        except cd.ProbeError:
            pass
        config_line = next((line for line in log_text(serial).splitlines()
                            if "Host configuration applied:" in line), "")
        host_locale = report["device"]["locale"]
        add("host-locale-theme-applied",
            "locale=" in config_line
            and (not host_locale or host_locale in config_line),
            config_line.strip() or "runtime did not report host configuration")

        # --- TalkBack: real accessibility service over the host provider. The
        # test menu driver is enabled alongside it so the floating ActionMode
        # panel (a separate non-focusable window) can be inspected and
        # activated through AccessibilityNodeInfo actions for this run.
        enable_talkback(serial)
        talkback_bound = wait_a11y_service(serial, "TalkBackService", 20)
        add("talkback-bound", talkback_bound,
            "TalkBack appears in enabled accessibility services"
            if talkback_bound else "TalkBack did not bind")
        if not talkback_bound:
            raise cd.ProbeError("TalkBack never bound")
        menu_bound = False
        deadline = time.time() + 20
        while time.time() < deadline:
            if "CEMIME a11y service connected" in log_text(serial):
                menu_bound = True
                break
            time.sleep(1)
        add("accessibility-menu-driver-bound", menu_bound,
            "test accessibility service connected"
            if menu_bound else "test accessibility service did not connect")
        if not menu_bound:
            raise cd.ProbeError("menu accessibility driver never connected")

        # The provider starts refreshing when an accessibility service first
        # queries the view; one dump triggers that query.
        snapshot = ""
        for _ in range(3):
            try:
                snapshot = wait_ax_snapshot(serial, None, 10)
                break
            except cd.ProbeError:
                xml = chrome_nodes(serial)
                time.sleep(1)
        if not snapshot:
            raise cd.ProbeError("no accessibility snapshot reached the host")
        match = re.search(r"page=(\S+) nodes=(\d+)", snapshot)
        page_id = match.group(1) if match else None
        add("ax-tree-present", page_id is not None,
            "runtime page=" + str(page_id) + " log=" + snapshot.strip()[-160:])

        # Give the first snapshot a moment to land, then read the host tree.
        deadline = time.time() + 20
        xml = ""
        fixture_visible = False
        editor = None
        search_tapped = False
        # The collapsed search button focuses the field as soon as it opens.
        # Bind the test IME before that click so we exercise a fresh connection.
        if set_ime(serial, IME_ID) != IME_ID:
            raise cd.ProbeError("cannot select the scripted IME")
        add("ime-driver-selected", True, IME_ID)
        activation_start = len(log_text(serial))
        while time.time() < deadline:
            xml = chrome_nodes(serial)
            fixture_visible = fixture_visible or has_text(xml, FIXTURE_NAME)
            editor = editor or find_editable(xml, page_rect)
            if fixture_visible and editor is not None:
                break
            # The real WebUI collapses search to an icon on narrow screens.
            # Activate the AX control before looking for the virtual editor.
            search = next((n for n in cd._nodes(xml)
                           if n["class"].endswith(".Button")
                           and n["text"] in ("搜索扩展程序", "Search extensions")
                           and page_rect and _inside(n["bounds"], page_rect)), None)
            if search and not search_tapped and editor is None and fixture_visible:
                activate_node(serial, search)
                search_tapped = True
            time.sleep(1)
        add("ax-page-content", fixture_visible,
            "fixture name visible in the host accessibility tree"
            if fixture_visible else "fixture name absent from the Chrome accessibility tree")
        add("ax-editable-node", editor is not None,
            "search editor=" + (editor["bounds"] if editor else "absent")
            + " class=" + (editor.get("class", "") if editor else ""))
        if host_locale.startswith("zh"):
            localized_text = "扩展"
        else:
            localized_text = "Extensions"
        # Scope the string to the management page's own bounds so a host
        # toolbar label cannot satisfy it; the WebUI strings must come from
        # the upstream resources the runtime loaded for the host Locale.
        localized = page_rect is not None and any(
            localized_text in node.get("text", "")
            and _inside(node["bounds"], page_rect) for node in cd._nodes(xml))
        add("upstream-page-locale", localized,
            "upstream page string " + localized_text
            + (" present" if localized else " absent")
            + " for host locale " + host_locale)
        if editor is None:
            raise cd.ProbeError(
                "no editable node in the management page accessibility tree")

        # Verify an actual virtual-node click and the resulting IME request
        # on this page, with Android touch exploration enabled.
        before_len = activation_start
        marker = "CEM remote page IME shown: page=" + str(page_id)
        if marker not in log_text(serial)[before_len:]:
            activate_node(serial, editor)
        interaction = wait_log_after(serial, marker, before_len, 15)
        ime_shown = "CEM remote page AX click: page=" + str(page_id) in interaction
        add("ax-activates-page-editor-with-talkback", ime_shown,
            "AX click and IME show on the same page with TalkBack bound")
        if not ime_shown:
            raise cd.ProbeError("page editor never requested the IME")

        try:
            start_line = wait_log_after(serial, "CEMIME startInput ", activation_start, 20)
        except cd.ProbeError:
            # Switching IME may stop the input session; re-activate the page
            # editor so the system binds the new IME to its connection.
            activate_node(serial, editor)
            try:
                start_line = wait_log_after(serial, "CEMIME startInput ", activation_start, 20)
            except cd.ProbeError:
                start_line = ""
        add("ime-bound-to-host-connection",
            "CEMIME startInput" in start_line and "pkg=com.android.chrome" in start_line,
            next((line for line in start_line.splitlines()
                  if "CEMIME startInput" in line), "").strip()
            or "no startInput log")

        # --- Real InputConnection editing through the platform IME.
        result = ime_exec(serial, "commit", text="hello")
        add("ime-commit-text", "ok=true" in result and "before=\"hello\"" in result,
            result.strip())
        ime_exec(serial, "composing", text="ni")
        result = ime_exec(serial, "composing", text="nihao")
        add("ime-set-composing", "ok=true" in result and "hellonihao" in result,
            result.strip())
        result = ime_exec(serial, "commit", text="你好")
        # commitText replaces the composing region.
        add("ime-commit-replaces-composition",
            "ok=true" in result and "hello你好" in result, result.strip())
        ime_exec(serial, "finish_composing")
        result = ime_exec(serial, "commit", text="!")
        result = ime_exec(serial, "delete", before=1)
        add("ime-delete-surrounding", "ok=true" in result
            and 'before="hello你好"' in result and "!" not in result, result.strip())
        result = ime_exec(serial, "set_selection", start=0, end=0)
        add("ime-set-selection", "ok=true" in result and "sel=0..0" in result,
            result.strip())
        result = ime_exec(serial, "commit", text="X")
        # The cursor sits after the inserted "X", so the connection reports
        # before="X" and after="hello..." separately.
        add("ime-insert-at-cursor", "ok=true" in result
            and 'before="X"' in result and 'after="hello' in result,
            result.strip())
        result = ime_exec(serial, "set_selection", start=0, end=1)
        add("ime-select-text", "ok=true" in result and "selected=\"X\"" in result,
            result.strip())
        result = ime_exec(serial, "editor_action", action=1)
        add("ime-editor-action", "ok=true" in result, result.strip())
        result = ime_exec(serial, "cursor_updates")
        add("ime-request-cursor-updates", "ok=true" in result, result.strip())

        # The edited text must be the real page content, not only the mirror.
        deadline = time.time() + 10
        ax_text_ok = False
        while time.time() < deadline:
            ax_xml = chrome_nodes(serial)
            if "Xhello" in ax_xml:
                ax_text_ok = True
                break
            time.sleep(1)
        add("ax-reflects-ime-text", ax_text_ok,
            "host AX tree carries the committed text"
            if ax_text_ok else "committed text absent from AX dump")

        # Batch edits: upstream ThreadedInputConnection asserts its dedicated
        # IME thread in beginBatchEdit/endBatchEdit, so the runtime must mirror
        # the nesting and refresh state at the outer close instead of calling
        # them from its UI-thread dispatcher (an assertion there would kill
        # the command and leave the batch unbalanced). The inserted "B" is
        # verified in the real AX tree, then removed so later assertions see
        # the same document text as before.
        ime_exec(serial, "set_selection", start=0, end=0)
        begin = ime_exec(serial, "begin_batch")
        mid = ime_exec(serial, "commit", text="B")
        end = ime_exec(serial, "end_batch")
        batch_ok = all("ok=true" in r for r in (begin, mid, end))
        deadline = time.time() + 10
        batch_ax_ok = False
        while time.time() < deadline:
            if "BXhello" in chrome_nodes(serial):
                batch_ax_ok = True
                break
            time.sleep(1)
        ime_exec(serial, "set_selection", start=1, end=1)
        ime_exec(serial, "delete", before=1)
        deadline = time.time() + 10
        restored = False
        while time.time() < deadline:
            ax_xml = chrome_nodes(serial)
            if "BXhello" not in ax_xml and "Xhello" in ax_xml:
                restored = True
                break
            time.sleep(1)
        add("ime-batch-edit", batch_ok and batch_ax_ok and restored,
            (begin + " | " + mid + " | " + end).strip()
            + " ax=" + str(batch_ax_ok) + " restored=" + str(restored))

        # --- Hardware key path: Chrome's focused view forwards KeyEvents to
        # the runtime's real WebContents. The IME may have resized the content
        # area, so re-read the page's own editor bounds first.
        editor = page_editor(serial, page_rect) or editor
        tap_bounds(serial, editor["bounds"])
        time.sleep(0.5)
        cd.adb(serial, ["shell", "input", "text", "z"], check=False)
        deadline = time.time() + 10
        hardware_ok = False
        state_line = ""
        while time.time() < deadline:
            state_line = ime_exec(serial, "state")
            if "z" in state_line:
                hardware_ok = True
                break
            time.sleep(0.5)
        add("hardware-key-forwarded", hardware_ok,
            state_line.strip() if state_line else "no key state observed")

        # --- Turn TalkBack off (its exploration gestures would consume the
        # long press) but keep the test accessibility driver bound so the
        # floating selection menu can be inspected and activated.
        base_services = ":".join(
            part for part in (original_services or "").split(":")
            if part and part != "null" and part != TALKBACK_COMPONENT)
        set_enabled_services(serial, base_services,
                             (MENU_SERVICE_COMPONENT,))
        time.sleep(2)
        enabled_now = secure_get(serial, "enabled_accessibility_services")
        add("talkback-off-for-touch",
            "TalkBackService" not in enabled_now
            and "MenuAccessibilityService" in enabled_now,
            "TalkBack removed; test accessibility driver kept enabled")

        # --- Selection ActionMode and WebContentsImpl editing commands.
        editor = page_editor(serial, page_rect) or editor
        before_len = len(log_text(serial))
        tap_bounds(serial, editor["bounds"])
        time.sleep(0.5)
        long_press_bounds(serial, editor["bounds"])
        selected = False
        for attempt in range(2):
            try:
                wait_log_after(serial, "CEM remote page selection ready",
                               before_len, 15)
                selected = True
                break
            except cd.ProbeError:
                editor = page_editor(serial, page_rect) or editor
                long_press_bounds(serial, editor["bounds"])
        add("selection-state-reached", selected,
            "long press produced a real selection/editable state"
            if selected else "no selection state after long press")
        if not selected:
            raise cd.ProbeError("selection state never reached")

        # The floating selection menu is its own non-focusable window; the
        # accessibility driver enumerates all interactive windows and
        # activates items through the same ACTION_CLICK TalkBack uses.
        labels = []
        for attempt in range(2):
            try:
                labels = action_menu_labels(serial)
            except cd.ProbeError:
                labels = []
            if labels:
                break
            long_press_bounds(serial, editor["bounds"])
            time.sleep(1.2)
        add("selection-actionmode-visible", bool(labels),
            "menu labels=" + ", ".join(labels) if labels
            else "no ActionMode label in any interactive window")
        menu_line = next((line for line in log_text(serial).splitlines()
                          if "CEM remote page ActionMode menu:" in line), "")
        add("actionmode-menu-items",
            "selectAll" in menu_line and "copy" in menu_line
            and "paste" in menu_line, menu_line.strip()
            or "no ActionMode menu log")

        before_len = len(log_text(serial))
        ok, detail = a11y_click(serial, ACTION_SELECT_ALL)
        if ok:
            try:
                wait_log_after(serial, "CEM remote page editing command: select_all",
                               before_len, 10)
                add("actionmode-select-all", True, detail)
            except cd.ProbeError as error:
                add("actionmode-select-all", False, str(error))
        else:
            add("actionmode-select-all", False, detail)

        # Cut through the floating menu. A long press may move the runtime
        # selection to the word under the finger before the menu appears, so
        # this checks the command and not which characters it consumed.
        editor = page_editor(serial, page_rect) or editor
        long_press_bounds(serial, editor["bounds"])
        time.sleep(1.2)
        before_len = len(log_text(serial))
        ok, detail = a11y_click(serial, ACTION_CUT)
        if ok:
            try:
                wait_log_after(serial, "CEM remote page editing command: cut",
                               before_len, 10)
                add("actionmode-cut", True, detail)
            except cd.ProbeError as error:
                add("actionmode-cut", False, str(error))
        else:
            add("actionmode-cut", False, detail)

        # Deterministically empty the editor through the InputConnection's
        # text-action contract, which uses the same WebContentsImpl commands.
        # The command executes asynchronously in the runtime, so the mirror is
        # polled until the real state event lands (bounded wait).
        ime_exec(serial, "context_menu", text="selectAll")
        result = ime_exec(serial, "context_menu", text="cut")
        add("context-menu-cut", "ok=true" in result, result.strip())
        state = ""
        deadline = time.time() + 8
        while time.time() < deadline:
            state = ime_exec(serial, "state")
            if 'before=""' in state:
                break
            time.sleep(0.4)
        add("cut-cleared-editor", 'before=""' in state, state.strip()[:200])

        # The editor is empty, so a long press cannot move a selection: the
        # floating menu's paste inserts the clipboard at the cursor.
        editor = page_editor(serial, page_rect) or editor
        long_press_bounds(serial, editor["bounds"])
        time.sleep(1.2)
        before_len = len(log_text(serial))
        ok, detail = a11y_click(serial, ACTION_PASTE)
        if ok:
            try:
                wait_log_after(serial, "CEM remote page editing command: paste",
                               before_len, 10)
                add("actionmode-paste", True, detail)
            except cd.ProbeError as error:
                add("actionmode-paste", False, str(error))
        else:
            add("actionmode-paste", False, detail)
        state = ""
        deadline = time.time() + 8
        while time.time() < deadline:
            state = ime_exec(serial, "state")
            if 'before="' in state and 'before=""' not in state:
                break
            time.sleep(0.4)
        add("paste-restored-editor", 'before="' in state
            and 'before=""' not in state, state.strip()[:200])

        # The InputConnection text-action contract: select all, copy, collapse
        # and paste must duplicate the editor content through the same real
        # WebContentsImpl commands. This path is deterministic: no long press
        # changes the selection between the operations.
        ime_exec(serial, "context_menu", text="selectAll")
        result = ime_exec(serial, "context_menu", text="copy")
        add("ime-context-copy", "ok=true" in result, result.strip())
        ime_exec(serial, "set_selection", start=0, end=0)
        result = ime_exec(serial, "context_menu", text="paste")
        add("ime-context-paste", "ok=true" in result, result.strip())
        # Earlier gestures may have replaced the leading "X", so count the
        # stable word the composition steps produced, not the whole prefix.
        # Paste runs asynchronously in the runtime; poll for the real state.
        state = ""
        deadline = time.time() + 8
        while time.time() < deadline:
            state = ime_exec(serial, "state")
            if state.count("hello") >= 2:
                break
            time.sleep(0.4)
        add("copy-paste-duplicated-text", state.count("hello") >= 2,
            state.strip()[:240])

        png = cd.adb_bytes(serial, ["exec-out", "screencap", "-p"], timeout=60)
        if png[:8] == b"\x89PNG\r\n\x1a\n":
            Path(args.screenshot).write_bytes(png)
            screenshot_saved = True
        add("screenshot-captured", screenshot_saved, args.screenshot)
        add("interaction-stays-in-chrome",
            resumed_package(serial) == cd.CHROME_PACKAGE,
            "resumed=" + (resumed_package(serial) or "unknown"))

        # Bounded-interaction evidence: the page channel is one-in-flight with
        # a capped queue, so a saturated path would log a rejection rather than
        # grow. Snapshot count shows the provider's 1 s refresh cadence under
        # the real accessibility service.
        text = log_text(serial)
        ax_snapshots = text.count("CEM remote page AX snapshot:")
        queue_full = text.count("page interaction queue full")
        mem = {}
        for package in (cd.CHROME_PACKAGE, cd.ENGINE_PACKAGE):
            out = cd.adb(serial, ["shell", "dumpsys", "meminfo", package],
                         check=False, timeout=30).stdout
            match = re.search(r"TOTAL PSS:\s+(\d+)", out)
            if match:
                mem[package] = int(match.group(1))
        latencies = sorted(IME_LATENCIES)
        p50 = latencies[len(latencies) // 2] if latencies else 0.0
        pmax = latencies[-1] if latencies else 0.0
        report["performance"] = {
            "ax_snapshots": ax_snapshots,
            "interaction_queue_full": queue_full,
            "ime_command_roundtrip_p50_ms": round(p50 * 1000, 1),
            "ime_command_roundtrip_max_ms": round(pmax * 1000, 1),
            "total_pss_kb": mem,
        }
        add("interaction-queue-never-saturated", queue_full == 0,
            "ax snapshots=" + str(ax_snapshots)
            + " queue-full=" + str(queue_full)
            + " ime p50/max=" + str(round(p50 * 1000, 1)) + "/"
            + str(round(pmax * 1000, 1)) + " ms"
            + " pss=" + json.dumps(mem))

        # --- Extension action popup: the same boundary on a second surface.
        start_activity(serial, POPUP_ACTIVITY)
        popup_report = wait_report(serial, POPUP_REPORT, POPUP_SCHEMA, 120)
        add("popup-fixture-installed",
            bool(popup_report.get("ok")) and bool(popup_report.get("has_popup")),
            "has_popup=" + str(popup_report.get("has_popup"))
            + " url=" + str(popup_report.get("popup_url")))

        deadline = time.time() + 45
        popup_button = None
        while time.time() < deadline:
            xml = chrome_nodes(serial)
            popup_button = find_node(xml, content_desc=POPUP_FIXTURE_NAME)
            if popup_button is not None:
                break
            time.sleep(1)
        add("popup-button-injected", popup_button is not None,
            popup_button["bounds"] if popup_button else "button absent")
        if popup_button is None:
            raise cd.ProbeError("popup action button never appeared")

        # Exercise the toolbar AX click while TalkBack is bound.
        enable_talkback(serial)
        if not wait_a11y_service(serial, "TalkBackService", 20):
            raise cd.ProbeError("TalkBack did not resume touch exploration")
        time.sleep(3)
        # The toolbar may have completed a layout animation while TalkBack
        # rebound. Resolve the current bounds from the accessibility service.
        popup_button = find_node(chrome_nodes(serial), content_desc=POPUP_FIXTURE_NAME)
        if popup_button is None:
            raise cd.ProbeError("popup action unavailable after TalkBack rebound")
        before_len = len(log_text(serial))
        activate_node(serial, popup_button)
        popup_shown = bool(wait_log_after(serial, "CEM extension popup shown",
                                          before_len, 15))
        add("ax-opens-popup-with-talkback", popup_shown,
            "popup shown after Android AX click with TalkBack bound"
            if popup_shown else "popup never shown")
        if not popup_shown:
            raise cd.ProbeError("extension popup did not open")

        # The popup window only presents after the authenticated popupState
        # response carries the runtime's live RenderFrameHost proof.  Require
        # the structured origin/site values in the host log so this device
        # check cannot pass on a surface-only or URL-only placeholder.
        renderer_line = next(
            (line for line in log_text(serial)[before_len:].splitlines()
             if "CEM extension popup renderer verified:" in line), "")
        renderer_match = re.search(
            r"renderer verified: origin=(\S+) site=(\S+)", renderer_line)
        expected_origin = "chrome-extension://" + str(popup_report.get("id"))
        site_origin = (renderer_match.group(2).rstrip("/")
                       if renderer_match else "")
        renderer_ok = bool(renderer_match and
                           renderer_match.group(1) == expected_origin and
                           site_origin == expected_origin)
        add("popup-renderer-evidence", renderer_ok,
            renderer_line.strip() if renderer_line else
            "renderer proof log absent")
        if not renderer_ok:
            raise cd.ProbeError("popup renderer evidence was not verified")

        shown_text = log_text(serial)[before_len:]
        shown_line = next((line for line in shown_text.splitlines()
                           if "CEM extension popup shown" in line), "")
        match = re.search(r"shown: (\S+) size=(\d+)x(\d+) at=(-?\d+),(-?\d+)",
                          shown_line)
        popup_id = match.group(1) if match else None
        if not popup_id:
            raise cd.ProbeError("missing runtime popup identity")
        popup_rect = None
        add("popup-surface-attached",
            bool(re.search(r"CEM popup surface attached \d+x\d+: " + re.escape(popup_id),
                           wait_log_after(serial, "CEM popup surface attached", before_len, 10))),
            "surface attached log present")

        try:
            snapshot = wait_ax_snapshot(serial, popup_id, 20)
            add("popup-ax-tree", True, snapshot.strip()[-160:])
        except cd.ProbeError as error:
            add("popup-ax-tree", False, str(error))

        deadline = time.time() + 15
        popup_editor = None
        while time.time() < deadline:
            # showAsDropDown runs before the first layout and the renderer
            # can resize its Surface again once CSS has been applied.
            layouts = re.findall(r"CEM popup surface layout: " + re.escape(popup_id)
                                 + r" size=(\d+)x(\d+) at=(-?\d+),(-?\d+)", log_text(serial))
            if not layouts:
                time.sleep(0.5)
                continue
            width, height, left, top = map(int, layouts[-1])
            popup_rect = (left, top, left + width, top + height)
            xml = chrome_nodes(serial)
            if find_node(xml, text="CEM Popup Ready"):
                popup_editor = find_editable(xml, popup_rect)
            if popup_editor is not None:
                break
            time.sleep(1)
        add("popup-editor-node", popup_editor is not None,
            popup_editor["bounds"] if popup_editor else "no editable node in popup")

        popup_ime = False
        if popup_editor is not None:
            before_len = len(log_text(serial))
            activate_node(serial, popup_editor)
            marker = "CEM remote page IME shown: page=" + popup_id
            try:
                tail = wait_log_after(serial, marker, before_len, 15)
                popup_ime = "CEM remote page AX click: page=" + popup_id in tail
            except cd.ProbeError:
                popup_ime = False
        add("popup-ime-shown", popup_ime,
            "popup editor requested the host IME"
            if popup_ime else "no IME request from popup editor")

        if popup_ime:
            result = ime_exec(serial, "commit", text="popup")
            add("popup-ime-commit", "ok=true" in result
                and 'before="popup"' in result, result.strip())
            deadline = time.time() + 10
            popup_ax_text = False
            while time.time() < deadline:
                xml = chrome_nodes(serial)
                node = find_node(xml, text="popup")
                if node is not None and (popup_rect is None
                                         or _inside(node["bounds"], popup_rect)):
                    popup_ax_text = True
                    break
                time.sleep(1)
            add("popup-ax-reflects-text", popup_ax_text,
                "popup AX tree carries the committed text"
                if popup_ax_text else "edited text absent from popup AX dump")
        else:
            add("popup-ime-commit", False, "not covered: popup editor never bound",
                status="not-covered")
            add("popup-ax-reflects-text", False,
                "not covered: popup editor never bound", status="not-covered")

        cd.press_back(serial)
        time.sleep(1)
        start_activity(serial, POPUP_CLEANUP_ACTIVITY)
        cleanup = wait_report(serial, POPUP_CLEANUP_REPORT,
                              POPUP_CLEANUP_SCHEMA, 120)
        records = list((cleanup.get("storage") or {}).values())
        record = records[0] if records and isinstance(records[0], dict) else {}
        add("popup-document-observed-edit",
            int(record.get("inputs") or 0) > 0
            and "popup" in str(record.get("last_value", "")),
            "inputs=" + str(record.get("inputs"))
            + " last_value=" + str(record.get("last_value"))[:80])
        tab_checks = record.get("tab_checks") or {}
        for check in ("ordered", "current", "window", "scrubbed", "filtered",
                      "unsupported", "disconnected"):
            add("popup-tabs-query-" + check, tab_checks.get(check) is True,
                "storage-only popup, tabs.query " + check)
        add("popup-fixture-uninstalled", bool(cleanup.get("ok")),
            "cleanup ok=" + str(cleanup.get("ok")))

        # --- Lifecycle: killing the runtime must fail closed in the host
        # (explicit bridge failure, Chrome intact, no replay of old requests),
        # and a fresh Chrome start must establish a new authenticated session.
        # The cleanup activity can return to the launcher. Bring Chrome back
        # before killing the service, then require the same host process.
        if resumed_package(serial) != cd.CHROME_PACKAGE:
            cd.start_chrome(serial)
            time.sleep(2)
        def host_pid():
            return cd.adb(serial, ["shell", "pidof", cd.CHROME_PACKAGE],
                          check=False).stdout.strip()
        original_pid = host_pid()
        if not original_pid or resumed_package(serial) != cd.CHROME_PACKAGE:
            raise cd.ProbeError("Chrome not in foreground before engine death test")
        before_len = len(log_text(serial))
        cd.force_stop(serial, cd.ENGINE_PACKAGE)
        try:
            wait_log_after(serial, "CEM engine bridge:", before_len, 20)
            bridge_failure = True
        except cd.ProbeError:
            bridge_failure = False
        add("binder-death-reported", bridge_failure,
            "host reported the lost engine bridge"
            if bridge_failure else "no bridge failure log after runtime kill")
        time.sleep(1.5)
        add("host-survives-engine-death",
            host_pid() == original_pid and resumed_package(serial) == cd.CHROME_PACKAGE,
            "resumed=" + (resumed_package(serial) or "unknown"))
        before_len = len(log_text(serial))
        cd.force_stop(serial, cd.CHROME_PACKAGE)
        cd.start_chrome(serial)
        try:
            wait_log_after(serial, "CEM engine session", before_len, 90)
            rebound = True
        except cd.ProbeError:
            rebound = False
        add("engine-rebinds-after-restart", rebound,
            "new engine session established after Chrome restart"
            if rebound else "no new engine session after Chrome restart")

        log_capture = log_text(serial)
    except cd.ProbeError as error:
        add("run", False, str(error))
    except Exception as error:  # noqa: BLE001 - report, do not mask
        add("run", False, f"{type(error).__name__}: {error}")
    finally:
        try:
            if not log_capture:
                log_capture = log_text(serial)
            Path(args.logcat).write_text(log_capture, encoding="utf-8")
        except Exception:  # noqa: BLE001
            pass
        try:
            if original_ime not in (None, "", "null"):
                cd.adb(serial, ["shell", "ime", "set", original_ime],
                       check=False)
            if original_enabled_imes is not None:
                enabled = {entry.split(";")[0] for entry in original_enabled_imes.split(":")}
                if IME_ID not in enabled:
                    cd.adb(serial, ["shell", "ime", "disable", IME_ID], check=False)
                if secure_get(serial, "enabled_input_methods") != original_enabled_imes:
                    restore_setting(serial, "enabled_input_methods", original_enabled_imes)
            if original_services is not None:
                restore_setting(serial, "enabled_accessibility_services",
                                original_services)
            if original_accessibility is not None:
                restore_setting(serial, "accessibility_enabled",
                                original_accessibility)
            report["settings_restored"] = all(
                value is None or secure_get(serial, key) == value
                for key, value in (("default_input_method", original_ime),
                                   ("enabled_input_methods", original_enabled_imes),
                                   ("enabled_accessibility_services", original_services),
                                   ("accessibility_enabled", original_accessibility)))
            if not report["settings_restored"]:
                add("settings-restore", False, "input or accessibility settings changed")
        except Exception as error:  # noqa: BLE001
            add("settings-restore", False, type(error).__name__)
        cd.force_stop(serial, cd.CHROME_PACKAGE)
        cd.force_stop(serial, cd.ENGINE_PACKAGE)
        cd.force_stop(serial, DRIVER_PACKAGE)
        cd.force_stop(serial, IME_PACKAGE)
        cd.sleep_screen(serial)

    report["page_id"] = page_id
    report["popup_id"] = popup_id
    report["screenshot"] = args.screenshot if screenshot_saved else None
    report["logcat"] = args.logcat
    report["passed"] = len(report["checks"]) - report["failed"]
    Path(args.json).write_text(json.dumps(report, ensure_ascii=False, indent=2)
                               + "\n", encoding="utf-8")
    print(f"[INFO] {report['passed']} passed, {report['failed']} failed")
    print(f"[OK] G7 interaction summary: {args.json}")
    return 0 if report["failed"] == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
