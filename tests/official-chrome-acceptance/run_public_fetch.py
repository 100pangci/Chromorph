#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Observe HTTPS Fetch with the signed extensions on a disposable Chrome profile.

Use the original editor to save phase9-network-input.user.js. Install the
original filter via Chrome's menu. Change its enabled state in the manager
between runs. This observer only clicks the rendered button and reads events.
"""
import argparse
import hashlib
import json
from pathlib import Path
import re
import secrets
import time
from xml.etree import ElementTree

import cem_device as cd
from run_script_phases import identity
from run_userscript_gm import VM_ID, cold_start
from secure_document import Target


UBOL_ID = 'ddkjiahejlhfcafbddmgiahcphecmpfh'
BEACON = 'https://static.cloudflareinsights.com/beacon.min.js'
ANALYTICS = 'https://www.google-analytics.com/analytics.js'
CONTROL = 'https://example.com/?control'


class Observer:
    def __init__(self, url, results, expected=None):
        self.url, self.results = url, results
        self.expected = expected or {u: ('Fetch', u) for u in (BEACON, ANALYTICS, CONTROL)}
        self.frame = None
        self.pending = {}

    def __call__(self, method, event):
        if not self.frame:
            return
        key = event.get('requestId')
        if method == 'Network.requestWillBeSent':
            request = event['request']
            url = request['url']
            if key in self.pending:
                raise cd.ProbeError('duplicate request or redirect')
            if url not in self.expected:
                return
            kind, label = self.expected[url]
            if label in self.results:
                raise cd.ProbeError('duplicate request or redirect')
            if (not isinstance(key, str) or not key or event.get('frameId') != self.frame['id'] or
                    event.get('loaderId') != self.frame['loaderId'] or
                    event.get('documentURL') != self.url or event.get('type') != kind or
                    request['method'] != 'GET' or 'redirectResponse' in event or
                    event['initiator'].get('type') != 'script'):
                raise cd.ProbeError('unverified request identity')
            self.pending[key] = self.results[label] = dict(main_frame=True, main_loader=True,
                                                          type=kind, method='GET')
        elif key in self.pending:
            row = self.pending[key]
            if ('failed' in row or 'loaded' in row) and method in (
                    'Network.loadingFailed', 'Network.loadingFinished', 'Network.responseReceived'):
                raise cd.ProbeError('conflicting terminal events')
            if method == 'Network.responseReceived':
                data = event['response']
                if ('status' in row or data['url'] not in self.expected or
                        self.results.get(self.expected[data['url']][1]) is not row):
                    raise cd.ProbeError('unverified response')
                row.update(status=data['status'], security=data.get('securityState'),
                           tls=data.get('securityDetails', {}).get('protocol'),
                           from_cache=bool(data.get('fromDiskCache') or data.get('fromServiceWorker')
                                           or data.get('fromPrefetchCache')))
            elif method == 'Network.requestServedFromCache':
                row['cache_event'] = True
            elif method == 'Network.loadingFinished':
                row.update(loaded=True, bytes=event['encodedDataLength'])
            elif method == 'Network.loadingFailed':
                row.update(failed=event.get('errorText'), reason=event.get('blockedReason'))


def delivered(row):
    return (row.get('status') == 200 and row.get('security') == 'secure' and
            (row.get('tls') or '').startswith('TLS') and not row.get('from_cache') and
            not row.get('cache_event') and row.get('loaded') and row.get('bytes', 0) > 0
            and not row.get('failed'))


def blocked(row):
    # DevToolsURLLoaderInterceptor adds kInspector to BlockedByClient.
    # DNS, CORS, generic client failures and post-response errors do not count.
    return (row.get('failed') == 'net::ERR_BLOCKED_BY_CLIENT.Inspector' and
            row.get('reason') == 'inspector' and not row.get('cache_event') and
            not any(key in row for key in ('status', 'loaded', 'bytes')))


def click(serial, label='Request three resources'):
    hits = [node for node in ElementTree.fromstring(cd.ui_xml(serial)).iter()
            if node.get('text') == label and
            node.get('package') == cd.CHROME_PACKAGE and node.get('enabled') == 'true']
    if len(hits) != 1:
        raise cd.ProbeError('expected one enabled input button')
    x0, y0, x1, y1 = map(int, re.findall(r'\d+', hits[0].get('bounds')))
    cd.adb(serial, ['shell', 'input', 'tap', str(x0 + (x1 - x0) // 7), str((y0 + y1) // 2)])


def set_filter_enabled(serial, enabled, report, *, styles=None, companion=VM_ID):
    """Drive only the confirmed filter card on an isolated test profile."""
    import run_g7_interaction as interaction
    from run_package_ui import Trial
    settings = json.loads(cd.read_remote_text(serial, cd.ENGINE_PROFILE + '/Preferences'))
    rows = settings['extensions']['settings']
    if companion == UBOL_ID or (styles is not None and companion != VM_ID):
        raise cd.ProbeError('ambiguous comparison profile')
    expected = {companion, UBOL_ID}
    if styles is not None:
        from run_direct_dual import ORIGINALS
        for (_, version, key, digest), path in zip(ORIGINALS, styles, strict=True):
            row = rows.get(key, {})
            if (hashlib.sha256(path.read_bytes()).hexdigest() != digest or
                    row.get('manifest', {}).get('version') != version or row.get('disable_reasons')):
                raise cd.ProbeError('unexpected original style extension')
            expected.add(key)
    if set(rows) != expected:
        raise cd.ProbeError('unexpected test profile')
    version = rows[UBOL_ID]['manifest']['version']
    report['id'] = UBOL_ID
    trial = Trial(serial, report)
    trial.ax = True

    def switch(expected):
        def top(node):
            return interaction.bounds_rect(node['bounds'])[1]

        nodes = trial.nodes()
        # Refuse a missing or ambiguous card, including the global switches.
        [identity] = [n for n in nodes if UBOL_ID in n['text']]
        [other] = [n for n in nodes if companion in n['text']]
        buttons = [n for n in nodes if n['text'] in ('Remove', '移除')]
        if styles is None:
            # In a two-card profile either name may sort first. Require both
            # signed IDs and a distinct action row directly after each ID.
            first, second = sorted((identity, other), key=top)
            upper, lower = sorted(buttons, key=top)
            if not top(first) < top(upper) < top(second) < top(lower):
                raise cd.ProbeError('ambiguous action rows')
            remove = upper if first is identity else lower
        else:
            [remove] = [n for n in buttons if top(identity) < top(n) < top(other)]
        bottom = interaction.bounds_rect(remove['bounds'])[3]
        [control] = [n for n in nodes if n['class'].endswith('Switch') and
                     top(remove) <= top(n) < bottom]
        if control['checked'] != str(expected).lower():
            raise cd.ProbeError('unexpected switch state')
        return control

    original = interaction.secure_get(serial, 'enabled_accessibility_services')
    prior = interaction.secure_get(serial, 'accessibility_enabled')
    try:
        interaction.set_enabled_services(serial, original, (interaction.MENU_SERVICE_COMPONENT,))
        cold_start(serial)
        trial.persisted(version, not enabled)
        trial.open_manager()
        if styles is not None and not any(VM_ID in n['text'] for n in trial.nodes()):
            # Scroll from the confirmed filter identity, then resolve the
            # controls again. Never toggle a switch based on coordinates.
            identity = trial.find(lambda n: UBOL_ID in n['text'])
            x0, top, x1, _ = interaction.bounds_rect(identity['bounds'])
            x = str((x0 + x1) // 2)
            cd.adb(serial, ['shell', 'input', 'swipe', x, str(top), x, str(top // 2), '500'])
        trial.find(lambda n: companion in n['text'])
        interaction.activate_node(serial, switch(not enabled))
        trial.persisted(version, enabled)
        # The NativePage may still display its previous model after the
        # preference write. Wait for the checked state without tapping again.
        deadline = time.monotonic() + 8
        while True:
            try:
                switch(enabled)
                break
            except (ValueError, cd.ProbeError):
                if time.monotonic() >= deadline:
                    raise
                time.sleep(.25)
        report['checked'] = enabled
    finally:
        interaction.restore_setting(serial, 'enabled_accessibility_services', original)
        interaction.restore_setting(serial, 'accessibility_enabled', prior)


def visit(serial, report, *, resources=None, label='Request three resources'):
    token = secrets.token_hex(16)
    url = 'https://example.com/?chromorph-net=' + token
    results = report['requests'] = {}
    observer = Observer(url, results, resources(token) if resources else None)
    target = Target(serial, 'chrome_devtools_remote', observe_network=observer)
    try:
        cd.open_url(serial, url)
        target.connect(lambda u: u == url)
        target.call('Network.enable')
        target.call('Page.reload', ignoreCache=True)
        deadline = time.monotonic() + 20
        while time.monotonic() < deadline:
            time.sleep(.35)
            frame = target.call('Page.getFrameTree')['frameTree']['frame']
            response = target.responses.get(frame['loaderId'])
            if (response and response[:2] == (url, 'secure') and
                    (response[2] or '').startswith('TLS') and response[3] == 200 and
                    frame['url'] == url and frame.get('securityOrigin') == 'https://example.com' and
                    frame.get('secureContextType') == 'Secure' and not frame.get('unreachableUrl')
                    and target.evaluate("document.querySelectorAll('#phase9-request').length === 1")):
                break
        else:
            raise cd.ProbeError('no verified HTTPS test document or userscript input')
        report['page'] = dict(origin=frame['securityOrigin'], tls=response[2], status=response[3])
        observer.frame = frame
        click(serial, label)
        deadline = time.monotonic() + 35
        while time.monotonic() < deadline:
            time.sleep(.25)
            current = target.call('Page.getFrameTree')['frameTree']['frame']
            if frame['id'] != current['id'] or frame['loaderId'] != current['loaderId']:
                raise cd.ProbeError('navigation during request observation')
            if len(results) == len(observer.expected) and all(
                    'failed' in r or 'loaded' in r for r in results.values()):
                return
        raise cd.ProbeError('incomplete network observations')
    finally:
        try:
            if target.ws and target.evaluate('location.href') == url:
                with target.http.open(f'http://{target.host}/json/close/{target.target_id}', timeout=5):
                    pass
        finally:
            target.close()


def verify_inputs(serial, directory, state, report, *, styles=None):
    inputs = json.loads((cd.REPO_ROOT / 'artifacts/phase9-original-inputs.json').read_text())
    prefs = json.loads(cd.read_remote_text(serial, cd.ENGINE_PROFILE + '/Preferences'))
    settings = prefs['extensions']['settings']
    report['packages'] = []
    expected = {VM_ID} if state == 'absent' else {VM_ID, UBOL_ID}
    if styles is not None:
        from run_direct_dual import ORIGINALS
        for (_, version, key, digest), path in zip(ORIGINALS, styles, strict=True):
            row = settings.get(key, {})
            if (hashlib.sha256(path.read_bytes()).hexdigest() != digest or
                    row.get('manifest', {}).get('version') != version or row.get('disable_reasons')):
                raise cd.ProbeError('missing enabled signed style extension')
            expected.add(key)
            report['packages'].append(dict(id=key, version=version, sha256=digest, enabled=True))
    if set(settings) != expected:
        raise cd.ProbeError('unexpected extension set')
    for package in inputs['packages']:
        key = package['id']
        if key not in settings:
            continue
        raw = (directory / (key + '.crx')).read_bytes()
        row = settings[key]
        enabled = not row.get('disable_reasons')
        if (hashlib.sha256(raw).hexdigest() != package['sha256'] or
                row['manifest']['version'] != package['version'] or
                enabled != (key == VM_ID or state == 'enabled')):
            raise cd.ProbeError('package or state mismatch')
        report['packages'].append(dict(id=key, version=package['version'],
                                       sha256=package['sha256'], enabled=enabled))
    if {p['id'] for p in report['packages']} != set(settings):
        raise cd.ProbeError('missing signed package provenance')


def run(serial, directory, state, report, *, styles=None):
    verify_inputs(serial, directory, state, report, styles=styles)
    report['state'] = state
    script = Path(__file__).with_name('phase9-network-input.user.js')
    report['input_sha256'] = hashlib.sha256(script.read_bytes()).hexdigest()
    cold_start(serial)
    try:
        visit(serial, report)
    finally:
        pid = cd.adb(serial, ['shell', 'pidof', cd.CHROME_PACKAGE], check=False).stdout.strip()
        if pid.isdecimal():
            logs = cd.adb(serial, ['logcat', '-d', '--pid=' + pid, 'CEM:D', '*:S']).stdout
            # Diagnostics from this Chrome process. Only wire observations
            # below can qualify a request as delivered or blocked.
            report['host_decisions'] = re.findall(r'CEM fetch policy evaluated cancel=(true|false)', logs)
    rows = report['requests']
    if not delivered(rows[CONTROL]):
        raise cd.ProbeError('control did not load over HTTPS')
    candidate = rows[BEACON]
    if state == 'enabled':
        if not blocked(candidate):
            raise cd.ProbeError('unconfirmed block')
    elif not delivered(candidate):
        raise cd.ProbeError('missing successful baseline')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial')
    parser.add_argument('--crx-directory', type=Path, required=True)
    parser.add_argument('--stylus', type=Path)
    parser.add_argument('--dark-reader', type=Path)
    parser.add_argument('--state', choices=['absent', 'enabled', 'disabled'], required=True)
    parser.add_argument('--toggle', action='store_true',
                        help='Change to the requested state via the manager before the cold start')
    parser.add_argument('--out', type=Path, required=True)
    args = parser.parse_args()
    if bool(args.stylus) != bool(args.dark_reader):
        parser.error('supply both original style packages together')
    styles = (args.stylus, args.dark_reader) if args.stylus else None
    device = cd.device_serial(args.serial)
    result = dict(schema='chromorph.public-fetch/1', ok=False)
    try:
        cd.require_unlocked(device)
        result.update(identity(device))
        if args.toggle:
            if args.state == 'absent':
                raise cd.ProbeError('cannot toggle an absent extension')
            set_filter_enabled(device, args.state == 'enabled', result, styles=styles)
        run(device, args.crx_directory, args.state, result, styles=styles)
        result['ok'] = True
    except Exception as exc:
        result['error'] = type(exc).__name__
    finally:
        cd.sleep_screen(device)
        args.out.write_text(json.dumps(result, indent=2) + '\n', encoding='utf-8')
    raise SystemExit(0 if result['ok'] else 1)
