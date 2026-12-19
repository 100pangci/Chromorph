#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Install the signed frame fixture through Chrome on an empty test profile."""
import argparse
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import math
from pathlib import Path
import secrets
import threading
import time

import cem_device as cd
from run_script_phases import PhaseTrial, identity

PAGE = """<!doctype html><script>
const d = document.documentElement.dataset;
d.saw = String(!!d.start);
function mark(name) {
  d[name] = String(performance.now());
  d.order = (d.order || '') + name + ',';
  d.leak = String(!!(window.frameNonce || window.chrome?.runtime?.id));
}
mark('first');
addEventListener('DOMContentLoaded', () => mark('dom'));
addEventListener('load', () => mark('load'));
document.addEventListener('refresh-child', () => {
  const child = document.querySelector('iframe');
  child.contentWindow.postMessage('reload', new URL(child.src).origin);
}, {once:true});
addEventListener('message', e => {
  if (e.data === 'reload' && e.source === parent && parent !== self &&
      e.origin === 'http://127.0.0.1:' + location.port) location.reload();
});
</script><title>Frame messages</title>"""


@contextmanager
def site(serial):
    prefix = '/chromorph-phase9/' + secrets.token_hex(16) + '/'

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            path = self.path.removeprefix(prefix)
            if not self.path.startswith(prefix) or path not in (
                    'remote', 'local', 'child', 'same', 'grand'):
                self.send_error(404)
                return
            page = PAGE
            if path in ('remote', 'local'):
                host, name = ('localhost', 'child') if path == 'remote' else ('127.0.0.1', 'same')
                page += f'<iframe src="http://{host}:{port}{prefix}{name}"></iframe>' * 2
            elif path in ('child', 'same'):
                page += f'<iframe src="http://127.0.0.1:{port}{prefix}grand"></iframe>'
            data = page.encode('ascii')
            self.send_response(200)
            self.send_header('Content-Type', 'text/html')
            self.send_header('Content-Length', str(len(data)))
            self.send_header('Cache-Control', 'no-store')
            self.send_header('Cross-Origin-Opener-Policy', 'same-origin')
            self.send_header('Cross-Origin-Embedder-Policy', 'require-corp')
            self.send_header('Cross-Origin-Resource-Policy', 'cross-origin')
            self.send_header('Origin-Agent-Cluster', '?1')
            self.end_headers()
            self.wfile.write(data)

        def log_message(self, *args):
            pass

    with ThreadingHTTPServer(('127.0.0.1', 0), Handler) as server:
        port = int(cd.adb(serial, ['reverse', 'tcp:0', f'tcp:{server.server_port}']).stdout)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            yield f'http://127.0.0.1:{port}' + prefix
        finally:
            cd.adb(serial, ['reverse', '--remove', f'tcp:{port}'], check=False)
            server.shutdown()


def validate(samples, remote):
    docs = {s['frameId']: s for s in samples}
    if (len(docs) != 5 or len({s['documentId'] for s in samples}) != 5 or
            sum(s['parent'] == 0 for s in samples) != 2 or docs[0]['parent'] != -1):
        raise cd.ProbeError('incomplete frame tree')
    for row in samples:
        if not isinstance(row['process'], int) or row['process'] <= 0:
            raise cd.ProbeError('missing renderer')
        if row['frameId']:
            parent = docs[row['parent']]
            if (row['process'] != parent['process']) != remote:
                raise cd.ProbeError('renderer boundary')
            if row['parent'] and parent['parent'] != 0:
                raise cd.ProbeError('unexpected nesting')
        names = row['order'].strip(',').split(',')
        if (sorted(names) != sorted(['start', 'first', 'dom', 'end', 'load', 'idle'])
                or not names.index('first') < names.index('dom') < names.index('load')
                or not names.index('start') < names.index('end') < names.index('idle')
                or names.index('end') < names.index('dom') or names.index('idle') < names.index('load')
                or (names.index('start') < names.index('first')) != row['saw']
                or any(not isinstance(row[k], (int, float)) or not math.isfinite(row[k])
                       for k in ('start', 'first', 'dom', 'load'))
                or not 0 <= row['first'] <= row['dom'] <= row['load']
                or (row['start'] < row['first'] and not row['saw'])
                or (row['start'] > row['first'] and row['saw'])):
            raise cd.ProbeError('inconsistent script or page trace')
    return docs


class FrameTrial(PhaseTrial):
    source = cd.REPO_ROOT / 'tests/fixtures/extensions/frame-ports'

    def measure(self):
        self.report['trees'] = []
        self.target = None
        with site(self.serial) as self.base:
            try:
                self.open_test('remote')
                self.observe_tree(True)
                self.go('local')
                self.observe_tree(False)
            finally:
                self.close_test()

    def observe_tree(self, remote):
        end = time.monotonic() + 28
        while time.monotonic() < end:
            if self.frame()['loaderId'] != self.loader:
                raise cd.ProbeError('top document replaced')
            data = self.target.evaluate('({...document.documentElement.dataset})')
            self.report['observation'] = data
            if 'error' in json.loads(data.get('progress', '{}')):
                raise cd.ProbeError('native worker assertion')
            if 'round1' in data:
                break
            time.sleep(.15)
        else:
            raise cd.ProbeError('incomplete port round trip')
        if self.frame()['loaderId'] != self.loader:
            raise cd.ProbeError('late observation')
        first, second = [json.loads(data['round' + str(i)]) for i in (0, 1)]
        a, b = [validate(v['samples'], remote) for v in (first, second)]
        replaced = [s for key, s in a.items()
                    if key not in b or b[key]['documentId'] != s['documentId']]
        if (len(replaced) != 2 or second['retired'] != 2 or
                not any(s['parent'] == 0 and s['frameId'] in b and
                        {q['parent'] for q in replaced} == {0, s['frameId']} for s in replaced)):
            raise cd.ProbeError('sibling identity lost or stale Port')
        self.report['trees'].append(dict(remote=remote, before=first, after=second))
        del self.report['observation']
        self.step(('OOPIF' if remote else 'same-process') + ' tree and replacement verified')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--out', required=True, type=Path)
    args = parser.parse_args()
    serial = cd.device_serial(None)
    report = dict(schema='chromorph.frame-ports/1', ok=False)
    try:
        cd.require_unlocked(serial)
        report.update(identity(serial))
        prefs = cd.read_remote_text(serial, cd.ENGINE_PROFILE + '/Preferences')
        if not prefs or json.loads(prefs).get('extensions', {}).get('settings'):
            raise cd.ProbeError('requires initialized, empty test profile')
        FrameTrial(serial, report).run()
        report['ok'] = True
    except Exception as exc:
        report['error'] = type(exc).__name__
    finally:
        cd.sleep_screen(serial)
        args.out.write_text(json.dumps(report, indent=2) + '\n', encoding='utf8')
    return 0 if report['ok'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
