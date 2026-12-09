# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Minimal Chrome DevTools Protocol client for the acceptance harness.

Why this exists and why it is dependency-free:

  * The acceptance run must read *registry and runtime state out of the
    browser itself*, not out of log strings. The reference runtime exposes the
    DevTools server on its abstract socket; `adb forward` turns that into a
    loopback TCP port and this module speaks CDP over it.
  * `tools/lib/cem_common.py` promises a bare Python install with no
    third-party packages, and the device acceptance tool is run from the same
    interpreter as everything else. So the WebSocket client below implements
    only what CDP needs: client-masked text frames, unfragmented or fragmented
    receive, ping/pong, close. It is not a general-purpose WebSocket library.
  * Everything is synchronous. The harness is a sequence of steps (start
    browser, evaluate, read registry, restart) and a blocking call chain is
    far easier to reason about and to leave a useful diagnostic trail from
    than an event loop.

Deliberate limits, all matched to measured behaviour of the reference runtime:
  * Client-to-server frames are never fragmented.
  * The receive side accepts fragmented messages (continuation frames) because
    it costs little; Chrome sends small JSON, but a future 1 MiB JSON response
    must not silently truncate.
  * No extensions, no subprotocols, no compression. CDP uses none.
"""

from __future__ import annotations

import base64
import hashlib
import http.client
import json
import os
import socket
import struct
import time


class CDPError(RuntimeError):
    """Protocol or transport failure, with the step that failed in the text."""


# ---------------------------------------------------------------------------
# WebSocket (RFC 6455) client
# ---------------------------------------------------------------------------

_OP_CONT = 0x0
_OP_TEXT = 0x1
_OP_BINARY = 0x2
_OP_CLOSE = 0x8
_OP_PING = 0x9
_OP_PONG = 0xA

_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
_MAX_MESSAGE = 64 << 20  # 64 MiB; CDP never legitimately exceeds this here.


class WebSocket:
    def __init__(self, host: str, port: int, path: str, *, timeout: float = 30.0):
        self._sock = socket.create_connection((host, port), timeout=timeout)
        self._buf = b""
        key = base64.b64encode(os.urandom(16)).decode("ascii")
        request = (
            f"GET {path} HTTP/1.1\r\n"
            f"Host: {host}:{port}\r\n"
            "Upgrade: websocket\r\n"
            "Connection: Upgrade\r\n"
            f"Sec-WebSocket-Key: {key}\r\n"
            "Sec-WebSocket-Version: 13\r\n"
            "\r\n"
        ).encode("ascii")
        self._sock.sendall(request)
        header = self._read_until(b"\r\n\r\n", deadline=time.time() + timeout)
        head = header.split(b"\r\n")
        status = head[0].decode("latin-1", "replace")
        if " 101 " not in status:
            raise CDPError(f"websocket upgrade rejected: {status!r}")
        accept_expected = base64.b64encode(
            hashlib.sha1((key + _GUID).encode("ascii")).digest()).decode("ascii")
        headers = {}
        for line in head[1:]:
            if b":" in line:
                k, v = line.split(b":", 1)
                headers[k.strip().lower()] = v.strip().decode("latin-1")
        if headers.get(b"sec-websocket-accept") != accept_expected:
            raise CDPError("websocket handshake: Sec-WebSocket-Accept mismatch")
        self.host = host
        self.port = port

    # -- low-level IO -------------------------------------------------------

    def _read_exact(self, n: int, deadline: float) -> bytes:
        while len(self._buf) < n:
            remaining = deadline - time.time()
            if remaining <= 0:
                raise CDPError("websocket read timed out")
            self._sock.settimeout(max(0.05, remaining))
            try:
                chunk = self._sock.recv(65536)
            except socket.timeout:
                raise CDPError("websocket read timed out") from None
            if not chunk:
                raise CDPError("websocket closed by peer")
            self._buf += chunk
        out, self._buf = self._buf[:n], self._buf[n:]
        return out

    def _read_until(self, marker: bytes, *, deadline: float) -> bytes:
        while marker not in self._buf:
            remaining = deadline - time.time()
            if remaining <= 0:
                raise CDPError("websocket handshake timed out")
            self._sock.settimeout(max(0.05, remaining))
            try:
                chunk = self._sock.recv(65536)
            except socket.timeout:
                raise CDPError("websocket handshake timed out") from None
            if not chunk:
                raise CDPError("websocket closed during handshake")
            self._buf += chunk
        idx = self._buf.index(marker) + len(marker)
        out, self._buf = self._buf[:idx], self._buf[idx:]
        return out

    def _send_frame(self, opcode: int, payload: bytes) -> None:
        header = bytearray([0x80 | opcode])
        n = len(payload)
        if n < 126:
            header.append(0x80 | n)
        elif n < 65536:
            header.append(0x80 | 126)
            header += struct.pack(">H", n)
        else:
            header.append(0x80 | 127)
            header += struct.pack(">Q", n)
        mask = os.urandom(4)
        header += mask
        masked = bytearray(payload)
        for i in range(len(masked)):
            masked[i] ^= mask[i & 3]
        self._sock.sendall(bytes(header) + bytes(masked))

    def send_text(self, text: str) -> None:
        self._send_frame(_OP_TEXT, text.encode("utf-8"))

    def _recv_message(self, deadline: float) -> tuple[int, bytes]:
        fragments: list[bytes] = []
        message_opcode = None
        total = 0
        while True:
            b1, b2 = self._read_exact(2, deadline)
            fin = bool(b1 & 0x80)
            opcode = b1 & 0x0F
            masked = bool(b2 & 0x80)
            length = b2 & 0x7F
            if length == 126:
                length = struct.unpack(">H", self._read_exact(2, deadline))[0]
            elif length == 127:
                length = struct.unpack(">Q", self._read_exact(8, deadline))[0]
            if length > _MAX_MESSAGE:
                raise CDPError(f"websocket frame too large: {length} bytes")
            mask = self._read_exact(4, deadline) if masked else b""
            payload = self._read_exact(length, deadline) if length else b""
            if masked:
                payload = bytes(byte ^ mask[i & 3] for i, byte in enumerate(payload))
            if opcode == _OP_PING:
                self._send_frame(_OP_PONG, payload)
                continue
            if opcode == _OP_PONG:
                continue
            if opcode == _OP_CLOSE:
                try:
                    self._send_frame(_OP_CLOSE, payload[:2])
                except OSError:
                    pass
                raise CDPError("websocket closed by peer")
            if opcode in (_OP_TEXT, _OP_BINARY):
                message_opcode = opcode
                fragments = [payload]
                total = len(payload)
            elif opcode == _OP_CONT:
                if message_opcode is None:
                    raise CDPError("websocket continuation without start frame")
                fragments.append(payload)
                total += len(payload)
                if total > _MAX_MESSAGE:
                    raise CDPError("websocket message too large")
            else:
                raise CDPError(f"websocket unknown opcode {opcode}")
            if fin:
                return message_opcode, b"".join(fragments)

    def recv_text(self, deadline: float) -> str:
        opcode, payload = self._recv_message(deadline)
        if opcode != _OP_TEXT:
            raise CDPError(f"expected a text frame, got opcode {opcode}")
        return payload.decode("utf-8", "replace")

    def close(self) -> None:
        try:
            self._send_frame(_OP_CLOSE, b"\x03\xe8")  # 1000 normal closure
        except OSError:
            pass
        try:
            self._sock.close()
        except OSError:
            pass


# ---------------------------------------------------------------------------
# DevTools endpoint discovery
# ---------------------------------------------------------------------------


def http_json(host: str, port: int, path: str, *, timeout: float = 10.0) -> dict:
    """GET a /json/* endpoint without honoring HTTP proxies.

    A developer machine commonly has http_proxy set (this repo's Linux build
    host does). urllib would route 127.0.0.1 through it and the request would
    fail in a way that looks like the browser is not listening. http.client
    talks to the loopback socket directly.
    """
    conn = http.client.HTTPConnection(host, port, timeout=timeout)
    try:
        conn.request("GET", path)
        resp = conn.getresponse()
        body = resp.read()
    finally:
        conn.close()
    if resp.status != 200:
        raise CDPError(f"GET {path} -> HTTP {resp.status}: {body[:400]!r}")
    try:
        return json.loads(body.decode("utf-8", "replace"))
    except ValueError as exc:
        raise CDPError(f"GET {path} returned non-JSON: {exc}") from exc


def ws_path(version: dict) -> str:
    """Extract the browser websocket path from /json/version.

    The URL Chrome reports contains its own idea of host and port (often
    `localhost:0` or the device-side port); only the path is stable across
    `adb forward`, so the path is all this client keeps.
    """
    url = version.get("webSocketDebuggerUrl") or ""
    marker = "/devtools/"
    idx = url.find(marker)
    if idx < 0:
        raise CDPError(f"/json/version lacks a browser websocket URL: {url!r}")
    return url[idx:].split("?")[0]


# ---------------------------------------------------------------------------
# CDP client
# ---------------------------------------------------------------------------


class CDP:
    """Synchronous CDP client with flattened target sessions.

    Events are buffered, never dropped, so a caller can enable a domain, wait
    for a condition on past events, or scan for `Runtime.executionContextCreated`
    emitted immediately after `Runtime.enable`.
    """

    def __init__(self, host: str, port: int, *, timeout: float = 60.0):
        self.timeout = timeout
        version = http_json(host, port, "/json/version", timeout=min(10.0, timeout))
        self.version = version
        self.ws = WebSocket(host, port, ws_path(version), timeout=timeout)
        self._next_id = 0
        self.events: list[dict] = []
        self._event_limit = 5000

    def _send(self, method: str, params: dict | None = None,
              session_id: str | None = None) -> int:
        self._next_id += 1
        msg = {"id": self._next_id, "method": method}
        if params:
            msg["params"] = params
        if session_id:
            msg["sessionId"] = session_id
        self.ws.send_text(json.dumps(msg))
        return self._next_id

    def _record(self, msg: dict) -> None:
        if "method" in msg:
            self.events.append(msg)
            if len(self.events) > self._event_limit:
                del self.events[: len(self.events) - self._event_limit]

    def _pump(self, msg_id: int | None, deadline: float) -> dict | None:
        """Receive until the response to msg_id (or any event when None)."""
        while True:
            text = self.ws.recv_text(deadline)
            try:
                msg = json.loads(text)
            except ValueError as exc:
                raise CDPError(f"non-JSON websocket message: {text[:400]!r}") from exc
            if "id" in msg and (msg_id is None or msg["id"] == msg_id):
                return msg
            self._record(msg)
            if msg_id is None and "method" in msg:
                return msg

    def call(self, method: str, params: dict | None = None,
             session_id: str | None = None, *, timeout: float | None = None) -> dict:
        deadline = time.time() + (timeout if timeout is not None else self.timeout)
        msg_id = self._send(method, params, session_id)
        while True:
            msg = self._pump(msg_id, deadline)
            if msg is None:
                continue
            if "error" in msg:
                raise CDPError(
                    f"{method} failed: {msg['error'].get('message', msg['error'])}")
            return msg.get("result", {})

    def wait_event(self, predicate, *, timeout: float = 30.0,
                   scan_past: bool = True) -> dict:
        deadline = time.time() + timeout
        if scan_past:
            for ev in self.events:
                if predicate(ev):
                    return ev
        while time.time() < deadline:
            msg = self._pump(None, deadline)
            if msg and predicate(msg):
                return msg
        raise CDPError("timed out waiting for a CDP event")

    def pump(self, timeout: float = 0.25) -> dict | None:
        """Read and buffer at most one event; None on timeout."""
        deadline = time.time() + timeout
        try:
            return self._pump(None, deadline)
        except CDPError:
            return None

    def find_events(self, predicate) -> list[dict]:
        return [ev for ev in self.events if predicate(ev)]

    def attach(self, target_id: str) -> str:
        res = self.call("Target.attachToTarget",
                        {"targetId": target_id, "flatten": True})
        return res["sessionId"]

    def create_target(self, url: str) -> str:
        res = self.call("Target.createTarget", {"url": url})
        return res["targetId"]

    def close_target(self, target_id: str) -> None:
        try:
            self.call("Target.closeTarget", {"targetId": target_id})
        except CDPError:
            pass

    def targets(self) -> list[dict]:
        return self.call("Target.getTargets").get("targetInfos", [])

    def close(self) -> None:
        self.ws.close()


# ---------------------------------------------------------------------------
# Page helpers
# ---------------------------------------------------------------------------


class Page:
    """One attached target. Callers keep the CDP object for target queries."""

    def __init__(self, cdp: CDP, target_id: str, *, enable_runtime: bool = True):
        self.cdp = cdp
        self.target_id = target_id
        self.session_id = cdp.attach(target_id)
        if enable_runtime:
            cdp.call("Runtime.enable", session_id=self.session_id)
            cdp.call("Page.enable", session_id=self.session_id)

    def evaluate(self, expression: str, *, await_promise: bool = False,
                 return_by_value: bool = True, context_id: int | None = None,
                 unique_context_id: str | None = None,
                 timeout: float | None = None) -> dict:
        params: dict = {
            "expression": expression,
            "awaitPromise": await_promise,
            "returnByValue": return_by_value,
        }
        # contextId is scoped to the renderer process, and several tabs can
        # share a process, so the same small integer can name a different
        # world in two tabs. uniqueContextId is globally unique; use it when
        # the context event carries one, and fall back for older builds.
        if unique_context_id is not None:
            params["uniqueContextId"] = unique_context_id
        elif context_id is not None:
            params["contextId"] = context_id
        return self.cdp.call("Runtime.evaluate", params,
                             session_id=self.session_id, timeout=timeout)

    def eval_value(self, expression: str, *, await_promise: bool = False,
                   context_id: int | None = None,
                   unique_context_id: str | None = None,
                   timeout: float | None = None):
        res = self.evaluate(expression, await_promise=await_promise,
                            context_id=context_id,
                            unique_context_id=unique_context_id,
                            timeout=timeout)
        if res.get("exceptionDetails"):
            detail = res["exceptionDetails"]
            text = detail.get("text") or ""
            desc = ((detail.get("exception") or {}).get("description") or "")
            raise CDPError(f"JS exception: {text} {desc}".strip())
        return (res.get("result") or {}).get("value")

    def navigate(self, url: str, *, timeout: float = 30.0) -> None:
        self.cdp.call("Page.navigate", {"url": url},
                      session_id=self.session_id, timeout=timeout)

    def wait_loaded(self, *, timeout: float = 30.0) -> None:
        self.cdp.wait_event(
            lambda ev: ev.get("method") == "Page.loadEventFired"
            and ev.get("sessionId") == self.session_id,
            timeout=timeout, scan_past=True)

    def execution_contexts(self, *, timeout: float = 2.0) -> list[dict]:
        """Collect executionContextCreated events for this page.

        Runtime.enable replays the contexts that already exist, so a short
        settle window is enough. Each returned dict is the event's params
        context object.
        """
        deadline = time.time() + timeout
        while time.time() < deadline:
            self.cdp.pump(min(0.25, max(0.01, deadline - time.time())))
        out = []
        for ev in self.cdp.find_events(
                lambda e: e.get("method") == "Runtime.executionContextCreated"
                and e.get("sessionId") == self.session_id):
            ctx = (ev.get("params") or {}).get("context") or {}
            if ctx:
                out.append(ctx)
        return out

    def close_target(self) -> None:
        self.cdp.close_target(self.target_id)


def wait_for(predicate, *, timeout: float, interval: float = 0.5,
             description: str = "condition"):
    """Poll predicate until it returns a truthy value."""
    deadline = time.time() + timeout
    last = None
    while time.time() < deadline:
        last = predicate()
        if last:
            return last
        time.sleep(interval)
    raise CDPError(f"timed out after {timeout:.0f}s waiting for {description}; "
                   f"last value: {last!r}")
