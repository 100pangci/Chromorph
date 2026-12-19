#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Install a signed test CRX through Chrome on an empty test profile.

Requires the non-debuggable pair, a connected, unlocked test device and
Chrome's existing local socket. Never provisions or resets a profile. The
fixture remains installed for lifecycle checks. Locks on exit.
"""
import argparse
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import math
import re
from pathlib import Path
import secrets
import subprocess
import threading
import time

import cem_device as cd
from run_package_ui import Trial, fixture_crx, interaction
from secure_document import Target

SOURCE = cd.REPO_ROOT / 'tests/fixtures/extensions/script-phases'
PAGE = b"""<!doctype html><script>
  const first = document.documentElement.dataset;
  first.pageSawStart = String((first.order || '').includes('isolated-start,'));
  window.pageOnly = true;
  function mark(name) {
    const d = document.documentElement.dataset;
    d[name === 'page-first' ? 'pageClock' : name + 'Clock'] = String(performance.now());
    d.order = (d.order || '') + name + ',';
  }
  mark('page-first');
  addEventListener('DOMContentLoaded', () => mark('dom'));
  addEventListener('load', () => mark('load'));
  addEventListener('hashchange', () => {
    history.replaceState({}, '', location.pathname + '#replaced');
    mark('spa');
  });
