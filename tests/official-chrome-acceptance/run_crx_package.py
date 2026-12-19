#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise the original signed CRX embedded in the test driver on a clean runtime.

Install the acceptance runtime, release loader and test drivers first. The IPC
driver must be built with --crx and --expected-id. No extension payload or
method is accepted via an intent. Run only on an unlocked test device.
"""
import argparse
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import re
import shlex
import threading
import time

import cem_device as cd
import run_g7_interaction as interaction


def phase(serial: str, name: str, digest: str) -> dict:
    suffix = {"install": "", "restore": "$Restore", "cleanup": "$Cleanup"}[name]
    file = "m3-report-package-" + name + ".json"
    path = interaction.DRIVER_FILES + "/" + file
    interaction.clear_remote(serial, path)
    if interaction.read_remote(serial, path) is not None:
        raise cd.ProbeError("stale package report")
    activity = interaction.DRIVER_PACKAGE + "/.PackageProbeActivity" + suffix
    interaction.start_activity(serial, shlex.quote(activity))
    report = interaction.wait_report(serial, file, "chromorph.crx-probe/1", 75)
    if report.get("phase") != "package-" + name or report.get("package", {}).get("sha256") != digest:
        raise cd.ProbeError("driver report does not identify the requested CRX")
    public = {k: report[k] for k in ("package", "verified_id", "version", "enabled",
                                     "chunks", "has_popup", "popup_origin_matches",
                                     "worker_observed", "ok", "error") if k in report}
    print(name, json.dumps(public, ensure_ascii=False), flush=True)
    return public


def open_test_page(serial: str) -> None:
    """Navigate a fresh regular tab to known, inert content via a temporary loopback port."""
    served = threading.Event()

    class Page(BaseHTTPRequestHandler):
        def do_GET(self):
            if self.path != "/probe":
                self.send_error(404)
                return
            body = b"<!doctype html><title>Extension probe</title><p>Extension probe</p>"
            self.send_response(200)
            self.send_header("Content-Type", "text/html")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(body)
            served.set()

        def log_message(self, *args):
            pass

    with ThreadingHTTPServer(("127.0.0.1", 0), Page) as server:
        forward = cd.adb(serial, ["reverse", "tcp:0", f"tcp:{server.server_port}"])
        port = int(forward.stdout.strip())
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            before = len(interaction.log_text(serial))
            url = f"http://127.0.0.1:{port}/probe"
            cd.open_url(serial, url)
            if not served.wait(15):
                raise cd.ProbeError("no request for the loopback document")
            interaction.wait_log_after(serial, "CEM host commit commit{url=" + url + ",",
                                       before, 15)
        finally:
            server.shutdown()
            thread.join()
            cd.adb(serial, ["reverse", "--remove", f"tcp:{port}"])


def popup_bounds(serial, page, before):
    # The ring can drop bytes before a live popup, even between two AX reads.
    # Require the unique popup from observe_action to still be the latest.
    log = interaction.log_text(serial)
    prefix = "CEM extension popup shown: "
    marker = prefix + page + " "
    if log.count(marker) != 1 or log.rfind(prefix) != log.index(marker):
        raise cd.ProbeError("popup no longer current")
    tail = log[log.index(marker):]
    layouts = re.findall("CEM popup surface layout: " + re.escape(page)
                         + r" size=(\d+)x(\d+) at=(\d+),(\d+)", tail)
    if not layouts or "CEM popup surface detached: " + page in tail:
        raise cd.ProbeError("missing live popup bounds")
    width, height, x, y = map(int, layouts[-1])
    return x, y, x + width, y + height


def checkboxes(serial, page, before):
    area = popup_bounds(serial, page, before)
    nodes = [n for n in cd._nodes(interaction.chrome_nodes(serial))
             if n["checkable"] == "true" and n["checked"] in ("false", "true")
             and interaction._inside(n["bounds"], area)]
    return nodes


def toggle_checkbox(serial: str, page: str, before: int) -> None:
    """Round-trip a single unambiguous checkbox in the disposable extension profile."""
    def find():
        nodes = checkboxes(serial, page, before)
        if len(nodes) != 1:
            raise cd.ProbeError(f"expected one visible popup checkbox, found {len(nodes)}")
        return nodes[0]

    node = find()
    for _ in range(2):
        offset = len(interaction.log_text(serial))
        interaction.activate_node(serial, node)
        interaction.wait_log_after(serial, "CEM remote page AX click: page=" + page, offset, 5)
        deadline = time.monotonic() + 8
        while time.monotonic() < deadline:
            updated = find()
            if updated["class"] == node["class"] and updated["checked"] != node["checked"]:
                node = updated
                break
            time.sleep(0.25)
        else:
            raise cd.ProbeError("popup checkbox did not change state")


def open_action(serial, title):
    deadline = time.monotonic() + 35
    while time.monotonic() < deadline:
        try:
            xml = interaction.chrome_nodes(serial)
        except cd.ProbeError:
            time.sleep(0.5)
            continue
        buttons = [n for n in cd._nodes(xml) if n["content-desc"] == title
                   and n["class"].endswith("ImageButton")]
        if len(buttons) == 1 and interaction.resumed_package(serial) == cd.CHROME_PACKAGE:
            break
        time.sleep(0.5)
    else:
        raise cd.ProbeError("unique extension toolbar action not found")
    previous = popup_ids(serial)
    interaction.activate_node(serial, buttons[0])
    return observe_action(serial, previous)


def popup_ids(serial):
    return set(re.findall(r"CEM extension popup shown: (\S+) ", interaction.log_text(serial)))


def observe_action(serial, previous):
    """A rotated log may shrink. Match the new runtime UUID, never a byte offset."""
    deadline = time.monotonic() + 25
    while time.monotonic() < deadline:
        fresh = popup_ids(serial) - previous
        if len(fresh) > 1:
            raise cd.ProbeError("ambiguous popup identity")
        if fresh:
            break
        time.sleep(.4)
    else:
        raise cd.ProbeError("no new popup ID")
    pid = fresh.pop()
    marker = 'CEM extension popup shown: ' + pid + ' '
    deadline = time.monotonic() + 20
    count = 0
    while time.monotonic() < deadline:
        text = interaction.log_text(serial)
        before = text.rfind(marker)
        if before < 0:
            raise cd.ProbeError("lost popup identity during observation")
        tail = text[before:]
        snapshots = re.findall("CEM remote page AX snapshot: page=" + re.escape(pid)
                               + r" nodes=(\d+) roots=(\d+) clicks=(\d+)", tail)
        if snapshots:
            count = int(snapshots[-1][0])
        if ("CEM popup surface detached: " + pid in tail
                or "engine service disconnected" in tail):
            raise cd.ProbeError("popup or runtime closed during observation")
        attached = re.search(r"CEM popup surface attached \d+x\d+: " + re.escape(pid), tail)
        if (attached and count > 1 and int(snapshots[-1][1]) > 0
                and int(snapshots[-1][2]) > 0):
            time.sleep(1)
            xml = interaction.chrome_nodes(serial)
            if ("CEM popup surface detached: " + pid not in interaction.log_text(serial)
                    and interaction.resumed_package(serial) == cd.CHROME_PACKAGE
                    and any(n["class"].endswith("WebView") for n in cd._nodes(xml))):
                return pid, before, {"ok": True, "surface": True, "ax_nodes": count,
                                     "clickable_nodes": int(snapshots[-1][2])}
        time.sleep(0.5)
    raise cd.ProbeError(f"no actionable popup content, last AX node count {count}")


def popup(serial: str, title: str, test_page: bool, toggle: bool, trial=None) -> dict:
    """Prove that the action is exposed in Chrome and that its renderer supplies AX nodes."""
    original = interaction.secure_get(serial, "enabled_accessibility_services")
    enabled = interaction.secure_get(serial, "accessibility_enabled")
    try:
        interaction.set_enabled_services(serial, original, (interaction.MENU_SERVICE_COMPONENT,))
        if trial:
            trial.open(serial)
        elif test_page:
            open_test_page(serial)
        else:
            cd.start_chrome(serial)
        pid, before, stats = open_action(serial, title)
        if trial:
            trial.exercise(serial, pid, before, title)
        elif toggle:
            toggle_checkbox(serial, pid, before)
        if not getattr(trial, 'popup_closed', False):
            cd.press_back(serial)
        return dict(stats, checkbox_roundtrip=toggle,
                    loopback_document=test_page and not getattr(trial, "public_https", False))
    finally:
        interaction.restore_setting(serial, "enabled_accessibility_services", original)
        interaction.restore_setting(serial, "accessibility_enabled", enabled)


def main(trial_factory=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial")
    parser.add_argument("--crx", type=Path, required=True)
    parser.add_argument("--popup-title", help="also exercise the specified toolbar action")
    parser.add_argument("--toggle-checkbox", action="store_true",
                        help="exercise a unique reversible popup checkbox on a disposable profile")
    parser.add_argument("--test-page", action="store_true",
                        help="open the action on a controlled HTTP page over adb reverse")
    parser.add_argument("--json", type=Path, required=True)
    args = parser.parse_args()
    if trial_factory and not (args.popup_title and args.test_page):
        parser.error("the document trial requires --popup-title and --test-page")
    if (args.test_page or args.toggle_checkbox) and not args.popup_title:
        parser.error("popup checks require --popup-title")
    if args.toggle_checkbox and not args.test_page:
        parser.error("the checkbox probe requires the controlled page")
    serial = cd.device_serial(args.serial)
    cd.require_unlocked(serial)
    digest = hashlib.sha256(args.crx.read_bytes()).hexdigest()
    report = {"schema": "chromorph.crx-device/1", "sha256": digest, "ok": False}
    try:
        cd.force_stop(serial, cd.CHROME_PACKAGE)
        cd.force_stop(serial, cd.ENGINE_PACKAGE)
        if args.popup_title:
            # An onInstalled worker can query the browser immediately.
            # Only an authenticated Chrome session may supply host data.
            before = len(interaction.log_text(serial))
            cd.start_chrome(serial)
            interaction.wait_log_after(serial, "CEM tab bridge attached to engine session",
                                       before, 30)
        install = report["install"] = phase(serial, "install", digest)
        if not install.get("ok"):
            raise cd.ProbeError("installation or registry check failed")
        cd.force_stop(serial, cd.CHROME_PACKAGE)
        cd.force_stop(serial, cd.ENGINE_PACKAGE)
        if cd.adb(serial, ["shell", "pidof", cd.ENGINE_PACKAGE], check=False).stdout.strip():
            raise cd.ProbeError("runtime process did not stop")
        # A restored worker may query tabs as soon as its registry is ready.
        # Keep the browser as the real host throughout both startup paths.
        if args.popup_title:
            before = len(interaction.log_text(serial))
            cd.start_chrome(serial)
            interaction.wait_log_after(serial, "CEM tab bridge attached to engine session",
                                       before, 30)
        restored = report["restore"] = phase(serial, "restore", digest)
        if not restored.get("ok"):
            raise cd.ProbeError("registry restore failed")
        if args.popup_title:
            if not restored["has_popup"] or not restored["popup_origin_matches"]:
                raise cd.ProbeError("restored action does not identify a popup of that origin")
            trial = None
            if trial_factory:
                report["document_trial"] = {}
                if install["package"].get("companions"):
                    report["document_trial"]["companion_ids"] = [
                        item["id"] for item in install["package"]["companions"]]
                trial = trial_factory(serial, install["package"]["id"], report["document_trial"])
            try:
                report["popup"] = popup(serial, args.popup_title, args.test_page,
                                        args.toggle_checkbox, trial)
            finally:
                if trial:
                    trial.close()
            print("popup", report["popup"])
        report["ok"] = True
    except (cd.ProbeError, OSError) as error:
        report["error"] = str(error).split("; tail=")[0][:400]
        print("FAIL", report["error"])
    finally:
        try:
            if report.get("install", {}).get("verified_id"):
                report["cleanup"] = phase(serial, "cleanup", digest)
                report["ok"] &= bool(report["cleanup"].get("ok"))
        except cd.ProbeError as error:
            report["ok"] = False
            report["cleanup"] = {"ok": False, "error": str(error)[:240]}
        finally:
            cd.force_stop(serial, cd.CHROME_PACKAGE)
            cd.force_stop(serial, cd.ENGINE_PACKAGE)
            cd.sleep_screen(serial)
            args.json.parent.mkdir(parents=True, exist_ok=True)
            args.json.write_text(json.dumps(report, indent=2, ensure_ascii=False)
                                 + "\n", encoding="utf-8")
    return 0 if report["ok"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
