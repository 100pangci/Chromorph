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
import re
import secrets
import shlex
import threading
import time

import cem_device as cd
from run_m5_host_capabilities import read_compat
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
                    'remote', 'local', 'child', 'same', 'grand', 'cost'):
                self.send_error(404)
                return
            page = PAGE
            if path in ('remote', 'local', 'cost'):
                host, name = ('127.0.0.1', 'same') if path == 'local' else ('localhost', 'child')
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


def process_cost(serial):
    """Count stable package processes only. Do not retain raw ps output or PIDs."""
    def snapshot():
        rows = cd.adb(serial, ['shell', 'ps', '-A', '-o', 'PID,ARGS']).stdout.splitlines()
        result = {}
        for row in rows:
            values = row.split()
            if len(values) < 2 or not values[0].isdecimal():
                continue
            name = values[1]
            if name == cd.CHROME_PACKAGE:
                role = 'chrome'
            elif name == cd.ENGINE_PACKAGE:
                role = 'runtime'
            elif name == cd.ENGINE_PACKAGE + '_zygote_native':
                role = 'zygote'
            elif name.startswith(cd.ENGINE_PACKAGE + ':sandboxed_process'):
                role = 'sandbox'
            elif name.startswith(cd.ENGINE_PACKAGE + ':'):
                role = 'other_child'
            else:
                continue
            result[values[0]] = role
        return result

    processes = snapshot()
    if any(list(processes.values()).count(role) != 1 for role in ('runtime', 'chrome')):
        raise cd.ProbeError('main process identity unavailable')
    report = {}
    for pid, role in processes.items():
        # Native-only isolated services have no Android application thread
        # to answer dumpsys meminfo. Sample the same kernel counter for all.
        info = cd.su(serial, f"grep '^Pss:' /proc/{pid}/smaps_rollup", check=True).stdout.strip()
        pss = re.fullmatch(r'Pss:\s+(\d+)\s+kB', info)
        if not pss:
            raise cd.ProbeError('missing process PSS')
        group = report.setdefault(role, dict(count=0, pss_kib=0))
        group['count'] += 1
        group['pss_kib'] += int(pss.group(1))
    if snapshot() != processes:
        raise cd.ProbeError('process changed during PSS measurement')
    return report


def checked_host(compat, installed, session_id):
    """Match the current handshake and the complete APK set, never just versionName."""
    host = (compat or {}).get('host') or {}
    session = (compat or {}).get('session') or {}
    if (not session_id or session.get('session_id') != session_id or
            session.get('state') != 'ACTIVE' or not host.get('complete') or
            host.get('package') != cd.CHROME_PACKAGE or
            host.get('version') != installed['chrome'] or host.get('process_abi') != installed['abi']
            or not re.fullmatch(r'[0-9a-fA-F]{64}', host.get('signer_sha256', ''))
            or not re.fullmatch(r'[0-9a-fA-F]+', host.get('native_build_id', ''))):
        raise cd.ProbeError('unverified host or stale session')
    apks = dict(host['split_apk_sha256'])
    if 'base.apk' in apks:
        raise cd.ProbeError('duplicate base APK')
    apks['base.apk'] = host['base_apk_sha256']
    if {name: digest.lower() for name, digest in apks.items()} != installed['chrome_apks']:
        raise cd.ProbeError('host APK set changed')
    return {key: host[key] for key in ('version_code', 'native_build_id', 'process_abi',
                                        'signer_sha256', 'resolver_version')}


