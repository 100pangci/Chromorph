#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Drive an unmodified extension's popup and editor through browser input events."""
import argparse
from functools import partial
import json
import shlex
import sys
import time
from urllib.parse import parse_qs, urlsplit

import cem_device as cd
import run_crx_package as package
import run_g7_interaction as interaction
from secure_document import PublicDocument, Target
from stylus_https import toggle_style
from stylus_roundtrip import COLOR

SECOND = 'rgb(37, 153, 92)'


class Surface(Target):
    def __init__(self, serial):
        super().__init__(serial, 'chromorph_test_devtools_remote')

    def wait(self, expression, timeout=10):
        until = time.monotonic() + timeout
        while time.monotonic() < until:
            result = self.evaluate(expression)
            if result:
                return result
            time.sleep(.2)
        raise cd.ProbeError('condition not satisfied on original extension surface')

    def click(self, selector):
        query = json.dumps(selector)
        self.wait('!!document.querySelector(' + query + ')')
        root = self.call('DOM.getDocument', depth=0)['root']['nodeId']
        node = self.call('DOM.querySelector', nodeId=root, selector=selector)['nodeId']
        self.call('DOM.scrollIntoViewIfNeeded', nodeId=node)
        time.sleep(.25)
        if selector.endswith('.CodeMirror-lines'):
            # The sticky toolbar can occlude a line the browser considered visible.
            self.evaluate('document.querySelector(' + query + ').scrollIntoView({block:"center"})')
            time.sleep(.2)
        # Locate a rendered control. Never call a DOM click handler or set a field value.
        box = self.wait("""(() => {
            const el = document.querySelector(%s);
            if (!el || el.disabled) return null;
            const r = el.getBoundingClientRect();
            if (!r.width || !r.height) return null;
            const x = (r.left + Math.min(r.right, innerWidth)) / 2;
            const y = (r.top + Math.min(r.bottom, innerHeight)) / 2;
            if (!el.contains(document.elementFromPoint(x,y))) return null;
            return {x,y};
        })()""" % query, 5)
        for event in ('mousePressed', 'mouseReleased'):
            self.call('Input.dispatchMouseEvent', type=event, button='left', clickCount=1, **box)

    def select_all(self):
        for kind in ('rawKeyDown', 'keyUp'):
            self.call('Input.dispatchKeyEvent', type=kind, key='a', code='KeyA',
                      windowsVirtualKeyCode=65, modifiers=2,
                      commands=['selectAll'] if kind == 'rawKeyDown' else [])