</script><title>Script phases</title>
<script defer src="barrier.js"></script><img src="barrier.png">"""
SAMPLE = """(() => {
    if (!document.documentElement) return {order:[],result:null};
    const d = document.documentElement.dataset;
    return {order:(d.order || '').split(',').filter(Boolean),
      startState:d.startState, pageSawStart:d.pageSawStart === 'true',
      clock:[d.startClock,d.pageClock,d.domClock,d.loadClock].map(Number),
      main:d.pageWorld === 'true', isolated:d.privateWorld === 'true',
      leaked:!!(globalThis.phaseOwner || globalThis.recordPhase || window.chrome?.runtime?.id),
      result:d.result || null};
})()"""


def check_trace(value):
    order = value['order']
    expected = ('page-first', 'isolated-start', 'second-file', 'dom', 'main-end',
                'isolated-end', 'load', 'isolated-idle')
    if any(order.count(name) != 1 for name in expected):
        raise cd.ProbeError('missing or repeated milestone')
    if not (order.index('page-first') < order.index('dom') < order.index('load')
            < order.index('isolated-idle') and
            order.index('isolated-start') < order.index('second-file')
            < order.index('isolated-end') < order.index('isolated-idle')
            and all(order.index('dom') < order.index(end)
                    for end in ('main-end', 'isolated-end'))):
        raise cd.ProbeError('early end or idle, or file order changed')
    if not value['main'] or not value['isolated'] or value['leaked']:
        raise cd.ProbeError('world boundary failed')
    early = order.index('isolated-start') < order.index('page-first')
    start, page, dom, load = value['clock']
    if (early != value['pageSawStart'] or any(type(x) not in (int, float)
            or not math.isfinite(x) or x < 0 for x in value['clock'])
            or not page <= dom <= load or (early and start > page) or (not early and page > start)):
        raise cd.ProbeError('page, clock and extension disagree on order')
    return early and start < page


@contextmanager
def site(serial):
    prefix = '/chromorph-phase9/' + secrets.token_hex(16) + '/'
    dom, load = threading.Event(), threading.Event()
    streams = {name: (threading.Event(), threading.Event()) for name in ('stream', 'burst')}
    entry = threading.Event()

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            if not self.path.startswith(prefix):
                self.send_error(404)
                return
            data, mime = PAGE, 'text/html'
            command = self.path[len(prefix):]
            lifecycle = command in ('life-a', 'life-b', 'life-renderer')
            if lifecycle:
                data = b"""<!doctype html><script>
                  const data = document.documentElement.dataset;
                  data.early = String(data.starts === '1');
                  data.token = crypto.randomUUID();
                  addEventListener('pageshow', event => {
                    if (!event.isTrusted) return;
                    data.shown = String(Number(data.shown || 0) + 1);
                    data.persisted = String(event.persisted);
                  });
                </script><title>Document activation</title>"""
            if command in streams:
                # Commit a real response without an HTML element. In one
                # case release the element and first inline script together.
                preamble = b'<!doctype html><!--' + b' ' * 8192 + b'-->'
                element = b'<html><head>'
                script = PAGE.removeprefix(b'<!doctype html>')
                data = preamble + element + script
            if command in ('read', 'oopif', 'oopif-entry'):
                child = f'http://localhost:{port}{prefix}' if command != 'read' else ''
                child += 'deep/child.html' if command == 'oopif-entry' else 'child.html'
                if command == 'oopif-entry':
                    data += b'<img src="entry.png">'
                data += (f'<iframe src="{child}"></iframe>' * 2 +
                         '<iframe src="about:blank"></iframe>').encode('ascii')
                data += b"""<script>
                  document.addEventListener('refresh-child', () => {
                    const child = document.querySelector('iframe');
                    child.addEventListener('load', () => {
                      document.dispatchEvent(new Event('child-reloaded'));
                    }, {once:true});
                    if (location.pathname.endsWith('/oopif-entry')) {
                      child.src = child.src;
                    } else if (location.pathname.endsWith('/oopif')) {
                      child.contentWindow.postMessage('reload', new URL(child.src).origin);
                    } else child.contentWindow.location.reload();
                  }, {once:true});
                </script>"""
            if command in ('child.html', 'deep/child.html'):
                data = b'<!doctype html><iframe srcdoc="nested"></iframe>'
                if command == 'deep/child.html':
                    data += (f'<iframe src="http://127.0.0.1:{port}{prefix}grand.html">'
                             '</iframe>').encode('ascii')
                if self.headers.get('Host') == f'localhost:{port}':
                    data += b"""<script>
                      addEventListener('message', e => {
                        if (e.source === parent && e.data === 'reload' &&
                            e.origin === 'http://127.0.0.1:' + location.port) location.reload();
                      });
                    </script>"""
            if command == 'grand.html':
                data = b'<!doctype html><title>Nested cross-site document</title>'
            if command == 'entry.png':
                entry.wait(30)
                data, mime = b'', 'image/png'
            if self.path.endswith('barrier.js'):
                dom.wait(25)
                data, mime = b'/* deferred subresource */', 'text/javascript'
            if self.path.endswith('barrier.png'):
                load.wait(35)
                data, mime = b'', 'image/png'
            self.send_response(200)
            self.send_header('Content-Type', mime)
            self.send_header('Content-Length', str(len(data)))
            self.send_header('Cache-Control', 'private, max-age=60' if lifecycle else 'no-store')
            self.send_header('X-Content-Type-Options', 'nosniff')
            if (command in ('oopif', 'oopif-entry', 'grand.html', 'life-renderer')
                    or self.headers.get('Host') == f'localhost:{port}'):
                self.send_header('Cross-Origin-Opener-Policy', 'same-origin')
                self.send_header('Cross-Origin-Embedder-Policy', 'require-corp')
                self.send_header('Cross-Origin-Resource-Policy', 'cross-origin')
                self.send_header('Origin-Agent-Cluster', '?1')
            self.end_headers()
            if command in streams:
                root, inline = streams[command]
                self.wfile.write(preamble)
                self.wfile.flush()
                if not root.wait(30):
                    return
                if command == 'stream':
                    self.wfile.write(element)
                    self.wfile.flush()
                    if not inline.wait(25):
                        return
                    data = script
                else:
                    data = element + script
            self.wfile.write(data)

        def log_message(self, *args):
            pass

    with ThreadingHTTPServer(('127.0.0.1', 0), Handler) as server:
        port = int(cd.adb(serial, ['reverse', 'tcp:0', f'tcp:{server.server_port}']).stdout)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            yield f'http://127.0.0.1:{port}' + prefix, dom, load, streams, entry
        finally:
            dom.set()
            load.set()
            entry.set()
            for root, inline in streams.values():
                root.set()
                inline.set()
            cd.adb(serial, ['reverse', '--remove', f'tcp:{port}'], check=False)
            server.shutdown()


class PhaseTrial(Trial):
    toggle = False
    oopif = False
    stream = False
    source = SOURCE

    def prepare(self, directory):
        meta = fixture_crx().build(self.source, directory)
        path = directory / ('Chromorph-' + secrets.token_hex(5) + '.crx')
        (directory / meta['crx']['file']).rename(path)
        return meta['extension']['id'], {'1.0': path}

    def exercise(self, paths):
        self.choose(paths['1.0'])
        self.confirm(('Install extension', '安装扩展程序'))
        self.persisted('1.0')
        self.measure()

    def measure(self):
        self.report['documents'] = []
        self.previous = None
        self.seen = set()
        with site(self.serial) as (base, dom, load, streams, entry):
            self.base = base
            self.target = None
            try:
                self.open_test('register')
                self.wait_for(lambda v: 'second-file' in v['order'])
                dom.set()
                self.wait_for(lambda v: 'isolated-end' in v['order'] and 'main-end' in v['order'])
                load.set()
                self.observe('register', None, 'original.js')
                self.go('update')
                self.observe('update', 'dynamic-original', 'updated.js')
                if self.stream:
                    for name, gates in streams.items():
                        self.measure_stream(name, *gates)
                self.go('read')
                self.observe('read', 'dynamic-updated', 'updated.js')
                self.go('read', reload=True)
                self.observe('reload', 'dynamic-updated', 'updated.js')
                self.target.call('Page.navigate', url=base + 'read#spa')
                current = self.wait_for(lambda v: 'spa' in v['order'])
                check_trace(current)
                if (current['order'] != self.report['documents'][-1]['order'] + ['spa'] or
                        json.loads(current['result'])['doc'] != self.previous['doc']):
                    raise cd.ProbeError('same-document navigation replaced the script state')
                self.step('fragment and replaceState retained the document')
                if self.oopif:
                    self.go('oopif')
                    self.observe('oopif', 'dynamic-updated', 'updated.js')
                    self.go('oopif', reload=True)
                    self.observe('oopif-reload', 'dynamic-updated', 'updated.js')
                    self.measure_child_entry(entry)
                self.restart_with_patterns(['http://127.0.0.1/chromorph-phase9/*',
                                            'http://127.0.0.1/chromorph-never/*'])
                self.open_test('cold')
                self.observe('cold', 'dynamic-updated', 'updated.js')
                if self.toggle:
                    self.close_test()
                    self.toggle_extension()
                    self.open_test('reenabled')
                    self.observe('reenabled', 'dynamic-updated', 'updated.js')
                self.go('unregister')
                self.observe('unregister', 'dynamic-updated', None)
                self.go('after')
                self.observe('after', None, None)
                self.restart_with_patterns([])
                self.open_test('cold-empty')
                self.observe('cold-empty', None, None)
            finally:
                self.close_test()

    def measure_child_entry(self, entry):
        def active():
            history = self.target.call('Page.getNavigationHistory')
            row = history['entries'][history['currentIndex']]
            if row['url'] != self.base + 'oopif-entry':
                raise cd.ProbeError('unexpected joint history entry')
            return history['currentIndex'], row['id'], self.frame()['loaderId']

        self.go('oopif-entry')
        self.wait_for(lambda v: 'second-file' in v['order'])
        before = active()
        entry.set()
        try:
            self.observe('oopif-entry', 'dynamic-updated', 'updated.js')
        finally:
            after = active()
            self.report['joint_history'] = dict(position_changed=before[0] != after[0],
                                                entry_changed=before[1] != after[1],
                                                same_loader=before[2] == after[2] == self.loader)
        if not all(self.report['joint_history'].values()):
            raise cd.ProbeError('missing joint history transition')

    def measure_stream(self, name, root, inline):
        anchor = interaction.log_checkpoint(self.serial)
        self.go(name)
        # Use the host checkpoint only for scheduling the server. All
        # execution assertions come from the signed CRX and the real page.
        interaction.wait_log_after(self.serial, 'CEM verified document awaiting root', anchor, 12)
        if (self.frame()['loaderId'] != self.loader or not self.target.evaluate(
                "document.readyState === 'loading' && document.documentElement === null")):
            raise cd.ProbeError('initial response already created a document element')
        root.set()
        if name == 'stream':
            before = self.wait_for(lambda v: 'second-file' in v['order'])
            if before['order'] != ['isolated-start', 'second-file'] or before['startState'] != 'loading':
                raise cd.ProbeError('missing extension execution between response chunks')
            inline.set()
        self.observe(name, 'dynamic-updated', 'updated.js')
        self.report['documents'][-1].update(no_root_at_proof=True,
                                            held_inline_until_start=name == 'stream')

    def restart_with_patterns(self, expected):
        self.close_test()
        cd.force_stop(self.serial, cd.CHROME_PACKAGE)
        cd.force_stop(self.serial, cd.ENGINE_PACKAGE)
        # Observe only after both processes have stopped. Waiting for a write
        # before killing the service hides loss of the startup index on Android.
        prefs = json.loads(cd.read_remote_text(self.serial, cd.ENGINE_PROFILE + '/Preferences'))
        item = prefs['extensions']['settings'][self.report['id']]
        patterns = item.get('persistent_script_url_patterns')
        matches = isinstance(patterns, list) and sorted(patterns) == sorted(expected)
        self.report.setdefault('stopped_profile', []).append(dict(
            expected_count=len(expected), exact_patterns=matches))
        if not matches:
            raise cd.ProbeError('stopped profile did not retain the exact URL pattern set')
        # A log byte offset can skip a new session after the buffer rotates.
        # The stopped profile is checked above. Observe the fresh Chrome PID.
        from run_userscript_gm import cold_start
        cold_start(self.serial)
        self.persisted('1.0')

    def open_test(self, command):
        self.previous = None
        address = self.base + command
        self.target = Target(self.serial, 'chrome_devtools_remote')
        cd.open_url(self.serial, address)
        self.target.connect(lambda url: url == address)
        self.target.call('Page.enable')
        self.loader = self.frame()['loaderId']

    def close_test(self):
        target, self.target = self.target, None
        if not target:
            return
        try:
            if target.ws and target.call('Page.getFrameTree')['frameTree']['frame']['url'].startswith(self.base):
                with target.http.open(
                        f'http://{target.host}/json/close/{target.target_id}', timeout=5):
                    pass
        finally:
            target.close()

    def toggle_extension(self):
        services = interaction.secure_get(self.serial, 'enabled_accessibility_services')
        enabled = interaction.secure_get(self.serial, 'accessibility_enabled')
        try:
            interaction.set_enabled_services(self.serial, services,
                                             (interaction.MENU_SERVICE_COMPONENT,))
            self.ax = True
            self.open_manager()
            for state in (False, True):
                _, control = self.row(not state, '1.0')
                interaction.activate_node(self.serial, control)
                self.persisted('1.0', state)
                self.row(state, '1.0')
        finally:
            self.ax = False
            interaction.restore_setting(self.serial, 'enabled_accessibility_services', services)
            interaction.restore_setting(self.serial, 'accessibility_enabled', enabled)

    def frame(self):
        return self.target.call('Page.getFrameTree')['frameTree']['frame']

    def go(self, command, reload=False):
        url = self.base + command
        if reload:
            self.target.call('Page.reload', ignoreCache=True)
        else:
            response = self.target.call('Page.navigate', url=url)
            if not response.get('loaderId') or response.get('errorText'):
                raise cd.ProbeError('missing navigation identity')
        end = time.monotonic() + 16
        while time.monotonic() < end:
            frame = self.frame()
            if (frame.get('loaderId') and frame['loaderId'] != self.loader and
                    (reload or frame['loaderId'] == response['loaderId']) and
                    frame['url'] == url and not frame.get('unreachableUrl')):
                self.loader = frame['loaderId']
                return
            time.sleep(.1)
        raise cd.ProbeError('new document not observed')

    def wait_for(self, condition):
        end = time.monotonic() + 14
        while time.monotonic() < end:
            if self.frame()['loaderId'] != self.loader:
                raise cd.ProbeError('unexpected document change')
            value = self.target.evaluate(SAMPLE)
            if self.frame()['loaderId'] != self.loader:
                raise cd.ProbeError('result for a different document')
            self.report['last_order'] = value['order']
            if condition(value):
                return value
            time.sleep(.12)
        raise cd.ProbeError('missing phase or native message')

    def observe(self, action, expected, next_file):
        value = self.wait_for(lambda v: v['result'] is not None)
        early = check_trace(value)
        result = json.loads(value['result'])
        sample = dict(action=action, order=value['order'], before_first_page_script=early,
                      start_ready_state=value['startState'], page_saw_start=value['pageSawStart'],
                      clock_ms=dict(zip(('start', 'page', 'dom', 'load'), value['clock'])),
                      main_unprivileged=value['main'], isolated=value['isolated'])
        self.report['documents'].append(sample)
        if 'failure' in result:
            sample['failure'] = result['failure']
            raise cd.ProbeError('worker or registration failure')
        if (result['id'] != self.report['id'] or not result['doc'] or
                result['doc'] in self.seen or (self.previous and (
                    self.previous['tab'] != result['tab'] or result.get('stale') is not True))):
            raise cd.ProbeError('sender or previous-document rejection failed')
        sample['policy'] = result.get('policy')
        sample['port_round_trips'] = {key: result.get(key) for key in ('toTab', 'toWorker')}
        if sample['port_round_trips'] != dict(toTab=2, toWorker=2):
            raise cd.ProbeError('port routing, sequence or disconnect failed')
        if sample['policy'] != dict(incognito=False, file=False, rejected=True, snapshot=True,
                                    languageListValid=True):
            raise cd.ProbeError('unexpected policy or window response')
        split = action in ('oopif', 'oopif-reload', 'oopif-entry')
        nested = split or action in ('read', 'reload')
        sample['frames'] = result.get('frames')
        count = 8 if action == 'oopif-entry' else 6 if nested else 1
        if sample['frames'] != dict(count=count, nested=nested,
                                    old=result['stale'], split=split):
            raise cd.ProbeError('frame identity or stale document mismatch')
        if split:
            tree = self.target.call('Page.getFrameTree')['frameTree']
            children = tree.get('childFrames', [])
            if (tree['frame']['loaderId'] != self.loader or len(children) != 1
                    or children[0]['frame']['url'] != 'about:blank'
                    or not self.target.evaluate('crossOriginIsolated')):
                raise cd.ProbeError('missing isolated cross-site frame targets')
            sample['local_children'] = len(children)
            sample['cross_origin_isolated'] = True
        if nested:
            sample['refresh'] = result.get('refresh')
            if sample['refresh'] != dict(reloaded=True, siblingPreserved=True,
                                         oldSubtreeMissing=True, split=split):
                raise cd.ProbeError('child reload lost frame identity or retained a stale document')
        self.seen.add(result['doc'])
        self.previous = result
        sample.update(new_document=True, old_document_rejected=result['stale'],
                      registered_files=result['files'])
        flags = {}
        if next_file:
            flags = {'phase-check': True, 'explicit': action != 'register'}
            if action not in ('cold', 'reenabled'):
                flags['temporary'] = action == 'register'
        sample['persistence'] = result['persisted']
        if sample['persistence'] != flags:
            raise cd.ProbeError('unexpected persistence policy')
        actual = [s for s in value['order'] if s.startswith('dynamic-')]
        if actual != ([expected] if expected else []) or result['files'] != (
                [[next_file]] if next_file else []):
            raise cd.ProbeError('unexpected dynamic script state')
        self.step(action + ' verified')


class LifecycleTrial(PhaseTrial):
    source = SOURCE.parent / 'document-lifecycle'
    renderer = False

    def read_page(self, label, path):
        deadline = time.monotonic() + 20
        while time.monotonic() < deadline:
            if self.frame().get('url') != self.base + path:
                time.sleep(.1)
                continue
            value = self.target.evaluate("""(() => {
                const d = document.documentElement?.dataset;
                return d?.shown && d.reply ? {
                  reply:JSON.parse(d.reply), starts:Number(d.starts),
                  shown:Number(d.shown), persisted:d.persisted === 'true', token:d.token,
                  early:d.early === 'true'
                } : null;
            })()""")
            if value and value['reply']['count'] == value['shown']:
                break
            time.sleep(.15)
        else:
            raise cd.ProbeError('missing lifecycle report')
        frame = self.frame()
        if frame['url'] != self.base + path or not frame.get('loaderId'):
            raise cd.ProbeError('document changed while sampling')
        value['loader'] = frame['loaderId']
        self.report['lifecycle'][label] = {
            k: value[k] for k in ('shown', 'starts', 'persisted', 'early')
        }
        self.report['lifecycle'][label]['message_and_injection'] = value['reply'].get('ok') is True
        return value

    def restart_renderer(self):
        # The Chromium termination test URL exits the renderer without a
        # crash dump. Only exercise it in our own single-frame isolated site.
        self.go('life-renderer')
        first = self.read_page('before_exit', 'life-renderer')
        old_pid, fresh, first_proof = self.replace_renderer(first, 'rebuilt')
        next_pid, _, second_proof = self.replace_renderer(fresh, 'rebuilt_again')
        self.report['renderer'] = dict(distinct_android_renderers=old_pid != next_pid,
                                       cycles=[first_proof, second_proof])
        if old_pid == next_pid:
            raise cd.ProbeError('renderer PID unexpectedly reused')

    def replace_renderer(self, first, label):
        target = self.target
        origin = self.base.split('/chromorph-phase9/')[0]
        with target.http.open(f'http://{target.host}/json/list', timeout=5) as response:
            same_origin = [item['id'] for item in json.load(response)
                           if item.get('url', '').startswith(origin + '/')]
        if (same_origin != [target.target_id] or not first['reply'].get('ok') or
                self.frame()['loaderId'] != first['loader'] or
                self.frame()['url'] != self.base + 'life-renderer' or
                target.evaluate("location.origin") != origin or
                not target.evaluate("crossOriginIsolated && originAgentCluster && !opener && "
                                    "window === top && !frames.length && !navigator.serviceWorker.controller")):
            raise cd.ProbeError('disposable isolated renderer not proven')
        before = cd.adb(self.serial, ['shell', 'pidof', cd.CHROME_PACKAGE]).stdout.strip()
        if not before.isdecimal():
            raise cd.ProbeError('missing host process')
        isolate = target.call('Runtime.getIsolateId')['id']

        def exits():
            # Only extract the PID from Chromium's intentional test URL
            # termination record. Never persist logs, PIDs or isolate IDs.
            log = cd.adb(self.serial, ['logcat', '-d', '-v', 'brief', '-s', 'chromium:E']).stdout
            return re.findall(r'E/chromium\(\s*(\d+)\): [^\n]*chrome_debug_urls.cc:\d+\] '
                              'Intentionally terminating current process because user navigated '
                              'to chrome://kill/', log)

        previous = exits()
        target.call('Inspector.enable')
        target.sequence += 1
        target.ws.send(json.dumps(dict(id=target.sequence, method='Page.navigate',
                                       params={'url': 'chrome://kill/'})))
        deadline = time.monotonic() + 12
        while time.monotonic() < deadline:
            event = json.loads(target.ws.recv(timeout=12))
            if event.get('method') == 'Inspector.targetCrashed':
                break
            if event.get('id') == target.sequence and 'error' in event:
                raise cd.ProbeError('renderer termination unavailable')
        else:
            raise cd.ProbeError('renderer exit not observed')
        ended = exits()
        if not ended or ended[-1] in previous or ended[-1] == before:
            raise cd.ProbeError('missing distinct renderer termination evidence')
        gone = ended[-1]
        if gone in cd.adb(self.serial, ['shell', 'ps', '-A', '-o', 'PID']).stdout.split():
            raise cd.ProbeError('renderer has not exited')
        self.go('life-renderer', reload=True)
        fresh = self.read_page(label, 'life-renderer')
        proof = dict(exit_event=True, android_process_gone=True, isolated_single_frame_origin=True,
            new_isolate=isolate != target.call('Runtime.getIsolateId')['id'],
            host_preserved=before == cd.adb(self.serial, ['shell', 'pidof', cd.CHROME_PACKAGE]).stdout.strip(),
            same_tab=first['reply']['tab'] == fresh['reply']['tab'],
            new_document=first['reply']['doc'] != fresh['reply']['doc'],
            new_loader=first['loader'] != fresh['loader'],
            executed_once=fresh['starts'] == 1 and fresh['reply'].get('ok') is True)
        if not all(proof.values()):
            raise cd.ProbeError('renderer replacement not proven')
        # webNavigation exposes a RenderProcessHost ID. The host can
        # survive an OS child exit and be reused on reload.
        proof['render_process_host_reused'] = first['reply']['process'] == fresh['reply']['process']
        return gone, fresh, proof

    def measure(self):
        self.report['lifecycle'] = {}
        with site(self.serial) as (self.base, dom, load, _, _):
            dom.set()
            load.set()
            try:
                self.open_test('life-a')
                a = self.read_page('start', 'life-a')
                history = self.target.call('Page.getNavigationHistory')
                entry = history['entries'][history['currentIndex']]
                if entry['url'] != self.base + 'life-a':
                    raise cd.ProbeError('unexpected entry')
                self.go('life-b')
                b = self.read_page('navigate', 'life-b')
                self.target.call('Page.navigateToHistoryEntry', entryId=entry['id'])
                back = self.read_page('back', 'life-a')
                self.loader = back['loader']
                self.go('life-a', reload=True)
                reload = self.read_page('reload', 'life-a')
                self.report['identity'] = dict(
                    back_same_page=back['token'] == a['token'],
                    back_same_loader=back['loader'] == a['loader'],
                    back_same_document=back['reply'].get('doc') == a['reply'].get('doc'),
                    back_same_renderer=back['reply'].get('process') == a['reply'].get('process'),
                    same_tab=len({x['reply'].get('tab') for x in (a, b, back, reload)}) == 1,
                    new_documents=len({x['reply'].get('doc') for x in (a, b, reload)}) == 3,
                    reload_replaced=reload['loader'] != back['loader'] and reload['token'] != back['token'])
                if (not all(self.report['identity'].values()) or not back['persisted'] or
                        back['shown'] != 2 or any(v['starts'] != 1 or not v['message_and_injection']
                        for v in self.report['lifecycle'].values())):
                    raise cd.ProbeError('restored document not confirmed')
                if self.renderer:
                    self.restart_renderer()
            finally:
                self.close_test()


class InjectionTrial(PhaseTrial):
    source = SOURCE.parent / 'programmatic'

    def measure(self):
        expected = dict(unknownFrame=True, conflict=True, isolated=dict(sum=22, api=True),
                        main=dict(api=False, leaked=False), files=42, message=True,
                        before=['', ''], added=['injected', 'installed'],
                        oneLeft=['injected', 'installed'], fileOnly=['', 'installed'],
                        after=['', ''])
        sample = """(() => {
          const d = document.documentElement?.dataset;
          return d?.trace ? {...JSON.parse(d.trace), main: window.programmaticPage === 'actual',
            misrouted: !!d.misrouted, leaked: !!window.privateMarker || !!window.chrome?.runtime?.id,
            addedNodes: document.querySelectorAll('style').length} : null;
        })()"""
        self.report['injections'] = []
        with site(self.serial) as (self.base, dom, load, _, _):
            dom.set()
            load.set()
            try:
                self.open_test('programmatic')
                for reload in (False, True):
                    if reload:
                        self.go('programmatic', reload=True)
                        expected['stale'] = True
                    deadline = time.monotonic() + 40
                    while time.monotonic() < deadline:
                        if self.frame()['loaderId'] != self.loader:
                            raise cd.ProbeError('unexpected loader before read')
                        result = self.target.evaluate(sample)
                        if self.frame()['loaderId'] != self.loader:
                            raise cd.ProbeError('unexpected loader after read')
                        if result:
                            self.report['injections'].append(result)
                            if result != dict(trace=expected, complete=True, main=True, misrouted=False,
                                              leaked=False, addedNodes=0):
                                raise cd.ProbeError('unexpected scripting trace')
                            break
                        time.sleep(.2)
                    else:
                        raise cd.ProbeError('no scripting report')
            finally:
                self.close_test()


def identity(serial):
    def package_hash(package):
        paths = cd.adb(serial, ['shell', 'pm', 'path', package]).stdout.splitlines()
        return {Path(line[8:]).name: cd.adb(serial, ['shell', 'sha256sum', line[8:]]).stdout.split()[0]
                for line in paths if line.startswith('package:')}
    info = cd.adb(serial, ['shell', 'dumpsys', 'package', cd.CHROME_PACKAGE]).stdout
    return dict(source_revision=subprocess.check_output(['git', 'rev-parse', 'HEAD'],
                cwd=cd.REPO_ROOT, text=True).strip(), chrome=info.split('versionName=')[1].split()[0],
                chrome_apks=package_hash(cd.CHROME_PACKAGE),
                android=cd.adb(serial, ['shell', 'getprop', 'ro.build.version.release']).stdout.strip(),
                abi=cd.adb(serial, ['shell', 'getprop', 'ro.product.cpu.abi']).stdout.strip(),
                loader_sha256=package_hash('org.cem.loader')['base.apk'],
                runtime_sha256=package_hash(cd.ENGINE_PACKAGE)['base.apk'])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--out', required=True, type=Path)
    fixture = parser.add_mutually_exclusive_group()
    fixture.add_argument('--lifecycle', action='store_true',
                         help='Require a real BFCache restore, fresh messages and same-URL reload.')
    parser.add_argument('--renderer', action='store_true',
                        help='After --lifecycle, terminate only the isolated test renderer and reload.')
    fixture.add_argument('--injections', action='store_true',
                        help='Use the signed executeScript and CSS fixture on load and reload.')
    parser.add_argument('--oopif', action='store_true',
                        help='Require a separate renderer for two cross-site child subtrees.')
    parser.add_argument('--stream', action='store_true',
                        help='Compare a held inline script with one sent alongside the HTML element.')
    parser.add_argument('--toggle', action='store_true',
                        help='Also disable and re-enable via the Chrome manager using the AX driver.')
    args = parser.parse_args()
    if args.renderer and not args.lifecycle:
        parser.error('--renderer requires --lifecycle')
    if (args.injections or args.lifecycle) and (args.oopif or args.stream or args.toggle):
        parser.error('these fixtures require separate runs')
    serial = cd.device_serial(None)
    report = dict(schema='chromorph.script-phases/1', ok=False)
    try:
        cd.require_unlocked(serial)
        report.update(identity(serial))
        prefs = cd.read_remote_text(serial, cd.ENGINE_PROFILE + '/Preferences')
        if not prefs or json.loads(prefs).get('extensions', {}).get('settings'):
            raise cd.ProbeError('requires initialized, empty test profile')
        trial = (InjectionTrial if args.injections else
                 LifecycleTrial if args.lifecycle else PhaseTrial)(serial, report)
        trial.toggle = args.toggle
        trial.renderer = args.renderer
        trial.oopif = args.oopif
        trial.stream = args.stream
        trial.run()
        report['ok'] = True
    except Exception as exc:
        report['error'] = type(exc).__name__
        # ADB errors can contain private device data.
        print('phase check failed', type(exc).__name__, flush=True)
    finally:
        cd.sleep_screen(serial)
        args.out.write_text(json.dumps(report, indent=2) + '\n', encoding='utf8')
    return 0 if report['ok'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
