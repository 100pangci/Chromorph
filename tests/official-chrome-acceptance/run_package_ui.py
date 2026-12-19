#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Drive the Chrome extension menu, Android DocumentsUI and upstream manager."""
import argparse
import hashlib
import json
from pathlib import Path
import secrets
import sys
import tempfile
import time

import cem_device as cd
import run_g7_navigation as nav
import run_g7_interaction as interaction

def fixture_crx():
    """Load the signing dependency only when generating a disposable fixture."""
    sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'fixtures' / 'crx'))
    try:
        import build_crx3
        return build_crx3
    finally:
        sys.path.pop(0)


def packages(directory):
    crx = fixture_crx()
    key = crx.rsa.generate_private_key(public_exponent=65537, key_size=2048)
    spki = key.public_key().public_bytes(crx.serialization.Encoding.DER,
                                        crx.serialization.PublicFormat.SubjectPublicKeyInfo)
    raw, extension_id = crx.extension_id_from_spki(spki)
    signed = crx.field_bytes(crx.FIELD_CRX_ID, raw)
    src = directory / 'source'
    src.mkdir()
    prefix = 'Chromorph-' + secrets.token_hex(4)
    files = {}
    for version in ('1.0', '2.0'):
        manifest = dict(manifest_version=3, name='Package lifecycle check', version=version,
                        permissions=['tabs', 'storage'])
        if version == '2.0':
            manifest['host_permissions'] = ['https://example.com/*']
        (src / 'manifest.json').write_text(json.dumps(manifest), 'utf8')
        archive, _ = crx.pack_source(src)
        signature = key.sign(crx.signature_input(signed, archive),
                             crx.padding.PKCS1v15(), crx.hashes.SHA256())
        package = crx.build_crx(spki, signature, signed, archive)
        crx.verify_crx(package, extension_id)
        files[version] = directory / (prefix + '-' + version + '.crx')
        files[version].write_bytes(package)
    return extension_id, files