class EditorTrial:
    public_https = True

    def __init__(self, serial, extension_id, report, *, android_ime=False):
        self.serial, self.report = serial, report
        self.origin = f'chrome-extension://{extension_id}/'
        self.doc = PublicDocument(serial, report)
        self.surface = None
        self.android_ime = android_ime
        self.original_ime = None

    def open(self, serial):
        self.doc.open()
        self.baseline = self.doc.sample('initial')
        self.prepare_input(serial)

    def prepare_input(self, serial):
        if self.android_ime:
            current = interaction.secure_get(serial, 'default_input_method')
            enabled = interaction.secure_get(serial, 'enabled_input_methods')
            if current in ('', 'null') or enabled in ('', 'null'):
                raise cd.ProbeError('cannot snapshot Android input methods')
            self.original_ime = current, enabled
            if interaction.set_ime(serial, interaction.IME_ID) != interaction.IME_ID:
                raise cd.ProbeError('cannot select the scripted IME')

    def connect(self, predicate):
        if self.surface:
            self.surface.close()
        self.surface = Surface(self.serial)
        self.surface.connect(predicate)
        return self.surface

    def open_editor(self, new):
        popup = self.connect(lambda url: url == self.origin + 'popup.html')
        if new:
            # Exercise the rejection paths before asking the real popup to open a tab.
            denied = popup.evaluate("""(async () => {
                const blocked = [];
                for (const options of [
                    {url:'https://example.org/'},
                    {url:'chrome-extension://' + 'a'.repeat(32) + '/other.html'},
                    {url:chrome.runtime.getURL('edit.html'), active:false}
                ]) {
                    try { await chrome.tabs.create(options); blocked.push(false); }
                    catch (e) { blocked.push(e.message); }
                }
                return blocked;
            })()""")
            if denied != ['The destination must belong to this extension.'] * 2 + [
                    'Only a foreground extension document is supported.']:
                raise cd.ProbeError('unexpected tabs.create rejection behavior')
            self.report['denied_destinations'] = ['https', 'other_extension', 'background']
        selector = ('a.write-style-link[href*="url-prefix"]' if new else
                    '#installed a.style-edit-link')
        offset = len(interaction.log_text(self.serial))
        print('opening editor', new, flush=True)
        popup.click(selector)
        print('link clicked', flush=True)
        interaction.wait_log_after(self.serial, 'CEM extensions page opened:', offset, 14)
        def expected(url):
            if url.split('?')[0] != self.origin + 'edit.html':
                return False
            params = parse_qs(urlsplit(url).query)
            return (params.get('url-prefix') == [self.doc.url] if new else
                    len(params.get('id', [])) == 1 and params['id'][0].isdecimal())
        editor = self.connect(expected)
        print('editor target confirmed', flush=True)
        editor.wait('!!document.querySelector("#name") && !!document.querySelector(".CodeMirror")')
        editor.wait("""(async () => {
            const tab = await chrome.tabs.getCurrent();
            const [active] = await chrome.tabs.query({active:true,currentWindow:true});
            return tab?.active && !tab.incognito && tab.url === location.href &&
                   tab.id >= 0 && tab.id === active?.id && tab.windowId === active.windowId;
        })()""")
        if self.doc.target.evaluate('document.visibilityState') != 'hidden':
            raise cd.ProbeError('original document was not hidden by the editor tab')
        self.report['confirmed_editor_tabs'] = self.report.get('confirmed_editor_tabs', 0) + 1
        return editor

    def enter(self, editor, selector, text):
        before = len(interaction.log_text(self.serial))
        editor.click(selector)
        if self.android_ime:
            log = interaction.wait_log_after(self.serial, 'CEMIME startInput ', before, 6)
            binding = [line for line in log.splitlines() if 'CEMIME startInput ' in line][-1]
            if 'pkg=com.android.chrome ' not in binding:
                raise cd.ProbeError('input connection does not belong to Chrome')
        editor.select_all()
        if self.android_ime:
            result = interaction.ime_exec(self.serial, 'commit', text=shlex.quote(text))
            if 'ok=true' not in result:
                raise cd.ProbeError('Android IME commitText failed')
            self.report['ime_commits'] = self.report.get('ime_commits', 0) + 1
        else:
            editor.call('Input.insertText', text=text)

    def fill(self, editor, color, name):
        self.enter(editor, '#name', name)
        editor.wait('document.querySelector("#name").value === ' + json.dumps(name))
        print('name entered', flush=True)
        self.enter(editor, '#sections .CodeMirror-lines',
                   'body { background-color: ' + color + ' !important; }')
        editor.wait('document.querySelector("#sections .CodeMirror-code").textContent.includes(' +
                    json.dumps(color) + ')')
        print('CSS entered', flush=True)
        editor.click('#save-button')
        print('save clicked', flush=True)

    def back(self):
        if self.surface:
            self.surface.close()
            self.surface = None
        cd.press_back(self.serial)
        deadline = time.monotonic() + 8
        while time.monotonic() < deadline:
            if self.doc.target.evaluate("document.visibilityState === 'visible' && document.hasFocus()"):
                frame = self.doc.target.call('Page.getFrameTree')['frameTree']['frame']
                if frame['loaderId'] != self.doc.loader or frame['url'] != self.doc.url:
                    raise cd.ProbeError('back navigated to a different document')
                self.report['back_to_original'] = self.report.get('back_to_original', 0) + 1
                return
            time.sleep(.2)
        raise cd.ProbeError('system back did not restore the original page')

    def exercise(self, serial, page, before, title):
        editor = self.open_editor(True)
        self.fill(editor, COLOR, "HTTPS editor trial")
        self.doc.sample('editor_save', COLOR)
        self.back()
        package.open_action(serial, title)
        editor = self.open_editor(False)
        editor.wait('document.querySelector("#name").value === "HTTPS editor trial"')
        self.fill(editor, SECOND, "HTTPS edited")
        self.doc.sample('editor_update', SECOND)
        self.back()
        page, before, self.report['popup'] = package.open_action(serial, title)
        toggle_style(serial, page, before,
                     lambda on: self.doc.sample('enabled' if on else 'disabled',
                                                SECOND if on else self.baseline))
        popup = self.connect(lambda url: url == self.origin + 'popup.html')
        popup.click('#installed .menu-button')
        popup.click('#menu [data-cmd="delete"]')
        popup.click('#menu.delete [data-cmd="delete"]')
        self.doc.sample('editor_deleted', self.baseline)
        popup.wait('!document.querySelector("#installed .style-edit-link")')
        self.report['deleted_by_popup'] = True
        self.report['saved_and_edited'] = True

    def close(self):
        try:
            if self.surface:
                self.surface.close()
            self.doc.close()
        finally:
            if self.original_ime:
                current, enabled = self.original_ime
                cd.adb(self.serial, ['shell', 'ime', 'set', current], check=False)
                if interaction.IME_ID not in {v.split(';')[0] for v in enabled.split(':')}:
                    cd.adb(self.serial, ['shell', 'ime', 'disable', interaction.IME_ID], check=False)
                for key, value in [('enabled_input_methods', enabled), ('default_input_method', current)]:
                    if interaction.secure_get(self.serial, key) != value:
                        interaction.restore_setting(self.serial, key, value)
                    if interaction.secure_get(self.serial, key) != value:
                        raise cd.ProbeError('failed to restore input methods')
                self.report['ime_restored'] = True


def main():
    parser = argparse.ArgumentParser(add_help=False)
    parser.add_argument('--android-ime', action='store_true')
    args, remaining = parser.parse_known_args()
    sys.argv[1:] = remaining
    return package.main(partial(EditorTrial, android_ime=args.android_ime))


if __name__ == '__main__':
    raise SystemExit(main())