class FrameTrial(PhaseTrial):
    source = cd.REPO_ROOT / 'tests/fixtures/extensions/frame-ports'
    cost = False

    def measure(self):
        self.report['trees'] = []
        self.target = None
        if self.cost:
            self.cold_measurements()
        with site(self.serial) as self.base:
            try:
                self.open_test('cost' if self.cost else 'remote')
                self.observe_tree(True)
                if self.cost:
                    self.echo_measurements()
                self.go('local')
                self.observe_tree(False)
            finally:
                self.close_test()

    def cold_measurements(self):
        def shell(*args):
            return cd.adb(self.serial, ['shell', *args]).stdout.strip()
        path = shell('pm', 'path', cd.ENGINE_PACKAGE)
        if not re.fullmatch(r'package:/data/app/[A-Za-z0-9_/+=.~\-]+/base.apk', path):
            raise cd.ProbeError('unexpected runtime layout')
        folder = shlex.quote(path[8:].rsplit('/', 1)[0])
        kb = int(cd.su(self.serial, 'du -sk ' + folder, check=True).stdout.split()[0])
        samples = []
        self.report['cost'] = dict(apk_directory_kib=kb, cold=samples,
                                   pss_source='smaps_rollup.Pss', idle_seconds=4)
        seen = set()
        for _ in range(3):
            for package in (cd.CHROME_PACKAGE, cd.ENGINE_PACKAGE):
                cd.force_stop(self.serial, package)
                if cd.adb(self.serial, ['shell', 'pidof', package], check=False).stdout.strip():
                    raise cd.ProbeError('old process still running')
            start = time.monotonic()
            cd.start_chrome(self.serial)
            while time.monotonic() - start < 25:
                pid = cd.adb(self.serial, ['shell', 'pidof', cd.CHROME_PACKAGE],
                             check=False).stdout.strip()
                sessions = re.findall(r'CEM engine session (\S+) gen=', shell(
                    'logcat', '-d', '--pid=' + pid, 'CEM:I', '*:S')) if pid.isdecimal() else []
                if sessions and sessions[-1] not in seen:
                    break
                time.sleep(.1)
            else:
                raise cd.ProbeError('session unavailable')
            elapsed = round((time.monotonic() - start) * 1000)
            time.sleep(4)
            groups = process_cost(self.serial)
            observed = checked_host(read_compat(self.serial), self.report, sessions[-1])
            if observed != self.report.setdefault('observed_host', observed):
                raise cd.ProbeError('host identity changed during measurement')
            seen.add(sessions[-1])
            samples.append(dict(session_observed_ms=elapsed, runtime_pss_kib=groups['runtime']['pss_kib'],
                                stable_processes=groups, active_session_and_apks_matched=True))
        self.step('three process-cold starts and idle PSS sampled')

    def echo_measurements(self):
        end = time.monotonic() + 16
        while time.monotonic() < end:
            raw = self.target.evaluate('document.documentElement.dataset.latency || null')
            if raw:
                values = json.loads(raw)
                if (len(values) != 12 or self.frame()['loaderId'] != self.loader or
                        not all(isinstance(x, (float, int)) and math.isfinite(x) and x > 0
                                for x in values)):
                    raise cd.ProbeError('invalid echo measurements')
                self.report['cost']['content_worker_echo_ms'] = [round(x, 2) for x in values]
                return
            time.sleep(.15)
        raise cd.ProbeError('missing echo measurements')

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
    parser.add_argument('--cost', action='store_true',
                        help='Sample package footprint, startup, PSS and end-to-end worker replies.')
    args = parser.parse_args()
    serial = cd.device_serial(None)
    report = dict(schema='chromorph.frame-ports/1', ok=False)
    try:
        cd.require_unlocked(serial)
        report.update(identity(serial))
        prefs = cd.read_remote_text(serial, cd.ENGINE_PROFILE + '/Preferences')
        if not prefs or json.loads(prefs).get('extensions', {}).get('settings'):
            raise cd.ProbeError('requires initialized, empty test profile')
        trial = FrameTrial(serial, report)
        trial.cost = args.cost
        trial.run()
        report['ok'] = True
    except Exception as exc:
        report['error'] = type(exc).__name__
    finally:
        cd.sleep_screen(serial)
        args.out.write_text(json.dumps(report, indent=2) + '\n', encoding='utf8')
    return 0 if report['ok'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
