#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Install both original CRXs via Android UI, then edit and toggle them in production."""
import hashlib
import secrets
from pathlib import Path

import cem_device as cd
import run_crx_package as package
import run_g7_interaction as interaction
from run_dual_https import PublicDualTrial
from run_package_ui import Trial
from stylus_editor import EditorTrial
from stylus_production import ProductionTrial


# These are test inputs, not an installer allowlist. Authorize only the
# known test bytes for automated dialog confirmation on a clean test profile.
ORIGINALS = [
    ('Stylus', '2.4.18', 'clngdbkpkpeebahjckkjfobafhncgmne',
     'a41690b6c565e01bb2fa040c60d54cb576313fe9e459c4d38e41e74709ce8dea'),
    ('Dark Reader', '4.9.135', 'eimadpbcbfnmbkopoojfekhnkhdbieeh',
     '0b7857ae92fd3aeab4292bb755aa0f108de6b68bc12f18d0c87fe757cdd40a9d'),
]


class DirectTrial(Trial):
    page_type = PublicDualTrial

    def __init__(self, serial, report, stylus: Path, dark_reader: Path):
        super().__init__(serial, report)
        self.files = stylus, dark_reader

    def prepare(self, directory):
        paths = {}
        for (name, _, _, expected), source in zip(ORIGINALS, self.files):
            data = source.read_bytes()
            if hashlib.sha256(data).hexdigest() != expected:
                raise cd.ProbeError('unrecognized test package')
            paths[name] = directory / ('Chromorph-' + secrets.token_hex(4) + '.crx')
            paths[name].write_bytes(data)
        return ORIGINALS[0][2], paths

    def exercise(self, paths):
        for name, version, extension_id, _ in ORIGINALS:
            self.report['id'] = extension_id
            self.choose(paths[name])
            self.confirm(('Install extension', '安装扩展程序'))
            self.persisted(version)
            self.find(lambda n: n['content-desc'] == name and n['class'].endswith('ImageButton'))
            self.step(name + ' installed')
        del self.report['id']
        cd.force_stop(self.serial, cd.CHROME_PACKAGE)
        cd.force_stop(self.serial, cd.ENGINE_PACKAGE)
        services = interaction.secure_get(self.serial, 'enabled_accessibility_services')
        enabled = interaction.secure_get(self.serial, 'accessibility_enabled')
        try:
            interaction.set_enabled_services(self.serial, services, (interaction.MENU_SERVICE_COMPONENT,))
            self.check_public_page()
        finally:
            interaction.restore_setting(self.serial, 'enabled_accessibility_services', services)
            interaction.restore_setting(self.serial, 'accessibility_enabled', enabled)

    def check_public_page(self):
        observations = self.report['public'] = dict(companion_ids=[ORIGINALS[1][2]])
        page = self.page_type(self.serial, ORIGINALS[0][2], observations)
        editor = ProductionTrial(self.serial, ORIGINALS[0][2], {},
                                 production=None, acceptance=None)
        editor.report = self.report
        try:
            page.open(self.serial)
            editor.doc = page.document
            editor.prepare_input(self.serial)
            popup = page.open_action(self.serial, 'Stylus')[:2]

            def saved():
                page.spacing = '7px'
                if not page.sample('saved', True, 10):
                    raise cd.ProbeError('theme lost after editing')

            editor.edit(popup, True, initial_rule='h1 {letter-spacing: 7px !important}',
                        verify_saved=saved)
            self.step('style saved in original editor')
            page.switch_effects(self.serial, 'Stylus')
            self.step('independent live effects and reloads')
        finally:
            try:
                EditorTrial.close(editor)
            finally:
                page.close()
