# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Black-box test data and actions for a signed Stylus CRX. Never packaged in an APK."""
import argparse
from functools import partial
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import secrets
import sys
import threading
import time
import urllib.request

import cem_device as cd
import run_g7_interaction as interaction
import run_crx_package as package

PAGE = b"""<!doctype html><meta charset=utf-8><title>Controlled document</title>
<p id="sample">Style round trip</p>
<script>
const sample = document.getElementById('sample');
let last;
function report() {
  const result = JSON.stringify([getComputedStyle(sample).backgroundColor,
      Boolean(window.chrome?.runtime?.id || window.API || window['apply.js'])]);
  if (last !== result) {
    last = result;
    fetch(location.pathname, {method:'POST',body:result});
  }
}
report(); setInterval(report, 75);
setInterval(async () => {
  const r = await fetch(location.pathname + '/command', {cache: 'no-store'});
  if (r.ok) {
    const cmd = await r.text();
    if (cmd === 'reload') location.reload();
    if (cmd === 'history') history.replaceState(null, '', location.href);
    if (cmd === 'outside') location.assign(location.pathname + '/outside');
  }
}, 300);
</script>"""
BASE = 'rgba(0, 0, 0, 0)'
COLOR = 'rgb(17, 93, 181)'


class StyleTrial:
    def __init__(self, serial, extension_id, report, *, production=None, acceptance=None,
                 with_frame=False):
        self.serial = serial
        self.extension_id = extension_id
        self.report = report
        self.observed = report['observed'] = []
        self.path = '/' + secrets.token_hex(16)
        self.ws = self.forward = self.reverse = self.server = None
        self.sequence = 0
        self.command = ''
        self.production = production
        self.acceptance = acceptance
        self.restore_pending = False
        self.body = PAGE
        if with_frame:
            self.body += b'<iframe srcdoc="<p>Child document</p>"></iframe>'
        self.report['child_frame'] = with_frame

    def open(self, serial):
        trial = self

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                if self.path in (trial.path + '/command', trial.path + '/outside/command'):
                    command, trial.command = trial.command.encode(), ''
                    self.send_response(200)
                    self.send_header("Content-Length", str(len(command)))
                    self.end_headers()
                    self.wfile.write(command)
                    return
                if self.path not in (trial.path, trial.path + '/outside'):
                    self.send_error(404)
                    return
                self.send_response(200)
                self.send_header("Content-Type", "text/html")
                self.send_header("Content-Length", str(len(trial.body)))
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                self.wfile.write(trial.body)

            def do_POST(self):
                size = int(self.headers.get('Content-Length', 0))
                if self.path not in (trial.path, trial.path + '/outside') or not 0 < size <= 96:
                    self.send_error(400)
                    return
                color, leak = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
                if color not in (COLOR, BASE) or leak is not False:
                    trial.observed.append('unexpected')
                else:
                    trial.observed.append(color)
                self.send_response(204)
                self.end_headers()

            def log_message(self, *args):
                pass

        self.server = ThreadingHTTPServer(('127.0.0.1', 0), Handler)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.reverse = int(cd.adb(serial, ['reverse', 'tcp:0', f'tcp:{self.server.server_port}']).stdout)
        self.url = f'http://127.0.0.1:{self.reverse}{self.path}'
        self.navigate()
        self.expect([BASE])

    def navigate(self, reload=False):
        before = len(interaction.log_text(self.serial))
        if reload:
            self.command = 'reload'
        else:
            cd.open_url(self.serial, self.url)
        interaction.wait_log_after(self.serial, "CEM host commit commit{url=" + self.url + ",", before, 20)
        interaction.wait_log_after(self.serial, "CEM isolated document proof matched", before, 15)
        interaction.wait_log_after(self.serial, "CEM isolated content scripts executed=", before, 15)

    def expect(self, values):
        deadline = time.monotonic() + 12
        while time.monotonic() < deadline and self.observed == values[:len(self.observed)]:
            if self.observed == values:
                print('page state', len(values), values[-1], flush=True)
                return
            time.sleep(.1)
        raise cd.ProbeError(f'computed style sequence mismatch at step {len(values)}: {self.observed[:8]}')

    def connect(self):
        from websockets.sync.client import connect
        self.forward = int(cd.adb(self.serial, [
            'forward', 'tcp:0', 'localabstract:chromorph_test_devtools_remote']).stdout)
        host = f'127.0.0.1:{self.forward}'
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        with opener.open(f'http://{host}/json/list', timeout=5) as response:
            targets = json.load(response)
        expected = f'chrome-extension://{self.extension_id}/popup.html'
        pages = [x for x in targets if x['url'].split('?')[0] == expected and x['type'] == 'page']
        if len(pages) != 1:
            raise cd.ProbeError(f'expected one signed popup, found {len(pages)} in {[x["type"] for x in targets]}')
        self.ws = connect(f'ws://{host}/devtools/page/{pages[0]["id"]}',
                          open_timeout=6, close_timeout=2, proxy=None)

    def popup_eval(self, expression):
        self.sequence += 1
        self.ws.send(json.dumps({'id': self.sequence, 'method': 'Runtime.evaluate', 'params': {
            'expression': expression, 'awaitPromise': True, 'returnByValue': True}}))
        while True:
            response = json.loads(self.ws.recv(timeout=12))
            if response.get('id') == self.sequence:
                break
        result = response.get('result', {})
        if 'exceptionDetails' in result or 'error' in response:
            exc = result.get('exceptionDetails', {}).get('exception', {})
            raise cd.ProbeError('popup test operation failed: ' + exc.get('description', 'protocol error').splitlines()[0][:115])
        return result['result'].get('value')

    def switch(self, apk):
        cd.force_stop(self.serial, cd.CHROME_PACKAGE)
        cd.force_stop(self.serial, cd.ENGINE_PACKAGE)
        result = cd.adb(self.serial, ['install', '-r', str(apk)], timeout=120)
        if 'Success' not in result.stdout:
            raise cd.ProbeError('runtime switch failed')
        print('runtime switched', flush=True)

    def exercise(self, serial, page, before, title):
        self.connect()
        if self.report['child_frame']:
            result = self.popup_eval("""(async () => {
                const [tab] = await chrome.tabs.query({active:true,currentWindow:true});
                const tree = await chrome.webNavigation.getAllFrames({tabId:tab.id});
                const top = tree.find(f => f.frameId === 0);
                const child = tree.find(f => f.frameId !== 0);
                return tree.length === 2 && child.parentFrameId === 0 &&
                    child.parentDocumentId === top.documentId && child.documentId !== top.documentId &&
                    child.url === 'about:srcdoc' && child.processId === top.processId;
            })()""")
            if result is not True:
                raise cd.ProbeError('incorrect frame tree or parent identity')
            self.report['verified_child_document'] = True
        style = {'name': 'Controlled round trip', 'enabled': True,
                 'sections': [{'urls': [self.url],
                               'code': '#sample {background-color: rgb(17, 93, 181) !important}'}]}
        saved = self.popup_eval('(async()=> (await API.styles.editSave(' + json.dumps(style) + ')).id)()')
        if type(saved) is not int or saved < 1:
            raise cd.ProbeError('missing new style ID')
        self.report['saved'] = True
        print('saved', flush=True)
        expected = [BASE, COLOR]
        self.expect(expected)
        self.disconnect()
        cd.press_back(serial)
        if self.production:
            self.restore_pending = True
            self.switch(self.production)
            self.navigate()
            expected.extend([BASE, COLOR])
            self.expect(expected)
            self.report['production_sha256'] = hashlib.sha256(self.production.read_bytes()).hexdigest()
        self.navigate(reload=True)
        expected.extend([BASE, COLOR])
        self.expect(expected)
        self.report['applied_after_reload'] = True
        start = len(interaction.log_text(serial))
        self.command = 'history'
        interaction.wait_log_after(serial, "sameDocument=true", start, 10)
        page, before, stats = package.open_action(serial, title)
        self.report['action'] = stats
        nodes = package.checkboxes(serial, page, before)
        checked = [n for n in nodes if n['checked'] == 'true']
        if len(checked) != 1:
            raise cd.ProbeError(f'expected one enabled style, saw {len(checked)} of {len(nodes)}')
        selected = checked[0]
        for color in (BASE, COLOR):
            offset = len(interaction.log_text(serial))
            interaction.activate_node(serial, selected)
            interaction.wait_log_after(serial, 'CEM remote page AX click: page=' + page, offset, 5)
            expected.append(color)
            self.expect(expected)
            matches = [n for n in package.checkboxes(serial, page, before)
                       if n['bounds'] == selected['bounds'] and n['class'] == selected['class']
                       and n['checked'] != selected['checked']]
            if len(matches) != 1:
                raise cd.ProbeError('style control state did not change')
            selected = matches[0]
        if 'CEM isolated content scripts executed=' in interaction.log_text(serial)[start:]:
            raise cd.ProbeError('same-document navigation repeated content script')
        self.report['history_without_reinjection'] = True
        self.report['checkbox_roundtrip'] = True
        if self.production:
            cd.press_back(serial)
            # The same CSS selector exists on another ordinary document.
            # Wait for its own worker round trip and a fresh style observation.
            offset = len(interaction.log_text(serial))
            self.command = 'outside'
            interaction.wait_log_after(serial, 'CEM host commit commit{url=' + self.url + '/outside,',
                                       offset, 15)
            interaction.wait_log_after(serial, 'CEM isolated content scripts executed=', offset, 15)
            deadline = time.monotonic() + 10
            while time.monotonic() < deadline:
                if any('fromWorker=' in line and 'fromWorker=0 ' not in line
                       for line in interaction.log_text(serial)[offset:].splitlines()):
                    break
                time.sleep(.1)
            else:
                raise cd.ProbeError('no worker response on the unmatched document')
            expected.append(BASE)
            self.expect(expected)
            time.sleep(1)
            self.expect(expected)
            self.report['unmatched_path_unchanged'] = True
            self.switch(self.acceptance)
            self.restore_pending = False
            self.navigate()
            expected.extend([BASE, COLOR])
            self.expect(expected)
            package.open_action(serial, title)
        self.connect()
        self.popup_eval(f'API.styles.remove({saved})')
        expected.append(BASE)
        self.expect(expected)
        self.report['removed'] = True

    def disconnect(self):
        if self.ws:
            self.ws.close()
            self.ws = None
        if self.forward:
            cd.adb(self.serial, ['forward', '--remove', f'tcp:{self.forward}'], check=False)
            self.forward = None

    def close(self):
        self.disconnect()
        if self.reverse:
            cd.adb(self.serial, ['reverse', '--remove', f'tcp:{self.reverse}'], check=False)
        if self.server:
            self.server.shutdown()
            self.server.server_close()
        if self.restore_pending:
            self.switch(self.acceptance)


def main(trial_class=StyleTrial):
    parser = argparse.ArgumentParser(add_help=False)
    parser.add_argument('--production-apk', type=Path)
    parser.add_argument('--acceptance-apk', type=Path)
    parser.add_argument('--with-frame', action='store_true')
    args, remaining = parser.parse_known_args()
    if args.production_apk or args.acceptance_apk:
        if not all(f and f.is_file() for f in [args.production_apk, args.acceptance_apk]):
            parser.error('paired mode requires both runtime APKs')
    sys.argv[1:] = remaining
    return package.main(partial(trial_class, production=args.production_apk,
                                acceptance=args.acceptance_apk, with_frame=args.with_frame))


if __name__ == "__main__":
    raise SystemExit(main())
