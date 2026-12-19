#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Signed MV3 DNR trial on an empty disposable production profile.

The extension changes its own rules. A same-origin page issues each request
and the server independently counts arrivals. Only loopback is covered.
Requires the Chrome AX driver for the manager switch. Locks on exit.
"""
import argparse
from collections import Counter
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import secrets
import threading
import time

import cem_device as cd
from run_package_ui import interaction
from run_script_phases import PhaseTrial, identity


PAGE = b"""<!doctype html><title>Network rules</title><script>
const step = location.pathname.split('/').pop();
async function measure() {
  const path = key => location.pathname + '/' + key;
  const get = async key => {
    try { return (await (await fetch(path(key))).text()) === 'arrived'; }
    catch { return false; }
  };
  const xhr = new Promise(resolve => {
    const req = new XMLHttpRequest();
    req.open('GET', path('session'));
    req.onloadend = () => resolve(req.status === 200 && req.responseText === 'arrived');
    req.send();
  });
  const resource = tag => new Promise(resolve => {
    const node = document.createElement(tag);
    node.onload = () => resolve(true);
    node.onerror = () => resolve(false);
    if (tag === 'link') {
      node.rel = 'stylesheet';
      node.href = path('static/link');
    } else node.src = path('static/' + tag);
    document.body.append(node);
  });
  const results = await Promise.all([get('control'), get('static/allow'), get('dynamic'),
      xhr, resource('script'), resource('img'), resource('link')]);
  document.documentElement.dataset.result = JSON.stringify(results);
}
if (step === 'disabled') addEventListener('load', measure, {once:true});
else document.addEventListener('rules-ready', measure, {once:true});
</script><body></body>"""
KEYS = ['control', 'static/allow', 'dynamic', 'session', 'static/script', 'static/img', 'static/link']
RESPONSES = {
    'static/script': ('text/javascript', b'/* loaded */'),
    'static/link': ('text/css', b'body { color: #123; }'),
    'static/img': ('image/svg+xml', b'<svg xmlns="http://www.w3.org/2000/svg" width="1" height="1"/>'),
}


@contextmanager
def site(serial):
    prefix = '/chromorph-dnr/' + secrets.token_hex(16) + '/'
    hits = Counter()
    lock = threading.Lock()

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            if not self.path.startswith(prefix):
                self.send_error(404)
                return
            step, _, key = self.path[len(prefix):].partition('/')
            mime, data = 'text/html', PAGE
            if key:
                if key not in KEYS:
                    self.send_error(404)
                    return
                with lock:
                    hits[step, key] += 1
                mime, data = RESPONSES.get(key, ('text/plain', b'arrived'))
            self.send_response(200)
            self.send_header('Content-Type', mime)
            self.send_header('Content-Length', str(len(data)))
            self.send_header('Cache-Control', 'no-store')
            self.end_headers()
            self.wfile.write(data)

        def log_message(self, *args):
            pass

    with ThreadingHTTPServer(('127.0.0.1', 0), Handler) as server:
        port = int(cd.adb(serial, ['reverse', 'tcp:0', f'tcp:{server.server_port}']).stdout)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            yield f'http://127.0.0.1:{port}' + prefix, hits
        finally:
            cd.adb(serial, ['reverse', '--remove', f'tcp:{port}'], check=False)
            server.shutdown()


class NetworkTrial(PhaseTrial):
    source = cd.REPO_ROOT / 'tests/fixtures/extensions/network-rules'

    def probe(self, step):
        if self.target is None:
            self.open_test('standby')
            # Distinguish failure to attach to this target from a rule miss.
            # A matching URL or an attachment on some other tab is insufficient.
            info = self.target.call('Target.getTargetInfo')['targetInfo']
            if info['type'] != 'page' or not info.get('targetId'):
                raise cd.ProbeError('missing protocol page identity')
            self.protocol_id = info['targetId']
            self.attached = False
            deadline = time.monotonic() + 20
            while time.monotonic() < deadline:
                logs = interaction.log_text(self.serial)
                if ('CEM DNR attached target=' + self.protocol_id + ' session=') in logs:
                    self.attached = True
                    break
                time.sleep(.3)
            self.step('target attachment confirmed' if self.attached else 'no target attachment')
        self.go(step)
        end = time.monotonic() + 20
        while time.monotonic() < end:
            if self.frame()['loaderId'] != self.loader:
                raise cd.ProbeError('network test document replaced')
            status, raw = self.target.evaluate(
                '[document.documentElement.dataset.rules,document.documentElement.dataset.result]')
            if raw and self.frame()['loaderId'] == self.loader:
                break
            time.sleep(.15)
        else:
            raise cd.ProbeError('network observation incomplete')
        if self.target.call('Target.getTargetInfo')['targetInfo']['targetId'] != self.protocol_id:
            raise cd.ProbeError('different protocol target')
        disabled = step == 'disabled'
        dynamic, session = step in ('arm', 'cold'), step == 'arm'
        expected = [True, True, not dynamic, not session, disabled, disabled, disabled]
        rules = None if disabled else dict(enabled=['local'], dynamic=[3] if dynamic else [],
                                            session=[4] if session else [])
        observed = json.loads(raw)
        state = json.loads(status) if status else None
        counts = [self.hits[step, k] for k in KEYS]
        ok = (self.attached and observed == expected and state == rules and
              counts == [int(x) for x in expected])
        self.report['requests'].append(dict(step=step, rules=state, expected=expected,
            attached=self.attached, loaded=observed, server_arrivals=counts, ok=ok))
        self.step(step + (' verified' if ok else ' mismatch'))

    def toggle(self, state):
        self.open_manager()
        _, control = self.row(not state, '1.0')
        interaction.activate_node(self.serial, control)
        self.persisted('1.0', state)
        self.row(state, '1.0')

    def measure(self):
        self.report.update(keys=KEYS, requests=[])
        services = interaction.secure_get(self.serial, 'enabled_accessibility_services')
        enabled = interaction.secure_get(self.serial, 'accessibility_enabled')
        self.target = None
        with site(self.serial) as (self.base, self.hits):
            try:
                self.probe('base')
                self.probe('arm')
                self.close_test()
                cd.force_stop(self.serial, cd.CHROME_PACKAGE)
                cd.force_stop(self.serial, cd.ENGINE_PACKAGE)
                offset = len(interaction.log_text(self.serial))
                cd.start_chrome(self.serial)
                interaction.wait_log_after(self.serial, 'CEM engine session', offset, 30)
                self.persisted('1.0')
                self.probe('cold')
                self.probe('clear')
                self.close_test()
                interaction.set_enabled_services(self.serial, services,
                                                  (interaction.MENU_SERVICE_COMPONENT,))
                self.ax = True
                self.toggle(False)
                self.probe('disabled')
                self.close_test()
                self.toggle(True)
                self.probe('enabled')
                if not all(r['ok'] for r in self.report['requests']):
                    raise cd.ProbeError('DNR browser or server mismatch')
            finally:
                try:
                    self.close_test()
                finally:
                    interaction.restore_setting(self.serial, 'enabled_accessibility_services', services)
                    interaction.restore_setting(self.serial, 'accessibility_enabled', enabled)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--out', type=Path, required=True)
    args = parser.parse_args()
    serial = cd.device_serial(None)
    report = dict(schema='chromorph.network-rules/1', ok=False)
    try:
        cd.require_unlocked(serial)
        report.update(identity(serial))
        raw = cd.read_remote_text(serial, cd.ENGINE_PROFILE + '/Preferences')
        if not raw or json.loads(raw).get('extensions', {}).get('settings'):
            raise cd.ProbeError('requires initialized empty test profile')
        NetworkTrial(serial, report).run()
        report['ok'] = True
    except Exception as exc:
        report['error'] = type(exc).__name__
        print('network trial failed', type(exc).__name__)
    finally:
        cd.sleep_screen(serial)
        args.out.write_text(json.dumps(report, indent=2) + chr(10), encoding='utf8')
    return 0 if report['ok'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
