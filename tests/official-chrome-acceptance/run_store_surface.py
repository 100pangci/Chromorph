#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Observe the public store's page bindings without invoking any store API.

Use a production pair and an empty temporary extension profile. Do not sign in,
click a store button, request a CRX or read account/page content.
"""
import argparse
import json
from pathlib import Path
import secrets
import time

import cem_device as cd
from run_script_phases import identity
from run_userscript_gm import cold_start
from secure_document import Target

ORIGIN = 'https://chromewebstore.google.com'
PAGE = ORIGIN + '/category/extensions'
OBSERVE = """(() => ({
    ready: document.readyState === 'complete' && isSecureContext && document.contentType === 'text/html',
    install: typeof globalThis.chrome?.webstorePrivate?.beginInstallWithManifest3,
    complete: typeof globalThis.chrome?.webstorePrivate?.completeInstall,
    status: typeof globalThis.chrome?.webstorePrivate?.getExtensionStatus
}))()"""


def observe(serial, report):
    cold_start(serial)
    prefs = json.loads(cd.read_remote_text(serial, cd.ENGINE_PROFILE + '/Preferences'))
    if prefs['extensions'].get('settings', {}):
        raise cd.ProbeError('requires an empty disposable profile')
    url = PAGE + '?chromorph-check=' + secrets.token_hex(12)
    report['page'] = PAGE
    target = Target(serial, 'chrome_devtools_remote')
    try:
        cd.open_url(serial, url)
        target.connect(lambda u: u == url)
        target.call('Network.enable')
        target.call('Page.reload', ignoreCache=True)
        deadline = time.monotonic() + 30
        while time.monotonic() < deadline:
            time.sleep(.35)
            frame = target.call('Page.getFrameTree')['frameTree']['frame']
            res = target.responses.get(frame['loaderId'])
            if not res:
                continue
            if (frame['url'] != url or frame.get('securityOrigin') != ORIGIN or
                    frame.get('unreachableUrl') or res[:2] != (url, 'secure') or
                    not (res[2] or '').startswith('TLS') or res[3] != 200):
                raise cd.ProbeError('unverified store document')
            result = target.evaluate(OBSERVE)
            current = target.call('Page.getFrameTree')['frameTree']['frame']
            if any(frame[k] != current[k] for k in ('id', 'loaderId', 'url', 'securityOrigin')):
                raise cd.ProbeError('store document changed')
            if result['ready']:
                report.update(protocol=res[2], status=res[3], bindings=result)
                return
        raise cd.ProbeError('no complete secure store page')
    finally:
        try:
            if target.ws and target.evaluate('location.href') == url:
                with target.http.open(f'http://{target.host}/json/close/{target.target_id}', timeout=5):
                    pass
        finally:
            target.close()


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial')
    parser.add_argument('--out', type=Path, required=True)
    args = parser.parse_args()
    device = cd.device_serial(args.serial)
    result = dict(schema='chromorph.store-surface/1', ok=False)
    try:
        cd.require_unlocked(device)
        result.update(identity(device))
        observe(device, result)
        result['ok'] = True
    except Exception as exc:
        result['error'] = type(exc).__name__
    finally:
        cd.sleep_screen(device)
        args.out.write_text(json.dumps(result, indent=2) + '\n', encoding='utf8')
    raise SystemExit(0 if result['ok'] else 1)
