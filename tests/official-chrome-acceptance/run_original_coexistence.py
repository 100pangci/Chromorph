#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Bounded four-package test on a disposable copy of the 8.6 device profile.

Installs two pinned originals through Chrome and leaves them installed. The
retained profile must already contain the 7px test style. The AX input driver
must support chrome_nodes. A passing report covers coexistence, the two popup
surfaces and the two existing style effects only. No userscript or DNR claim.
"""
import argparse
import hashlib
import json
from pathlib import Path
import re
import secrets
import time
from urllib.parse import urlsplit
import zipfile

import cem_device as cd
from check_phase86_profile import BASELINE, compare
import run_crx_package as package
from run_direct_dual import ORIGINALS
from run_dual_https import PublicDualTrial
from run_package_ui import Trial, interaction
from run_script_phases import PhaseTrial, identity, site

INPUTS = cd.REPO_ROOT / 'artifacts/phase9-original-inputs.json'


def scheme_observation(value, extension_origin):
    """Validate native origin comparisons independently of the navigation outcome."""
    if (not isinstance(value, dict) or
            set(value) != {'https', 'chrome', 'unknown', 'extension', 'page_privileges'} or
            value['page_privileges'] is not False):
        raise cd.ProbeError('missing scheme evidence or privileged test page')
    for name, expected in (('https', 'https://example.com'), ('chrome', 'chrome://version'),
                           ('unknown', 'null'), ('extension', extension_origin)):
        row = value[name]
        if (not isinstance(row, dict) or
                set(row) != {'serialized', 'opaque', 'same_host', 'other_host'}):
            raise cd.ProbeError('missing origin comparison')
        # Two independent opaque origins can both serialize to "null".
        # Never infer same-origin access by comparing serialized strings.
        opaque = expected == 'null' or (name == 'extension' and row['serialized'] == 'null')
        if (row['serialized'] != ('null' if opaque else expected) or
                row['opaque'] is not opaque or row['same_host'] is not (not opaque) or
                row['other_host'] is not False):
            raise cd.ProbeError('inconsistent native origin comparison')
    return value


class RetainedPage(PublicDualTrial):
    def prepare(self):
        super().prepare()
        self.spacing = '7px'

    def check_owners(self, owners):
        # A registered content script may add a third or fourth world.
        # Keep both required style owners and reject all unrelated IDs.
        if not self.ids <= owners <= self.ids.union(self.report['additional_ids']):
            raise cd.ProbeError('missing style owner or unexpected extension identity')
        self.report.setdefault('observed_world_ids', []).append(sorted(owners))


class HostPopupTrial(PhaseTrial):
    """Check the normal Chrome scheme path in a dedicated WebContents.

    A navigable target is necessary but insufficient to host an extension
    view. No response override, extension code or fallback API is installed.
    """
    def _page_context(self, root):
        frame = self.frame()
        origin = 'http://' + urlsplit(self.base).netloc
        if (not root or not self.loader or frame.get('id') != root or frame.get('parentId') or
                frame.get('loaderId') != self.loader or frame.get('unreachableUrl') or
                frame.get('url') != self.base + 'popup-check' or frame.get('securityOrigin') != origin):
            raise cd.ProbeError('lost controlled main document')
        contexts = [ctx for ctx in self.target.contexts.values()
                    if ctx.get('auxData', {}).get('isDefault') is True
                    and ctx['auxData'].get('frameId') == root]
        if (len(contexts) != 1 or contexts[0].get('origin') != origin or
                not isinstance(contexts[0].get('uniqueId'), str) or not contexts[0]['uniqueId']):
            raise cd.ProbeError('unverified default context on controlled page')
        return contexts[0]['uniqueId']

    def _scheme_probe(self, root, url, origin, other_origin):
        context = self._page_context(root)
        # URL.origin serializes Blink SecurityOrigin. Origin.from compares
        # freshly parsed origins, including the opaque negative control.
        # No resource is requested and no object is added to the page.
        args = json.dumps([url, origin + '/', other_origin + '/'])
        expression = """((resource, root, other) => {
          function compare(first, same, different) {
            const parsed = Origin.from(first);
            return {serialized: new URL(first).origin, opaque: parsed.opaque,
                    same_host: parsed.isSameOrigin(Origin.from(same)),
                    other_host: parsed.isSameOrigin(Origin.from(different))};
          }
          const api = globalThis.chrome;
          return {
            https: compare('https://example.com/a', 'https://example.com/b', 'https://example.org/'),
            chrome: compare('chrome://version/', 'chrome://version/a', 'chrome://settings/'),
            unknown: compare('chromorph-unregistered://a/path', 'chromorph-unregistered://a/',
                             'chromorph-unregistered://b/'),
            extension: compare(resource, root, other),
            page_privileges: !!(api?.runtime?.id || api?.storage?.local || api?.scripting || api?.tabs)
          };
        })(...""" + args + ")"
        outcome = self.target.call('Runtime.evaluate', uniqueContextId=context, expression=expression,
                                   allowUnsafeEvalBlockedByCSP=False, returnByValue=True)
        if outcome.get('exceptionDetails') or self._page_context(root) != context:
            raise cd.ProbeError('native origin probe could not be verified')
        return scheme_observation(outcome.get('result', {}).get('value'), origin)

    def probe(self, path, package):
        if hashlib.sha256(path.read_bytes()).hexdigest() != package['sha256']:
            raise cd.ProbeError('input digest mismatch')
        with zipfile.ZipFile(path) as archive:
            manifest = json.loads(archive.read('manifest.json'))
            action = manifest.get('action', manifest.get('browser_action', {}))
            relative = action.get('default_popup', '').lstrip('/')
            if (manifest['version'] != package['version'] or
                    not re.fullmatch(r'[A-Za-z0-9_./-]+', relative) or '..' in relative or
                    relative not in archive.namelist()):
                raise cd.ProbeError('unconfirmed popup resource')
        extension = package['id']
        if not re.fullmatch(r'[a-p]{32}', extension):
            raise cd.ProbeError('invalid extension ID')
        verified = [r for r in json.loads(INPUTS.read_text(encoding='utf8'))['packages']
                    if r['signatures_verified'] is True and re.fullmatch(r'[a-p]{32}', r['id'])]
        others = sorted({r['id'] for r in verified if r['id'] != extension})
        if not others or not any(all(r[k] == package[k] for k in ('id', 'version', 'sha256'))
                                 for r in verified):
            raise cd.ProbeError('missing verified original or independent extension origin')
        origin = 'chrome-extension://' + extension
        url = origin + '/' + relative
        result = dict(path=relative, original_resource=True, host_equivalence_verified=False)
        with site(self.serial) as (self.base, dom, load, _, _):
            dom.set()
            load.set()
            self.target = None
            try:
                self.open_test('popup-check')
                target = self.target
                root = self.frame()['id']
                target.call('Runtime.enable')
                result['scheme_probe'] = self._scheme_probe(
                    root, url, origin, 'chrome-extension://' + others[0])
                response = target.call('Page.navigate', url=url)
                error = response.get('errorText')
                if error and re.fullmatch('net::ERR_[A-Z0-9_]+', error):
                    result['navigation_error'] = error
                deadline = time.monotonic() + 6
                while time.monotonic() < deadline:
                    frame = self.frame()
                    if frame['loaderId'] != self.loader or error:
                        break
                    time.sleep(.15)
                if root != frame['id']:
                    raise cd.ProbeError('lost primary frame')
                result.update(primary_frame_preserved=True,
                              committed_new_loader=frame['loaderId'] != self.loader,
                              requested_url=frame.get('url') == url,
                              unreachable=frame.get('unreachableUrl') == url,
                              extension_origin=frame.get('securityOrigin') == origin)
                if (error or not result['committed_new_loader'] or not result['requested_url'] or
                        not result['extension_origin'] or frame.get('unreachableUrl') or
                        response.get('loaderId') != frame['loaderId']):
                    result['outcome'] = 'no_verified_extension_document'
                    return result
                # Only observe after frame, loader, URL, origin and default
                # context match. Do not copy stored values into the report.
                worlds = [ctx for ctx in target.contexts.values() if ctx['origin'] == origin
                          and ctx['auxData'].get('isDefault') and ctx['auxData'].get('frameId') == root]
                if len(worlds) != 1:
                    result['outcome'] = 'no_verified_default_context'
                    return result
                observation = target.call('Runtime.evaluate',
                    uniqueContextId=worlds[0]['uniqueId'], awaitPromise=True,
                    allowUnsafeEvalBlockedByCSP=False, returnByValue=True,
                    expression="""(async () => {
                      const id = location.hostname, api = globalThis.chrome;
                      const identity = api?.runtime?.id === id;
                      const fields = {identity, messaging: typeof api?.runtime?.sendMessage === 'function',
                        storage: false, populated: !!document.body?.childElementCount};
                      if (identity && api.storage?.local) {
                        await api.storage.local.get([]);
                        fields.storage = true;
                      }
                      return fields;
                    })()""")
                fields = observation.get('result', {}).get('value')
                if (self.frame()['loaderId'] != frame['loaderId'] or not isinstance(fields, dict)
                        or set(fields) != {'identity', 'messaging', 'storage', 'populated'}
                        or not all(isinstance(x, bool) for x in fields.values())):
                    raise cd.ProbeError('inconclusive extension document')
                result.update(outcome='host_document_observed', observed=fields)
                return result
            finally:
                if self.target:
                    try:
                        # Close only the dedicated target opened above.
                        if self.target.ws:
                            with self.target.http.open(
                                    f'http://{self.target.host}/json/close/{self.target.target_id}',
                                    timeout=5):
                                pass
                    finally:
                        self.target.close()


def popup_events(serial):
    pid = cd.adb(serial, ['shell', 'pidof', cd.ENGINE_PACKAGE]).stdout.strip()
    if not pid.isdecimal():
        raise cd.ProbeError('no unique Runtime process')
    logs = cd.adb(serial, ['shell', 'logcat', '-d', '--pid=' + pid, '-v', 'epoch',
                           'chromium:I', '*:S']).stdout
    return pid, {line.split()[0] for line in logs.splitlines()
                 if 'Chromorph popup primary origin and renderer verified' in line}


class Coexistence(Trial):
    host_popup = False
    def __init__(self, serial, report, violentmonkey, ubol):
        super().__init__(serial, report)
        self.inputs = {'Violentmonkey': violentmonkey, 'uBlock Origin Lite': ubol}

    def prepare(self, directory):
        raw = cd.read_remote_text(self.serial, cd.ENGINE_PROFILE + '/Preferences')
        baseline = json.loads(BASELINE.read_text(encoding='utf8'))
        if not raw or not all(compare(json.loads(raw), baseline).values()):
            raise cd.ProbeError('requires a disposable matched Phase 8.6 profile')
        self.report['retained'] = [
            dict(name=n, version=v, id=i, sha256=h) for n, v, i, h in ORIGINALS]
        rows = json.loads(INPUTS.read_text(encoding='utf8'))['packages']
        self.added = self.report['installed_inputs'] = {}
        paths = {}
        for name, source in self.inputs.items():
            data = source.read_bytes()
            digest = hashlib.sha256(data).hexdigest()
            matches = [r for r in rows if r['signatures_verified'] and r['sha256'] == digest]
            if len(matches) != 1 or digest in (r['sha256'] for r in self.added.values()):
                raise cd.ProbeError('unrecognized or duplicate original package')
            self.added[name] = {k: matches[0][k] for k in ('id', 'version', 'sha256')}
            path = directory / ('Chromorph-' + secrets.token_hex(6) + '.crx')
            path.write_bytes(data)
            paths[name] = path
        return next(iter(self.added.values()))['id'], paths

    def exercise(self, paths):
        for name, row in self.added.items():
            self.report['id'] = row['id']
            self.choose(paths[name])
            self.confirm(('Install extension', '安装扩展程序'))
            self.persisted(row['version'], timeout=35)
            self.step(name + ' installed')
        self.check_installed()
        if self.host_popup:
            self.probe_host()

    def probe_host(self):
        probes = self.report['host_popup'] = {}
        for name, source in self.inputs.items():
            self.report['id'] = self.added[name]['id']
            self.persisted(self.added[name]['version'])
            probes[name] = HostPopupTrial(self.serial, {}).probe(source, self.added[name])
            self.step(name + ' host scheme observed')
        del self.report['id']

    def check_installed(self):
        cd.force_stop(self.serial, cd.CHROME_PACKAGE)
        cd.force_stop(self.serial, cd.ENGINE_PACKAGE)
        services = interaction.secure_get(self.serial, 'enabled_accessibility_services')
        enabled = interaction.secure_get(self.serial, 'accessibility_enabled')
        observations = self.report['public'] = dict(companion_ids=[ORIGINALS[1][2]])
        observations['additional_ids'] = [r['id'] for r in self.added.values()]
        page = RetainedPage(self.serial, ORIGINALS[0][2], observations)
        try:
            interaction.set_enabled_services(self.serial, services,
                                             (interaction.MENU_SERVICE_COMPONENT,))
            offset = len(interaction.log_text(self.serial))
            cd.start_chrome(self.serial)
            interaction.wait_log_after(self.serial, 'CEM engine session', offset, 30)
            for row in [*self.report['retained'], *self.added.values()]:
                self.report['id'] = row['id']
                self.persisted(row['version'])
            del self.report['id']
            self.step('four enabled preferences after cold start')
            page.open(self.serial)
            self.step('retained style and theme on public HTTPS')
            self.ax = True
            popups = self.report['popups'] = {}
            for name in self.added:
                labels = [name, '暴力猴'] if name == 'Violentmonkey' else [name]
                # Android can move pinned actions out of the visible toolbar.
                # Use the unique named row in the actual extension menu.
                self.menu()
                row = self.find(lambda n: n['text'] in labels and n['class'].endswith('TextView'))
                previous = package.popup_ids(self.serial)
                if self.host_popup:
                    owner, events = popup_events(self.serial)
                self.tap(row)
                popup, before, result = package.observe_action(self.serial, previous)
                popups[name] = result
                if self.host_popup:
                    current, loaded = popup_events(self.serial)
                    if current != owner or not loaded - events:
                        raise cd.ProbeError('missing fresh Runtime popup origin and renderer proof')
                    result['runtime_primary_verified'] = True
                self.step(name + ' actionable popup')
                cd.press_back(self.serial)
                interaction.wait_log_after(self.serial, 'CEM popup surface detached: ' + popup,
                                           0, 8)
            page.close_target()
            page.navigate()
            page.attach('after_popups')
            page.verify_worlds()
            if page.frame()['loaderId'] != page.loader:
                raise cd.ProbeError('document changed after popup checks')
            self.step('fresh HTTPS document after both popups')
        finally:
            try:
                if getattr(page, 'document', None):
                    page.close()
            finally:
                interaction.restore_setting(self.serial, 'enabled_accessibility_services', services)
                interaction.restore_setting(self.serial, 'accessibility_enabled', enabled)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--violentmonkey', type=Path, required=True)
    parser.add_argument('--ubol', type=Path, required=True)
    parser.add_argument('--out', type=Path, required=True)
    parser.add_argument('--host-popup', action='store_true',
                        help='Also check the real popup resource in a normal Chrome target.')
    args = parser.parse_args()
    serial = cd.device_serial(None)
    report = dict(schema='chromorph.original-coexistence/1', ok=False)
    try:
        cd.require_unlocked(serial)
        report.update(identity(serial))
        trial = Coexistence(serial, report, args.violentmonkey, args.ubol)
        trial.host_popup = args.host_popup
        trial.run()
        report['ok'] = True
    except Exception as exc:
        report['error'] = type(exc).__name__
        print('coexistence probe failed', type(exc).__name__)
    finally:
        cd.sleep_screen(serial)
        args.out.write_text(json.dumps(report, indent=2) + chr(10), encoding='utf8')
    return 0 if report['ok'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
