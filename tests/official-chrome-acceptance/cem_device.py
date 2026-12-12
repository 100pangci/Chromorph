#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Device helpers shared by the official-Chrome host-bridge acceptance runs.

Two pieces of the run must not be re-invented in every script:

  * reading the engine's ``chrome.storage.local`` evidence directly from the
    real LevelDB write-ahead log, and
  * provisioning the acceptance fixture through the engine's *own* persisted
    unpacked-restore record (root only, on the test device).

The storage reader is deliberately tiny: Chromium writes one JSON string per
storage key as a LevelDB value, and a short run never compacts the write-ahead
log. No Chromium code is reimplemented; only the container is decoded.
"""

from __future__ import annotations

import base64
import hashlib
import json
import os
import re
import shlex
import struct
import subprocess
import sys
import time
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
ENGINE_PACKAGE = "org.chromorph.extension_runtime"
CHROME_PACKAGE = "com.android.chrome"
CHROME_ACTIVITY = CHROME_PACKAGE + "/com.google.android.apps.chrome.Main"
FIXTURE_DIR = REPO_ROOT / "tests" / "fixtures" / "extensions" / "host-bridge"
# The standalone runtime's own profile root (DIR_ANDROID_APP_DATA under the
# Service-only APK). The Phase 7 EngineHost used app_chrome/Default; every
# acceptance path below reads the runtime's current profile.
ENGINE_PROFILE = (f"/data/user/0/{ENGINE_PACKAGE}"
                  "/app_chromorph_extension_runtime/extension_profile")
ENGINE_STAGING = f"/data/user/0/{ENGINE_PACKAGE}/files/cem/extension-staging/host-bridge"


class ProbeError(Exception):
    pass


def adb(serial: str, args: list[str], *, check: bool = True,
        timeout: int = 60) -> subprocess.CompletedProcess:
    cmd = ["adb", "-s", serial] + args
    proc = subprocess.run(cmd, capture_output=True, text=True,
                          errors="replace", timeout=timeout)
    if check and proc.returncode != 0:
        raise ProbeError(f"{' '.join(cmd)} failed: {proc.stderr.strip()}")
    return proc


def adb_bytes(serial: str, args: list[str], *, timeout: int = 60) -> bytes:
    cmd = ["adb", "-s", serial] + args
    proc = subprocess.run(cmd, capture_output=True, timeout=timeout)
    if proc.returncode != 0:
        raise ProbeError(f"{' '.join(cmd)} failed: "
                         f"{proc.stderr.decode(errors='replace').strip()}")
    return proc.stdout


def su(serial: str, command: str, *, check: bool = False,
       timeout: int = 60) -> subprocess.CompletedProcess:
    # ``adb shell`` joins its argv into one command line that the device shell
    # parses again. Without quoting here, a command containing spaces/globs
    # (the storage directory is "Local Extension Settings/...") is split before
    # ``su`` sees it; shlex.quote keeps the whole command as one argument to
    # ``su -c``, which then runs it in its own shell.
    return adb(serial, ["shell", "su", "-c", shlex.quote(command)],
               check=check, timeout=timeout)


def device_time_ms(serial: str) -> int:
    """The device's own wall clock in epoch milliseconds.

    Extension storage timestamps come from the device's ``Date.now()``; the
    acceptance host clock may differ slightly, so evidence windows are bounded
    with this value instead of the host clock.
    """
    out = adb(serial, ["shell", "date", "+%s%3N"]).stdout.strip()
    try:
        return int(out)
    except ValueError:
        secs = adb(serial, ["shell", "date", "+%s"]).stdout.strip()
        return int(secs) * 1000


def device_serial(requested: str | None) -> str:
    proc = subprocess.run(["adb", "devices"], capture_output=True, text=True)
    devices = [line.split()[0] for line in proc.stdout.splitlines()[1:]
               if line.strip() and line.split()[1:2] == ["device"]]
    if requested:
        if requested not in devices:
            raise ProbeError(f"device {requested} is not connected")
        return requested
    if not devices:
        raise ProbeError("no adb device is connected")
    if len(devices) > 1:
        raise ProbeError("more than one device is connected; use --serial")
    return devices[0]


def package_installed(serial: str, package: str) -> bool:
    proc = adb(serial, ["shell", "pm", "path", package], check=False)
    return proc.returncode == 0 and "package:" in proc.stdout


def force_stop(serial: str, package: str) -> None:
    adb(serial, ["shell", "am", "force-stop", package], check=False)


def sleep_screen(serial: str) -> None:
    adb(serial, ["shell", "input", "keyevent", "KEYCODE_SLEEP"], check=False)


def screen_interactive(serial: str) -> bool:
    proc = su(serial, "dumpsys window policy", timeout=30)
    text = proc.stdout
    return "INTERACTIVE_STATE_AWAKE" in text and "mKeyguardOccluded=false" in text


def require_unlocked(serial: str) -> None:
    """The run must not carry the device password.

    Chrome ignores VIEW intents while the shade/keyguard is up, so the
    operator unlocks the device before starting the run. The script refuses to
    guess at a PIN.
    """
    proc = su(serial, "dumpsys window policy", timeout=30)
    text = proc.stdout
    if "INTERACTIVE_STATE_AWAKE" not in text:
        raise ProbeError("device is asleep; wake and unlock it against the "
                         "captured loopback page before this run")
    focus = adb(serial, ["shell", "dumpsys window"], check=False).stdout
    if "NotificationShade" in focus.split("mCurrentFocus=")[-1][:120]:
        raise ProbeError("the notification shade/keyguard is in front; the "
                         "operator must unlock the device first (this script "
                         "never holds the password)")


def read_remote_bytes(serial: str, path: str) -> bytes | None:
    proc = su(serial, f"cat '{path}'", timeout=60)
    if proc.returncode != 0:
        return None
    return proc.stdout.encode("latin-1", errors="replace")


def read_remote_text(serial: str, path: str) -> str | None:
    proc = su(serial, f"cat '{path}'", timeout=60)
    return proc.stdout if proc.returncode == 0 else None


# ---------------------------------------------------------------------------
# Fixture identity and provisioning
# ---------------------------------------------------------------------------

def fixture_extension_id() -> str:
    """The stable unpacked id from the fixture's manifest `key` (Chromium's
    algorithm: SHA-256 of the DER public key, first 32 hex nibbles mapped
    a-p)."""
    manifest = json.loads((FIXTURE_DIR / "manifest.json").read_text())
    key = base64.b64decode(manifest["key"])
    digest = hashlib.sha256(key).hexdigest()[:32]
    return "".join(chr(ord("a") + int(ch, 16)) for ch in digest)


def fixture_zip_bytes() -> bytes:
    import io
    import zipfile
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w", zipfile.ZIP_DEFLATED) as archive:
        for path in sorted(p for p in FIXTURE_DIR.rglob("*") if p.is_file()):
            archive.writestr(str(path.relative_to(FIXTURE_DIR)),
                             path.read_bytes())
    return buffer.getvalue()


def engine_uid(serial: str) -> int:
    """The engine's uid as the package manager reports it.

    Android 17's ``dumpsys package`` no longer prints ``userId=``; the
    ``pm list packages -U`` line (``package:name uid:NNNN``) is stable across
    versions, so it is the primary source.
    """
    text = adb(serial, ["shell", "pm", "list", "packages", "-U",
                        ENGINE_PACKAGE], timeout=30).stdout
    for token in text.split():
        if token.startswith("uid:") and token[4:].isdigit():
            return int(token[4:])
    text = adb(serial, ["shell", "dumpsys", "package", ENGINE_PACKAGE],
               timeout=30).stdout
    for token in text.replace(",", " ").split():
        if token.startswith("userId=") and token[7:].isdigit():
            return int(token[7:])
    raise ProbeError("cannot resolve the engine host uid")


def engine_data_category(serial: str) -> str:
    """The SELinux MLS category set Android assigned to the engine's data dir.

    Root-created files must carry the same categories as the directory they
    live in; plain restorecon drops them and the engine process then cannot
    open its own staging files.
    """
    proc = su(serial, f"ls -Zd {ENGINE_PROFILE}", check=False)
    line = proc.stdout.strip()
    if "app_data_file:s0:" not in line:
        raise ProbeError("cannot read the engine data directory context: " + line)
    return line.split("app_data_file:s0:", 1)[1].split()[0]


def staging_path(name: str = "host-bridge") -> str:
    return f"/data/data/{ENGINE_PACKAGE}/files/cem/extension-staging/{name}"


def stage_fixture_dir(serial: str, name: str, fixture_dir: Path) -> str:
    """Places one fixture in its own staging root and records it in the
    engine's own restore file.

    This is exactly the state an IPC install leaves behind: the engine's
    ``cem-ipc-unpacked.txt`` names directories under its staging root, and
    the next engine process start loads them through the real
    ``UnpackedInstaller``. The acceptance runs use it because the productive
    ACL admits only Chrome and therefore has no management caller. The
    fixture itself is still parsed and installed by Chromium, not by this
    script.

    Each fixture gets a distinct directory, so several extensions can be
    installed at once (the tab/message fixture and the DNR rules fixture).
    """
    import io
    import tarfile
    staging = staging_path(name)
    buffer = io.BytesIO()
    with tarfile.open(fileobj=buffer, mode="w") as archive:
        for path in sorted(p for p in fixture_dir.rglob("*") if p.is_file()):
            archive.add(path, arcname=str(path.relative_to(fixture_dir)))
    local = REPO_ROOT / "builds" / "tests" / f"{name}-fixture.tar"
    local.parent.mkdir(parents=True, exist_ok=True)
    local.write_bytes(buffer.getvalue())
    adb(serial, ["push", str(local), f"/data/local/tmp/{name}-fixture.tar"],
        check=True)
    uid = engine_uid(serial)
    category = engine_data_category(serial)
    # Extraction overwrites the fixture files in place; the directory is
    # never deleted, so a rerun cannot destroy anything that belongs to the
    # engine profile.
    script = (
        "set -e; "
        f"mkdir -p {staging}; "
        f"tar -xf /data/local/tmp/{name}-fixture.tar -C {staging}; "
        f"chown -R {uid}:{uid} {staging}; "
        f"chmod -R u=rwX,go= {staging}; "
        f"chcon -R u:object_r:app_data_file:s0:{category} {staging}"
    )
    proc = su(serial, script, check=False)
    check = su(serial, f"ls {staging}/manifest.json", check=False)
    if check.returncode != 0 or "manifest.json" not in check.stdout:
        raise ProbeError(
            "cannot stage the fixture through the device's tar:\n"
            + proc.stdout + proc.stderr)
    record = f"{ENGINE_PROFILE}/cem-ipc-unpacked.txt"
    current = read_remote_text(serial, record) or ""
    if staging not in [line.strip() for line in current.splitlines()]:
        # The record lives inside the engine's categorized app-data tree. A
        # root shell (Magisk, s0) may not rewrite that inode, so only when the
        # entry is actually missing is a write attempted, and ownership is
        # fixed only if the write left the file root-owned.
        lines = [line for line in current.splitlines() if line.strip()]
        lines.append(staging)
        payload = "\n".join(lines) + "\n"
        tmp = f"/data/local/tmp/cem-unpacked-record-{name}.txt"
        local_record = REPO_ROOT / "builds" / "tests" / f"cem-unpacked-record-{name}.txt"
        local_record.write_text(payload)
        adb(serial, ["push", str(local_record), tmp], check=True)
        script = (
            f"set -e; cp {tmp} {record}; "
            f"owner=$(stat -c %u {record}); "
            f"if [ \"$owner\" != \"{uid}\" ]; then "
            f"chcon u:object_r:app_data_file:s0 {record}; "
            f"chown {uid}:{uid} {record}; "
            f"chcon u:object_r:app_data_file:s0:{category} {record}; fi; "
            f"chmod 600 {record}"
        )
        proc = su(serial, script, check=False)
        if proc.returncode != 0:
            raise ProbeError("cannot write the engine restore record: "
                             + proc.stdout + proc.stderr)
    check = read_remote_text(serial, record)
    if check is None or staging not in check:
        raise ProbeError("the engine restore record does not name the fixture")
    return staging


def stage_fixture(serial: str) -> None:
    """Stages the tab/message fixture at its historical path."""
    stage_fixture_dir(serial, "host-bridge", FIXTURE_DIR)


def ensure_developer_mode(serial: str) -> None:
    prefs = read_remote_text(serial, f"{ENGINE_PROFILE}/Preferences")
    if prefs is None:
        raise ProbeError("cannot read the engine Preferences")
    try:
        parsed = json.loads(prefs)
    except json.JSONDecodeError as exc:
        raise ProbeError(f"the engine Preferences are not JSON: {exc}") from exc
    enabled = (parsed.get("extensions", {}).get("ui", {})
               .get("developer_mode") is True)
    if not enabled:
        raise ProbeError(
            "the engine profile does not have developer mode enabled; the "
            "fixture would load disabled and no event could be observed")


# ---------------------------------------------------------------------------
# Storage evidence (LevelDB write-ahead log)
# ---------------------------------------------------------------------------

def _varint(data: bytes, offset: int) -> tuple[int, int]:
    result = 0
    shift = 0
    while offset < len(data):
        byte = data[offset]
        offset += 1
        result |= (byte & 0x7F) << shift
        if not (byte & 0x80):
            break
        shift += 7
    return result, offset


LEVELDB_BLOCK_SIZE = 32768


def _iter_leveldb_records(data: bytes):
    """Yields complete logical records from a LevelDB write-ahead log.

    The log is laid out in 32 KiB blocks with a 7-byte header per physical
    record. A logical record that does not fit in the rest of its block is
    split into FIRST/MIDDLE/LAST fragments, and the block tail is padded.
    Small values are not exempt: the final 46 bytes of a block can hold a
    batch header and a key, with the value continuing in the next block.
    Accepting only FULL records therefore hides real entries that are on
    disk, so the fragments are reassembled here.
    """
    pending = b""
    position = 0
    while position < len(data):
        block_end = ((position // LEVELDB_BLOCK_SIZE) + 1) * LEVELDB_BLOCK_SIZE
        block_end = min(block_end, len(data))
        while position + 7 <= block_end:
            length = struct.unpack_from("<H", data, position + 4)[0]
            record_type = data[position + 6]
            payload = data[position + 7:position + 7 + length]
            position += 7 + length
            if record_type == 0:
                # Zero/preallocated trailer: the rest of the block is padding.
                pending = b""
                break
            if record_type == 1:
                pending = b""
                yield payload
            elif record_type == 2:
                pending = payload
            elif record_type == 3:
                pending += payload
            elif record_type == 4:
                pending += payload
                yield pending
                pending = b""
            else:
                pending = b""
        position = max(position, block_end)


def parse_leveldb_log(data: bytes) -> dict[str, str]:
    """Decodes one LevelDB ``.log`` file into the latest user key -> value."""
    latest: dict[str, tuple[int, str]] = {}
    for payload in _iter_leveldb_records(data):
        if len(payload) < 12:
            continue
        sequence = struct.unpack_from("<Q", payload, 0)[0]
        count = struct.unpack_from("<I", payload, 8)[0]
        position = 12
        for _ in range(count):
            if position >= len(payload):
                break
            tag = payload[position]
            position += 1
            key_len, position = _varint(payload, position)
            key = payload[position:position + key_len]
            position += key_len
            # The write-ahead log stores the user key exactly as the caller
            # passed it; the 8-byte sequence/type suffix is added by LevelDB
            # only when the entry reaches a sorted table. Slicing it here
            # merged distinct short keys that differed in their last bytes
            # (two events in the same millisecond), silently hiding records.
            if tag == 0:
                user_key = key.decode("utf-8", "replace")
                if user_key:
                    previous = latest.get(user_key)
                    if previous is None or previous[0] <= sequence:
                        latest[user_key] = (sequence, "")
                continue
            value_len, position = _varint(payload, position)
            value = payload[position:position + value_len]
            position += value_len
            user_key = key.decode("utf-8", "replace")
            if user_key:
                previous = latest.get(user_key)
                if previous is None or previous[0] <= sequence:
                    latest[user_key] = (sequence,
                                        value.decode("utf-8", "replace"))
    return {key: value for key, (_, value) in latest.items()}


def storage_dir(extension_id: str) -> str:
    return f"{ENGINE_PROFILE}/Local Extension Settings/{extension_id}"


def read_storage(serial: str, extension_id: str) -> dict[str, str]:
    """Reads the extension's LevelDB values from the device.

    The bytes must come through ``exec-out``: a plain ``adb shell su -c cat``
    on this device yields no stdout for this file, and any pty layer would
    translate bytes and corrupt the record lengths. ``exec-out`` is binary
    clean, which the write-ahead log requires.
    """
    directory = storage_dir(extension_id)
    listing = su(serial, f"ls '{directory}'/*.log 2>/dev/null",
                 check=False).stdout
    merged: dict[str, str] = {}
    for path in sorted(line.strip() for line in listing.splitlines()
                       if line.strip()):
        try:
            data = adb_bytes(serial, ["exec-out", "su", "-c", f"cat '{path}'"],
                             timeout=60)
        except ProbeError:
            continue
        merged.update(parse_leveldb_log(data))
    return merged


def storage_json_values(values: dict[str, str], prefix: str) -> list[dict]:
    entries = []
    for key, value in values.items():
        if not key.startswith(prefix):
            continue
        try:
            parsed = json.loads(value)
        except json.JSONDecodeError:
            continue
        if isinstance(parsed, dict):
            parsed["_key"] = key
            entries.append(parsed)
    entries.sort(key=lambda entry: (entry.get("t", 0), entry.get("_key", "")))
    return entries


def logcat(serial: str, tags: str = "CEM CEMEngine", *, timeout: int = 60) -> str:
    proc = su(serial, f"logcat -d -s {tags}", timeout=timeout)
    return proc.stdout


def logcat_clear(serial: str) -> None:
    adb(serial, ["shell", "logcat", "-c"], check=False)


def wait_for_log(serial: str, needle: str, timeout: float,
                 tags: str = "CEM CEMEngine") -> str:
    deadline = time.time() + timeout
    last = ""
    while time.time() < deadline:
        last = logcat(serial, tags)
        if needle in last:
            return last
        time.sleep(0.5)
    raise ProbeError(f"timed out waiting for log line {needle!r}; "
                     f"tail={last[-400:]!r}")


def start_chrome(serial: str) -> None:
    adb(serial, ["shell", "am", "start", "-n", CHROME_ACTIVITY], check=False)


def open_url(serial: str, url: str, *, extra_args: list[str] | None = None) -> None:
    args = ["shell", "am", "start", "-a", "android.intent.action.VIEW",
            "-d", url, "-p", CHROME_PACKAGE]
    if extra_args:
        args.extend(extra_args)
    proc = adb(serial, args, check=False)
    if proc.returncode != 0 or "Error" in proc.stdout:
        raise ProbeError(f"cannot open {url}: {proc.stdout}{proc.stderr}")


def press_back(serial: str) -> None:
    adb(serial, ["shell", "input", "keyevent", "KEYCODE_BACK"], check=False)


def ui_xml(serial: str) -> str:
    """Current uiautomator hierarchy as XML, read through root."""
    path = "/data/local/tmp/cem-ui.xml"
    adb(serial, ["shell", "rm", "-f", path], check=False)
    adb(serial, ["shell", "uiautomator", "dump", path], check=False, timeout=60)
    return su(serial, f"cat {path}", timeout=30).stdout


def _nodes(xml: str) -> list[dict]:
    nodes = []
    for match in re.finditer(r"<node[^>]*>", xml):
        node = match.group(0)
        attrs = {}
        for key in ("text", "content-desc", "resource-id", "bounds",
                    "class", "checked", "checkable"):
            found = re.search(key + r'="([^"]*)"', node)
            attrs[key] = found.group(1) if found else ""
        nodes.append(attrs)
    return nodes


def _tap_bounds(serial: str, bounds: str) -> bool:
    match = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", bounds or "")
    if not match:
        return False
    left, top, right, bottom = (int(v) for v in match.groups())
    adb(serial, ["shell", "input", "tap", str((left + right) // 2),
                 str((top + bottom) // 2)], check=False)
    return True


def close_tab_by_title(serial: str, title_fragment: str) -> bool:
    """Closes one open tab through Chrome's own tab switcher.

    ``KEYCODE_BACK`` is not usable as a tab-close driver: measured on the test
    device it exits the browser and tears down every tab, which the bridge can
    only partially observe. The tab switcher exposes a per-card close button
    whose content description names the card's title
    (``关闭“<title>”标签页``), so the run closes exactly the tab it created.
    """
    xml = ui_xml(serial)
    switcher_open = "搜索标签页" in xml or "Search tabs" in xml
    if not switcher_open:
        for node in _nodes(xml):
            if node["resource-id"].endswith("tab_switcher_button"):
                if not _tap_bounds(serial, node["bounds"]):
                    return False
                time.sleep(1.5)
                xml = ui_xml(serial)
                break
    for node in _nodes(xml):
        if not node["resource-id"].endswith("action_button"):
            continue
        if title_fragment in node["content-desc"]:
            return _tap_bounds(serial, node["bounds"])
    return False


def main() -> int:
    # Small manual use: print the fixture id and current evidence.
    serial = device_serial(None)
    extension_id = fixture_extension_id()
    print(json.dumps({"device": serial, "extension_id": extension_id,
                      "storage": read_storage(serial, extension_id),
                      }, indent=1)[:4000])
    return 0


if __name__ == "__main__":
    sys.exit(main())