class Trial:
    def __init__(self, serial, report):
        self.serial = serial
        self.report = report
        self.steps = report['steps'] = []

    def step(self, label):
        print(label, flush=True)
        self.steps.append(label)

    def nodes(self):
        if getattr(self, 'ax', False):
            return cd._nodes(interaction.chrome_nodes(self.serial))
        xml = cd.adb(self.serial, ['exec-out', 'uiautomator', 'dump', '/dev/tty'],
                     check=False, timeout=16).stdout
        return cd._nodes(xml)

    def find(self, match, timeout=12):
        end = time.monotonic() + timeout
        while time.monotonic() < end:
            nodes = self.nodes()
            matches = [node for node in nodes if match(node)]
            if len(matches) == 1:
                return matches[0]
            time.sleep(.2)
        print('matches', len(matches), 'nodes', len(nodes), flush=True)
        raise cd.ProbeError('missing or ambiguous control after ' + str(self.steps[-1:]))

    def tap(self, node):
        if not cd._tap_bounds(self.serial, node['bounds']):
            raise cd.ProbeError('could not tap control')
        time.sleep(.4)

    def text(self, *labels):
        return self.find(lambda n: n['text'] in labels)

    def menu(self):
        entry = self.find(lambda n: n['content-desc'] in nav.ENTRY_LABEL and
                          n['class'].endswith('ImageButton'), 18)
        self.tap(entry)
        self.step('toolbar')

    def choose(self, path):
        self.menu()
        self.tap(self.text('安装或更新 CRX 扩展程序', 'Install or update from CRX'))
        self.step('menu')
        self.tap(self.find(lambda n: n['text'] == path.name and
                           'documentsui' in interaction.resumed_package(self.serial)))
        self.step('picker')

    def confirm(self, title, accept=True):
        # Use the platform hierarchy for the system dialog. Android can
        # omit tapjacking-protected buttons from a service's node list.
        previous = getattr(self, 'ax', False)
        self.ax = False
        try:
            self.dialog(title, accept)
        finally:
            self.ax = previous
            if previous:
                end = time.monotonic() + 6
                while time.monotonic() < end:
                    try:
                        if self.nodes():
                            break
                    except cd.ProbeError:
                        pass
                    time.sleep(.2)

    def dialog(self, title, accept):
        self.text(*title)
        self.step('prompt')
        nodes = self.nodes()
        if title[0] in ('Install extension', 'Accept new permissions and enable'):
            if not any(n['resource-id'].endswith('permission_item_text') and n['text']
                       for n in nodes):
                raise cd.ProbeError('missing upstream permission warning')
            self.step('permission warning')
        if not any(self.report['id'] in n['text'] for n in nodes):
            raise cd.ProbeError('prompt is missing the signed package identity')
        self.step('confirmed identity')
        button = 'android:id/button1' if accept else 'android:id/button2'
        targets = [n for n in nodes if n['resource-id'] == button]
        if len(targets) != 1:
            raise cd.ProbeError('missing or ambiguous Android dialog button')
        self.tap(targets[0])
        self.step('approved' if accept else 'cancelled')

    def persisted(self, version, enabled=True, timeout=16):
        path = ('/data/user/0/' + cd.ENGINE_PACKAGE +
                '/app_chromorph_extension_runtime/extension_profile/Preferences')
        end = time.monotonic() + timeout
        while time.monotonic() < end:
            content = cd.su(self.serial, 'cat ' + path, check=False).stdout
            if content:
                installed = json.loads(content).get('extensions', {}).get('settings', {})
                row = installed.get(self.report['id'])
                if version is None and not row:
                    self.step('absent')
                    return
                if row and row.get('manifest', {}).get('version') == version and (
                        row.get('disable_reasons', []) == []) == enabled:
                    self.step('persisted ' + str(version) + (' enabled' if enabled else ' disabled'))
                    return
            time.sleep(.25)
        raise cd.ProbeError('unexpected signed package preferences')

    def exercise(self, paths):
        self.choose(paths['1.0'])
        self.confirm(('Install extension', '安装扩展程序'))
        self.persisted('1.0')
        self.find(lambda n: n['content-desc'] == 'Package lifecycle check' and
                  n['class'].endswith('ImageButton'))
        self.choose(paths['2.0'])
        self.confirm(('Update installed extension', '更新已安装的扩展程序'))
        self.confirm(('Accept new permissions and enable', '接受新权限并启用'), False)
        self.persisted('2.0', False)
        cd.force_stop(self.serial, cd.CHROME_PACKAGE)
        cd.force_stop(self.serial, cd.ENGINE_PACKAGE)
        services = interaction.secure_get(self.serial, 'enabled_accessibility_services')
        enabled = interaction.secure_get(self.serial, 'accessibility_enabled')
        try:
            interaction.set_enabled_services(self.serial, services, (interaction.MENU_SERVICE_COMPONENT,))
            offset = len(interaction.log_text(self.serial))
            cd.start_chrome(self.serial)
            interaction.wait_log_after(self.serial, 'CEM engine session', offset, 30)
            self.step('cold start')
            self.persisted('2.0', False)
            self.ax = True
            self.open_manager()
            self.manager_actions()
        finally:
            interaction.restore_setting(self.serial, 'enabled_accessibility_services', services)
            interaction.restore_setting(self.serial, 'accessibility_enabled', enabled)

    def open_manager(self):
        # A retained extension document or a details subpage also has the
        # NativePage label. Require the signed identity and list action.
        nodes = self.nodes()
        if not (any(n['content-desc'] == nav.PAGE_LABEL for n in nodes)
                and any(self.report['id'] in n['text'] for n in nodes)
                and any(n['text'] in ('Remove', '移除') for n in nodes)):
            self.menu()
            self.tap(self.text(*nav.MANAGE_ROW))
        self.find(lambda n: n['content-desc'] == nav.PAGE_LABEL)
        self.find(lambda n: self.report['id'] in n['text'])
        self.step('management')

    def row(self, enabled, version='2.0'):
        end = time.monotonic() + 12
        while time.monotonic() < end:
            nodes = self.nodes()
            identity = [n for n in nodes if self.report['id'] in n['text']]
            buttons = [n for n in nodes if n['class'].endswith('Button') and
                       n['text'] in ('移除', 'Remove')]
            if len(identity) == len(buttons) == 1 and any(
                    n['text'] == version for n in nodes):
                _, top, _, bottom = interaction.bounds_rect(buttons[0]['bounds'])
                switches = [n for n in nodes if n['class'].endswith('Switch') and
                            top <= interaction.bounds_rect(n['bounds'])[1] < bottom]
                if len(switches) == 1 and switches[0]['checked'] == str(enabled).lower():
                    return buttons[0], switches[0]
            time.sleep(.2)
        raise cd.ProbeError('missing or ambiguous versioned extension row')

    def manager_actions(self):
        _, control = self.row(False)
        interaction.activate_node(self.serial, control)
        self.confirm(('Accept new permissions and enable', '接受新权限并启用'))
        self.persisted('2.0')
        self.step('increase approved from manager')
        for enabled in (False, True):
            _, control = self.row(not enabled)
            interaction.activate_node(self.serial, control)
            self.persisted('2.0', enabled)
            self.row(enabled)
            self.step('enabled' if enabled else 'disabled')
        for accept in (False, True):
            remove, _ = self.row(True)
            interaction.activate_node(self.serial, remove)
            self.confirm(('Remove extension', '移除扩展程序'), accept)
            if not accept:
                self.persisted('2.0')
                self.row(True)
                self.step('removal cancelled')
        self.persisted(None)
        end = time.monotonic() + 12
        while time.monotonic() < end:
            nodes = self.nodes()
            if (any(n['content-desc'] == nav.PAGE_LABEL for n in nodes) and
                    any(n['text'] in ('开发者模式', 'Developer mode') for n in nodes) and
                    not any(self.report['id'] in n['text'] or
                            'Package lifecycle check' in (n['text'], n['content-desc'])
                            for n in nodes)):
                self.step('removed from manager and toolbar')
                return
            time.sleep(.2)
        raise cd.ProbeError('removed extension still visible')

    def prepare(self, directory):
        return packages(directory)

    def run(self):
        with tempfile.TemporaryDirectory() as tmp:
            extension_id, paths = self.prepare(Path(tmp))
            self.report['id'] = extension_id
            self.report['signed_packages'] = {v: hashlib.sha256(f.read_bytes()).hexdigest()
                                              for v, f in paths.items()}
            created = []
            try:
                for path in paths.values():
                    dest = '/sdcard/Download/' + path.name
                    cd.adb(self.serial, ['shell', 'test', '!', '-e', dest], check=True)
                    cd.adb(self.serial, ['push', str(path), dest], check=True)
                    created.append(dest)
                    cd.adb(self.serial, ['shell', 'am', 'broadcast', '-a',
                            'android.intent.action.MEDIA_SCANNER_SCAN_FILE',
                            '-d', 'file://' + dest], check=False)
                cd.start_chrome(self.serial)
                interaction.wait_log(self.serial, 'CEM engine session', 30)
                self.step('connected')
                self.exercise(paths)
            finally:
                for dest in created:
                    cd.adb(self.serial, ['shell', 'rm', '-f', dest], check=True)


