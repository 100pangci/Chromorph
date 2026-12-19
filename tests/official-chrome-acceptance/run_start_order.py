#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Observe the first inline script using the unmodified signed script-phases fixture.

Use an empty initialized test profile. A completed observation (ok) does not
imply pre-inline execution. --require-early also fails on any late observation.
"""
import argparse
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import re
import secrets
import threading
import time

import cem_device as cd
from run_frame_ports import checked_host
from run_m5_host_capabilities import read_compat
from run_script_phases import PAGE, PhaseTrial, check_trace, identity, interaction
from run_userscript_gm import cold_start


CASES = ('cold', 'warm', 'reload-warm', 'headers', 'burst', 'stream')
PREAMBLE = b'<!doctype html><!--' + b' ' * 8192 + b'-->'
ELEMENT = b'<html><head>'
SCRIPT = PAGE.removeprefix(b'<!doctype html>')


class Delivery:
    """HTTP response boundaries are test inputs. Only page observations determine order."""
    def __init__(self):
        self.headers = threading.Event()
        self.release = threading.Event()
        self.inline = threading.Event()
        self.timeout = threading.Event()

    def send(self, handler, case):
        prefix = PREAMBLE if case in ('burst', 'stream') else b''
        body = ELEMENT + SCRIPT if prefix else PAGE
        handler.send_response(200)
        handler.send_header('Content-Type', 'text/html; charset=utf-8')
        handler.send_header('Content-Length', str(len(prefix) + len(body)))
        handler.send_header('Cache-Control', 'no-store')
        handler.send_header('X-Content-Type-Options', 'nosniff')
        handler.end_headers()
        if prefix:
            handler.wfile.write(prefix)
        handler.wfile.flush()
        self.headers.set()
        # Some network stacks do not commit before body bytes. Release a
        # stalled navigation, but never credit this as a headers-only commit.
        if case in ('headers', 'burst', 'stream') and not self.release.wait(
                5 if case == 'headers' else 25):
            self.timeout.set()
        if case == 'stream':
            handler.wfile.write(ELEMENT)
            handler.wfile.flush()
            if not self.inline.wait(20):
                self.timeout.set()
            body = SCRIPT
        handler.wfile.write(body)


@contextmanager
def site(serial):
    path = '/chromorph-phase9/' + secrets.token_hex(16) + '/'
    gates = {key: Delivery() for key in ('headers', 'burst', 'stream')}

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            case = self.path.removeprefix(path)
            if self.path != path + case:
                self.send_error(404)
            elif case in ('barrier.js', 'barrier.png'):
                self.send_response(200)
                self.send_header('Content-Type', 'text/javascript' if case.endswith('.js')
                                 else 'image/png')
                self.send_header('Content-Length', '0')
                self.end_headers()
            elif case in ('cold', 'warm'):
                Delivery().send(self, case)
            elif case in gates and not gates[case].headers.is_set():
                gates[case].send(self, case)
            else:
                self.send_error(404)

        def log_message(self, *args):
            pass

    with ThreadingHTTPServer(('127.0.0.1', 0), Handler) as server:
        port = int(cd.adb(serial, ['reverse', 'tcp:0', f'tcp:{server.server_port}']).stdout)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            yield f'http://127.0.0.1:{port}' + path, gates
        finally:
            for gate in gates.values():
                gate.release.set()
                gate.inline.set()
            cd.adb(serial, ['reverse', '--remove', f'tcp:{port}'], check=False)
            server.shutdown()


def summarize(rows):
    if tuple(row['action'] for row in rows) != CASES:
        raise cd.ProbeError('incomplete or reordered first-script observations')
    winners = []
    for row in rows:
        control = row['action'] == 'stream'
        if row['held_inline_until_start'] is not control:
            raise cd.ProbeError('unexpected inline barrier')
        if row['action'] in ('burst', 'stream') and row['root_absent_before_release'] is not True:
            raise cd.ProbeError('missing split response proof')
        clocks = row['clock_ms']
        trace = dict(order=row['order'], main=row['main_unprivileged'], isolated=row['isolated'],
                     leaked=row['leaked'], pageSawStart=row['page_saw_start'],
                     clock=[clocks[k] for k in ('start', 'page', 'dom', 'load')])
        early = check_trace(trace)
        if early != row['before_first_page_script']:
            raise cd.ProbeError('inconsistent first-script observation')
        complete = (early and row['start_ready_state'] == 'loading' and
                    row['order'].index('second-file') < row['order'].index('page-first'))
        if control:
            if not complete:
                raise cd.ProbeError('positive control did not run before released inline')
        elif complete:
            winners.append(row['action'])
    return dict(unheld_documents=len(rows) - 1, pre_inline_complete=winners,
                headers_only_commit=next(r['root_absent_before_release'] for r in rows
                                         if r['action'] == 'headers'),
                positive_control_excluded=True)


def reattached(compat, installed, previous, logs):
    sessions = re.findall(r'CEM engine session (\S+) gen=', logs)
    if not sessions or sessions[-1] == previous:
        return False
    session = (compat or {}).get('session') or {}
    if session.get('session_id') != sessions[-1] or session.get('state') != 'ACTIVE':
        return False
    if checked_host(compat, installed, sessions[-1]) != installed['observed_host']:
        raise cd.ProbeError('host identity changed during recovery')
    marker = logs.rfind('CEM engine session ' + previous + ' gen=')
    proof = logs.rfind('CEM reconnect host artifact verified')
    return 0 <= marker < proof < logs.rfind('CEM engine session ' + sessions[-1] + ' gen=')


def probe_status(compat):
    return {row['id']: row['status'] for row in compat['capabilities']
            if row['id'] in ('webcontents.is_incognito', 'webcontents.is_destroyed',
                             'host.browser_process', 'engine.health')}


def main_pid(serial, package):
    return cd.adb(serial, ['shell', 'pidof', package], check=False).stdout.strip()


def restart_session(serial, report, previous):
    def pid(package):
        return main_pid(serial, package)

    chrome, old = pid(cd.CHROME_PACKAGE), pid(cd.ENGINE_PACKAGE)
    if not chrome.isdecimal() or not old.isdecimal():
        raise cd.ProbeError('missing main process')
    recovery = report['recovery'] = {}
    cd.force_stop(serial, cd.ENGINE_PACKAGE)
    deadline = time.monotonic() + 35
    while time.monotonic() < deadline:
        if pid(cd.CHROME_PACKAGE) != chrome:
            raise cd.ProbeError('host restarted with runtime')
        current = pid(cd.ENGINE_PACKAGE)
        if current.isdecimal() and current != old:
            compat = read_compat(serial)
            logs = cd.adb(serial, ['logcat', '-d', '--pid=' + chrome, 'CEM:I', '*:S']).stdout
            if reattached(compat, report, previous, logs):
                break
        time.sleep(.35)
    else:
        raise cd.ProbeError('no verified replacement session')
    recovery.update(same_host_process=True, new_runtime_process=True,
                    new_session=True, same_host_artifacts=True, probes=probe_status(compat))
    return chrome, current, recovery, compat['session']['session_id']


class StartOrderTrial(PhaseTrial):
    reconnect = 0

    def measure(self):
        self.previous, self.target = None, None
        self.seen, self.loaders = set(), set()
        self.report['documents'] = []
        with site(self.serial) as (self.base, gates):
            session = cold_start(self.serial)
            try:
                self.open_test('cold')
                self.record('cold')
                compat = read_compat(self.serial)
                self.report['observed_host'] = checked_host(compat, self.report, session)
                self.report['probes'] = probe_status(compat)
                self.go('warm')
                self.record('warm')
                self.go('warm', reload=True)
                self.record('reload-warm')
                for case, gate in gates.items():
                    self.split_response(case, gate)
                self.report['summary'] = summarize(self.report['documents'])
                seen_sessions = {session}
                for _ in range(self.reconnect):
                    session = self.restart_runtime(session)
                    if session in seen_sessions:
                        raise cd.ProbeError('recovered a retired session')
                    seen_sessions.add(session)
                    if self.reconnect > 1:
                        self.report.setdefault('cycles', []).append(self.report['recovery'])
            finally:
                for gate in gates.values():
                    gate.release.set()
                    gate.inline.set()
                self.close_test()

    def restart_runtime(self, previous):
        chrome, current, recovery, session = restart_session(self.serial, self.report, previous)
        if self.frame()['loaderId'] != self.loader:
            raise cd.ProbeError('test document lost during rebind')
        recovery['preserved_loader'] = True
        self.go('warm')
        self.record('after-reconnect')
        recovery['document'] = self.report['documents'].pop()
        if (main_pid(self.serial, cd.CHROME_PACKAGE) != chrome or
                main_pid(self.serial, cd.ENGINE_PACKAGE) != current):
            raise cd.ProbeError('process changed during message proof')
        return session

    def record(self, case, absent=None):
        if not self.loader or self.loader in self.loaders:
            raise cd.ProbeError('missing or reused loader')
        self.loaders.add(self.loader)
        self.observe(case, None, None)
        row = self.report['documents'][-1]
        row.update(root_absent_before_release=absent, held_inline_until_start=case == 'stream',
                   leaked=self.report['last_leak'])

    def wait_for(self, condition):
        value = super().wait_for(condition)
        self.report['last_leak'] = value['leaked']
        return value

    def split_response(self, case, gate):
        anchor = interaction.log_checkpoint(self.serial) if case != 'headers' else None
        self.go(case)
        if not gate.headers.wait(1):
            raise cd.ProbeError('missing test response')
        if anchor is not None:
            interaction.wait_log_after(self.serial, 'CEM verified document awaiting root', anchor, 12)
        absent = self.target.evaluate(
            "document.readyState === 'loading' && document.documentElement === null")
        if self.frame()['loaderId'] != self.loader:
            raise cd.ProbeError('document changed before body release')
        gate.release.set()
        if case == 'stream':
            before = self.wait_for(lambda v: 'second-file' in v['order'])
            if before['order'] != ['isolated-start', 'second-file'] or before['startState'] != 'loading':
                raise cd.ProbeError('invalid delayed-inline control')
            gate.inline.set()
        self.record(case, absent is True and not gate.timeout.is_set())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--out', type=Path, required=True)
    parser.add_argument('--serial')
    parser.add_argument('--require-early', action='store_true')
    parser.add_argument('--reconnect', type=int, nargs='?', default=0, const=1, choices=range(1, 7),
                        help='stop only Runtime and verify recovery on the same tab, optionally N times')
    args = parser.parse_args()
    serial = cd.device_serial(args.serial)
    report = dict(schema='chromorph.start-order/1', ok=False)
    try:
        cd.require_unlocked(serial)
        report.update(identity(serial))
        prefs = cd.read_remote_text(serial, cd.ENGINE_PROFILE + '/Preferences')
        if not prefs or json.loads(prefs).get('extensions', {}).get('settings'):
            raise cd.ProbeError('requires initialized, empty test profile')
        trial = StartOrderTrial(serial, report)
        trial.reconnect = args.reconnect
        trial.run()
        report['ok'] = True
    except Exception as exc:
        report['error'] = type(exc).__name__
    finally:
        cd.sleep_screen(serial)
        args.out.write_text(json.dumps(report, indent=2) + '\n', encoding='utf8')
    if not report['ok']:
        return 1
    result = report['summary']
    return int(args.require_early and (
        not result['headers_only_commit'] or len(result['pre_inline_complete']) != result['unheld_documents']))


if __name__ == '__main__':
    raise SystemExit(main())
