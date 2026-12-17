#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Check distinct, concurrent signed extensions on a controlled regular document."""
import json
import time

import cem_device as cd
import stylus_roundtrip
from secure_document import Target


class IsolationTrial(stylus_roundtrip.StyleTrial):
    def open(self, serial):
        self.pair = set(self.report.get('companion_ids', []))
        if len(self.pair) != 2 or self.extension_id in self.pair:
            raise cd.ProbeError('three distinct signed identities required')
        self.path = '/worlds' + self.path
        self.body = self.body.replace(b'<script>', b'<script>window.__worldOwner="page";', 1)
        self.documents = []
        self.worker_tabs = {}
        self.previous_worlds = set()
        self.live_document = False
        self.report['worlds'] = []
        super().open(serial)

    def navigate(self, reload=False):
        super().navigate(reload)
        self.live_document = True
        target = Target(self.serial, 'chrome_devtools_remote')
        try:
            target.connect(lambda url: url == self.url)
            self.check_document(target, reload)
        finally:
            target.close()

    def close_document(self):
        if not self.live_document:
            return
        self.live_document = False
        target = Target(self.serial, 'chrome_devtools_remote')
        try:
            # Only our random test path and its negative control may be closed.
            paths = {self.url, self.url + '/outside'}
            target.connect(lambda url: url in paths)
            if target.evaluate('location.href') not in paths:
                raise cd.ProbeError('test document changed before closing')
            with target.http.open(f'http://{target.host}/json/close/{target.target_id}', timeout=4):
                pass
        finally:
            target.close()

    def switch(self, apk):
        self.close_document()
        super().switch(apk)

    def close(self):
        try:
            self.close_document()
        finally:
            super().close()

    def check_workers(self, reload):
        # Only acceptance exposes worker debugging. Match the worker to its
        # signed package, then use the worker's own real tabs API.
        rejected = 0
        for extension in sorted(self.pair):
            worker = Target(self.serial, 'chromorph_test_devtools_remote')
            try:
                worker.connect(lambda url: url == f'chrome-extension://{extension}/worker.js',
                               kind='service_worker')
                actual, tab, match = worker.evaluate("""(async () => {
                    const [tab] = await chrome.tabs.query({active:true,currentWindow:true});
                    return [chrome.runtime.id, tab?.id, tab?.url === %s];
                })()""" % json.dumps(self.url))
                if actual != extension or type(tab) is not int or tab < 0 or not match:
                    raise cd.ProbeError('cannot identify active tab from signed worker')
                if reload:
                    if tab != self.worker_tabs.get(extension) or not self.documents:
                        raise cd.ProbeError('reload did not preserve tab identity')
                    result = worker.evaluate("""(async () => {
                        try {
                            await chrome.tabs.sendMessage(%s, {probe:'previous'},
                                                          {documentId:%s});
                            return 'delivered';
                        } catch (e) { return e.message; }
                    })()""" % (tab, json.dumps(self.documents[-1])))
                    if result != 'Could not establish connection. Receiving end does not exist.':
                        raise cd.ProbeError('unexpected previous-document result: ' + str(result)[:96])
                    rejected += 1
                self.worker_tabs[extension] = tab
            finally:
                worker.close()
        if len(set(self.worker_tabs.values())) != 1:
            raise cd.ProbeError('workers observed different active tabs')
        return rejected

    def check_document(self, target, reload):
        target.call('Runtime.enable')
        frame = target.call('Page.getFrameTree')['frameTree']['frame']
        deadline = time.monotonic() + 16
        replies = []
        while time.monotonic() < deadline:
            replies = target.evaluate("""Array.from(document.querySelectorAll('output[data-roundtrip]'),
                node => JSON.parse(node.dataset.roundtrip))""")
            if len(replies) >= 2:
                break
            time.sleep(.2)
        if len(replies) != 2 or {r['id'] for r in replies} != self.pair:
            raise cd.ProbeError(f'expected two independent workers, got {len(replies)}')
        for reply in replies:
            missing = [key for key in ('isolated', 'direct', 'reverse', 'stream', 'unmixed')
                       if reply.get(key) is not True]
            if missing:
                raise cd.ProbeError('failed world checks: ' + ','.join(missing))
        documents = {r.get('documentId') for r in replies}
        if len(documents) != 1 or not all(documents) or documents.intersection(self.documents):
            raise cd.ProbeError('invalid document identity')
        if not self.production:
            rejected = self.check_workers(reload)
            if reload:
                self.report['previous_document_rejections'] = rejected
        self.documents.append(documents.pop())
        if not target.evaluate("""window.__worldOwner === 'page' &&
                !window.chrome?.runtime?.id && !window.API && !window['apply.js']"""):
            raise cd.ProbeError('main-world contamination')
        worlds = {}
        empty = 0
        for context in list(target.contexts.values()):
            aux = context.get('auxData', {})
            if (aux.get('type') != 'isolated' or aux.get('frameId') != frame['id'] or
                    not context['name'].startswith('Chromorph-')):
                continue
            uid = context['uniqueId']
            result = target.call('Runtime.evaluate', uniqueContextId=uid, returnByValue=True,
                                 expression="""[globalThis.chrome?.runtime?.id || null,
                                   globalThis.__worldOwner || null,
                                   !!(globalThis.chrome?.runtime || globalThis.API ||
                                      globalThis['apply.js'])]""")
            if 'exceptionDetails' in result or 'value' not in result['result']:
                raise cd.ProbeError('unable to verify a named execution context')
            extension, owner, bound = result['result']['value']
            # Blink can recreate empty named contexts after a reload. None
            # may retain a runtime, an extension global or a world sentinel.
            if extension is None and owner is None and not bound:
                empty += 1
                continue
            if extension in worlds or owner != (extension if extension in self.pair else None):
                raise cd.ProbeError('wrong owner of shared JS variable')
            worlds[extension] = uid
        current = set(worlds.values())
        if (set(worlds) != self.pair | {self.extension_id} or len(current) != 3 or
                self.previous_worlds.intersection(current)):
            raise cd.ProbeError('extension contexts missing or reused')
        self.previous_worlds.update(current)
        if frame['loaderId'] != target.call('Page.getFrameTree')['frameTree']['frame']['loaderId']:
            raise cd.ProbeError('test page navigated during observation')
        self.report['worlds'].append(dict(reload=reload, distinct_contexts=len(current),
            empty_named_contexts=empty, page_sentinel_preserved=True, distinct_globals=True,
            one_shared_document=True,
            send_message_echos=2, tab_replies_by_document=2, port_echos=6))
        print('verified independent contexts and worker replies', len(current), flush=True)


if __name__ == '__main__':
    raise SystemExit(stylus_roundtrip.main(IsolationTrial))
