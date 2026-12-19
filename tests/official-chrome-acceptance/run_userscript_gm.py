#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Probe an unmodified, menu-installed Violentmonkey in a disposable profile.

Enable Allow user scripts on the extension details page. Enter phase9-gm.user.js
in the original editor, then Save & Close. This driver does not install or
inject JS. It reads the resulting page after reload and a cold Chrome/runtime
restart. Compare GM HTTPS responses to Chrome's TLS-checked resource bytes.
Use --loopback to probe two cleartext origins separately.
"""
import argparse
import base64
from contextlib import contextmanager, nullcontext
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import re
import secrets
import threading
import time

import cem_device as cd
from run_script_phases import identity
from secure_document import Target


VM_ID = 'jinjaccalgkegednnccohejagnlnfdag'
READ = """(() => {
  const d = document.documentElement.dataset;
  return {order:d.order, runs:d.runs, before:d.before, after:d.after, gm:d.gm,
          reply:d.reply, control:d.control, leaked:!!window.chrome?.runtime?.id};
})()"""


@contextmanager
def origin(serial, respond):
    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            body = respond(self.path)
            if body is None:
                self.send_error(404)
                return
            mime, payload = body
            self.send_response(200)
            self.send_header('Content-Type', mime)
            self.send_header('Content-Length', str(len(payload)))
            self.send_header('Cache-Control', 'no-store')
            self.end_headers()
            self.wfile.write(payload)

        def log_message(self, *args):
            pass

    with ThreadingHTTPServer(('127.0.0.1', 0), Handler) as server:
        # Allocate distinct device ports without replacing existing forwards.
        # Some adb hosts lose both dynamic tcp:0 mappings during parallel use.
        for _ in range(8):
            port = 39000 + secrets.randbelow(15000)
            if not cd.adb(serial, ['reverse', '--no-rebind', f'tcp:{port}',
                                   f'tcp:{server.server_port}'], check=False).returncode:
                break
        else:
            raise cd.ProbeError('no available loopback port')
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            yield f'http://127.0.0.1:{port}'
        finally:
            cd.adb(serial, ['reverse', '--remove', f'tcp:{port}'], check=False)
            server.shutdown()


class Challenges:
    def __init__(self, loopback=True):
        self.loopback = loopback
        self.path = '/chromorph-phase9/' + secrets.token_hex(16) + '/gm'
        self.documents = []
        self.requests = {}

    def resource(self, path):
        item = self.requests.get(path)
        if not item:
            return None
        item['hits'] += 1
        return 'text/plain', item['body'].encode()

    def document(self, path):
        if path == self.path + '/excluded':
            return 'text/html', b'<!doctype html><title>Excluded</title>'
        if path != self.path:
            return None
        nonce = secrets.token_hex(16)
        self.documents.append(nonce)
        for suffix in ['control', 'request']:
            self.requests['/' + nonce + '/' + suffix] = dict(hits=0, body=secrets.token_hex(16))
        if self.loopback:
            control = self.other + '/' + nonce + '/control'
            self.destination = self.other + '/' + nonce + '/request'
        else:
            control = 'https://example.com/?cors=' + nonce
            self.destination = 'https://example.com/?gm=' + nonce
        # Neither challenge response is embedded in the page. The resource
        # server sends no CORS headers. Only the page makes the control fetch.
        return 'text/html', f"""<!doctype html><html data-request-url="{self.destination}">
          <script>
            const state = document.documentElement.dataset;
            state.order = 'first,';
            document.addEventListener('DOMContentLoaded', () => state.order += 'dom,');
            addEventListener('load', () => state.order += 'load,');
            fetch('{control}').then(r => r.text()).then(
              () => state.control = 'readable', () => state.control = 'blocked');
            addEventListener('hashchange', () => {{
              history.replaceState({{}}, '', location.pathname + '#updated');
              state.order += 'spa,';
            }});
          </script><title>GM challenge</title></html>""".encode()

    def observe(self, sample):
        nonce = self.documents[-1]
        request = self.requests['/' + nonce + '/request']
        control = self.requests['/' + nonce + '/control']
        row = {k: sample.get(k) for k in ('order', 'runs', 'before', 'after', 'gm',
                                           'leaked', 'control')}
        reply = sample.get('reply', '')
        row['gm_error'] = reply == 'error'
        if self.loopback:
            row.update(control_hits=control['hits'], gm_hits=request['hits'],
                       challenge_matches=reply == '200/' + request['body'])
        elif reply.startswith('200/'):
            body = reply[4:].encode()
            row.update(status=200, body_bytes=len(body), body_sha256=hashlib.sha256(body).hexdigest())
        return row


def validate(row, expected, loopback=True):
    if (row['runs'] != '1' or row['gm'] != 'function/function/function' or
            row['leaked'] is not False or not (row['order'] or '').startswith('first,') or
            (row['order'] or '').split(',').count('vm') != 1):
        raise cd.ProbeError('script execution or isolation failed')
    if (not (row['before'] or '').isdecimal() or
            (expected is not None and row['before'] != expected) or
            row['after'] != str(int(row['before']) + 1)):
        raise cd.ProbeError('GM storage continuity failed')
    if row['control'] != 'blocked':
        raise cd.ProbeError('missing page cross-origin negative control')
    if loopback and (row['control_hits'] != 1 or row['gm_hits'] != 1 or
                     not row['challenge_matches']):
        raise cd.ProbeError('cross-origin challenge or negative control failed')
    if not loopback and (row.get('status') != 200 or not row.get('body_bytes')):
        raise cd.ProbeError('missing GM HTTPS response')


def navigate(target, url):
    navigation = target.call('Page.navigate', url=url)
    deadline = time.monotonic() + 18
    while time.monotonic() < deadline:
        time.sleep(.25)
        frame = target.call('Page.getFrameTree')['frameTree']['frame']
        if (frame['id'] == navigation['frameId'] and not frame.get('unreachableUrl') and
                frame['loaderId'] == navigation.get('loaderId') and frame['url'] == url and
                target.evaluate('document.readyState') == 'complete'):
            return frame
    raise cd.ProbeError('unverified comparison document')


def compare_https(target, url, row):
    target.call('Network.enable')
    target.call('Page.enable')
    frame = navigate(target, url)
    actual, state, protocol, status = target.responses.get(frame['loaderId'], (None,) * 4)
    if (actual != url or state != 'secure' or status != 200 or
            not (protocol or '').startswith('TLS') or frame['securityOrigin'] != 'https://example.com'
            or not target.evaluate("isSecureContext && document.title === 'Example Domain'")):
        raise cd.ProbeError('HTTPS comparison unverified')
    response = target.call('Page.getResourceContent', frameId=frame['id'], url=url)
    raw = (base64.b64decode(response['content'], validate=True) if response['base64Encoded']
           else response['content'].encode())
    row.update(direct_body_sha256=hashlib.sha256(raw).hexdigest(), direct_status=status,
               direct_security=state, direct_tls=protocol)
    if row['direct_body_sha256'] != row['body_sha256']:
        raise cd.ProbeError('GM and Chrome response bodies differ')


def visit(serial, site, url, rows, count):
    target = Target(serial, 'chrome_devtools_remote')
    try:
        start = len(site.documents)
        cd.open_url(serial, url)
        target.connect(lambda u: u == url)
        previous = None
        comparisons = []
        for index in range(count):
            if index:
                target.call('Page.reload', ignoreCache=True)
            deadline = time.monotonic() + 15
            while time.monotonic() < deadline:
                frame = target.call('Page.getFrameTree')['frameTree']['frame']
                current = (frame['id'], frame['loaderId'])
                if (len(site.documents) == start + index + 1 and frame['url'] == url and
                        (not previous or current[1] != previous[1])):
                    break
                time.sleep(.15)
            else:
                raise cd.ProbeError('missing fresh navigation')
            if previous and previous[0] != current[0]:
                raise cd.ProbeError('main frame changed on reload')
            previous = current
            while True:
                sample = target.evaluate(READ)
                if ((sample.get('reply') and sample.get('control')) or
                        time.monotonic() >= deadline):
                    break
                time.sleep(.2)
            time.sleep(.6)
            row = site.observe(target.evaluate(READ))
            frame = target.call('Page.getFrameTree')['frameTree']['frame']
            if (frame['id'], frame['loaderId']) != current:
                raise cd.ProbeError('superseded sample')
            row['action'] = 'reload' if index else 'cold-open'
            rows.append(row)
            validate(row, rows[-2]['after'] if len(rows) > 1 else None, site.loopback)
            if not site.loopback:
                comparisons.append((site.destination, row))
        target.call('Page.navigate', url=url + '#probe')
        time.sleep(2)
        frame = target.call('Page.getFrameTree')['frameTree']['frame']
        same = target.evaluate(READ)
        if ((frame['id'], frame['loaderId']) != previous or same.get('runs') != '1' or
                not same.get('order', '').endswith('spa,') or same.get('after') != row['after']):
            raise cd.ProbeError('unexpected same-document result')
        row['spa_same_loader_one_run'] = True
        navigate(target, url + '/excluded')
        time.sleep(3)
        if target.evaluate(READ).get('runs') is not None:
            raise cd.ProbeError('excluded page received a script')
        row['excluded_no_marker_3s'] = True
        for destination, sample in comparisons:
            compare_https(target, destination, sample)
    finally:
        try:
            if target.ws:
                with target.http.open(f'http://{target.host}/json/close/{target.target_id}', timeout=5):
                    pass
        finally:
            target.close()


def cold_start(serial):
    for package in (cd.CHROME_PACKAGE, cd.ENGINE_PACKAGE):
        cd.force_stop(serial, package)
        if cd.adb(serial, ['shell', 'pidof', package], check=False).stdout.strip():
            raise cd.ProbeError('package did not stop')
    cd.start_chrome(serial)
    # logcat is a rolling buffer. Scope readiness to the new process instead
    # of indexing into a text snapshot from before force-stop.
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        pid = cd.adb(serial, ['shell', 'pidof', cd.CHROME_PACKAGE], check=False).stdout.strip()
        if pid.isdecimal():
            logs = cd.adb(serial, ['logcat', '-d', '--pid=' + pid, 'CEM:I', '*:S']).stdout
            sessions = re.findall(r'CEM engine session (\S+) gen=', logs)
            if sessions:
                return sessions[-1]
        time.sleep(.35)
    raise cd.ProbeError('Chrome runtime session unavailable')


def run(serial, crx, report, loopback=False):
    inputs = json.loads((cd.REPO_ROOT / 'artifacts/phase9-original-inputs.json').read_text())
    package = next(p for p in inputs['packages'] if p['id'] == VM_ID)
    if hashlib.sha256(crx.read_bytes()).hexdigest() != package['sha256']:
        raise cd.ProbeError('CRX mismatch')
    installed = json.loads(cd.read_remote_text(serial, cd.ENGINE_PROFILE + '/Preferences'))
    row = installed['extensions']['settings'].get(VM_ID, {})
    if (row.get('user_scripts_enabled') is not True or row.get('disable_reasons') or
            row.get('manifest', {}).get('version') != package['version']):
        raise cd.ProbeError('missing enabled signed extension or explicit user grant')
    report['extension'] = {k: package[k] for k in ('id', 'version', 'sha256')}
    report['script'] = 'phase9-gm.user.js'
    report['script_input_sha256'] = hashlib.sha256(
        Path(__file__).with_name(report['script']).read_bytes()).hexdigest()
    report['mode'] = 'loopback' if loopback else 'https://example.com/'
    rows = report['samples'] = []
    site = Challenges(loopback)
    with (origin(serial, site.resource) if loopback else nullcontext()) as site.other, \
            origin(serial, site.document) as page:
        if loopback and page == site.other:
            raise cd.ProbeError('identical origins')
        for count in (2, 1):
            cold_start(serial)
            visit(serial, site, page + site.path, rows, count)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial')
    parser.add_argument('--crx', type=Path, required=True)
    parser.add_argument('--loopback', action='store_true')
    parser.add_argument('--out', type=Path, required=True)
    args = parser.parse_args()
    device = cd.device_serial(args.serial)
    result = dict(schema='chromorph.user-script-gm/1', ok=False)
    try:
        cd.require_unlocked(device)
        result.update(identity(device))
        run(device, args.crx, result, args.loopback)
        result['ok'] = True
    except Exception as exc:
        result['error'] = type(exc).__name__
    finally:
        cd.sleep_screen(device)
        args.out.write_text(json.dumps(result, indent=2) + '\n', encoding='utf-8')
    raise SystemExit(0 if result['ok'] else 1)