class RejectionTrial(Trial):
    def prepare(self, directory):
        crx = fixture_crx()
        extension_id, paths = packages(directory)
        public_key, signature, signed, archive = crx.parse_crx(paths['1.0'].read_bytes())
        bad = signature[:-1] + bytes([signature[-1] ^ 1])
        paths['tampered'] = directory / ('Chromorph-' + secrets.token_hex(4) + '.crx')
        paths['tampered'].write_bytes(crx.build_crx(public_key, bad, signed, archive))
        return extension_id, paths

    def decisions(self):
        return {line for line in interaction.log_text(self.serial).splitlines()
                if 'CRX3 install result:' in line and self.report['id'] in line}

    def rejected(self, start, detail):
        # logcat is a ring. Identify a fresh result for this signed ID.
        end = time.monotonic() + 20
        while time.monotonic() < end:
            fresh = self.decisions() - start
            if fresh:
                break
            time.sleep(.25)
        if len(fresh) != 1:
            raise cd.ProbeError('missing or ambiguous installer decision')
        result = fresh.pop()
        if 'ok=false' not in result or detail not in result:
            raise cd.ProbeError('unexpected installer decision')
        self.step('rejected ' + detail)

    def exercise(self, paths):
        start = self.decisions()
        self.choose(paths['tampered'])
        self.rejected(start, 'sandbox_failure_detail=')
        self.persisted(None)
        start = self.decisions()
        self.choose(paths['1.0'])
        self.confirm(('Install extension', '安装扩展程序'), False)
        self.rejected(start, 'error_detail=22')
        self.persisted(None)
        self.choose(paths['2.0'])
        self.confirm(('Install extension', '安装扩展程序'))
        self.persisted('2.0')
        self.find(lambda n: n['content-desc'] == 'Package lifecycle check' and
                  n['class'].endswith('ImageButton'))
        start = self.decisions()
        self.choose(paths['1.0'])
        self.confirm(('Update installed extension', '更新已安装的扩展程序'))
        self.rejected(start, 'error_detail=19')
        self.persisted('2.0')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial')
    parser.add_argument('--json', type=Path, required=True)
    scenarios = parser.add_mutually_exclusive_group()
    scenarios.add_argument('--originals', nargs=2, type=Path, metavar=('STYLUS', 'DARK_READER'))
    scenarios.add_argument('--rejections', action='store_true')
    args = parser.parse_args()
    serial = cd.device_serial(args.serial)
    report = {'ok': False}
    try:
        cd.require_unlocked(serial)
        if args.originals:
            from run_direct_dual import DirectTrial
            DirectTrial(serial, report, *args.originals).run()
        elif args.rejections:
            RejectionTrial(serial, report).run()
        else:
            Trial(serial, report).run()
        report['ok'] = True
    finally:
        cd.sleep_screen(serial)
        args.json.parent.mkdir(parents=True, exist_ok=True)
        args.json.write_text(json.dumps(report, indent=2) + '\n', 'utf8')


if __name__ == '__main__':
    main()
