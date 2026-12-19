#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Unit tests for the acceptance observers, without a device or CRX signer."""
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent / 'official-chrome-acceptance'))
from cem_device import ProbeError
from run_script_phases import check_trace
from run_userscript_start import check
from run_frame_ports import checked_host, validate
from run_public_fetch import Observer, blocked, delivered


class TimingTests(unittest.TestCase):
    def test_current_host_not_just_version_name(self):
        installed = dict(chrome='1.2', abi='arm64-v8a',
                         chrome_apks={'base.apk': 'a' * 64, 'split.apk': 'b' * 64})
        session = dict(state='ACTIVE', session_id='current')
        host = dict(package='com.android.chrome', complete=True, version='1.2', version_code=12,
                    signer_sha256='d' * 64, native_build_id='99aa', resolver_version=3,
                    base_apk_sha256='A' * 64, split_apk_sha256={'split.apk': 'B' * 64},
                    process_abi='arm64-v8a')
        compat = dict(host=host, session=session)
        result = checked_host(compat, installed, 'current')
        self.assertEqual('99aa', result['native_build_id'])
        self.assertNotIn('session_id', result)
        for change in (dict(complete=False), dict(package='com.example'),
                       dict(process_abi='x86'), dict(version='1.3'), dict(signer_sha256=''),
                       dict(native_build_id=''), dict(base_apk_sha256='c' * 64),
                       dict(split_apk_sha256={}), dict(split_apk_sha256={'split.apk': 'e' * 64}),
                       dict(split_apk_sha256=installed['chrome_apks'])):
            with self.subTest(change=change), self.assertRaises(ProbeError):
                checked_host(dict(compat, host=dict(host, **change)), installed, 'current')
        with self.assertRaises(ProbeError):
            checked_host(compat, installed, 'old')
        with self.assertRaises(ProbeError):
            checked_host(dict(compat, session=dict(session, state='CLOSED')), installed, 'current')

    def test_request_evidence(self):
        page = 'https://example.com/?test'
        url = 'https://example.com/?request'
        start = dict(requestId='one', frameId='root', loaderId='load', documentURL=page,
                     request=dict(url=url, method='GET'), type='XHR', initiator=dict(type='script'))
        def observe():
            o = Observer(page, {}, {url: ('XHR', 'control')})
            o.frame = dict(id='root', loaderId='load')
            return o
        for change in (dict(type='Fetch'), dict(loaderId='other'), dict(documentURL=''),
                       dict(frameId='other'), dict(redirectResponse={}), dict(initiator=dict(type='parser'))):
            with self.subTest(change=change), self.assertRaises(ProbeError):
                observe()('Network.requestWillBeSent', dict(start, **change))
        observer = observe()
        observer('Network.requestWillBeSent', start)
        with self.assertRaises(ProbeError):
            observer('Network.requestWillBeSent', dict(start, requestId='two'))
        observer('Network.loadingFailed', dict(requestId='one', blockedReason='inspector',
                                              errorText='net::ERR_BLOCKED_BY_CLIENT.Inspector'))
        row = observer.results['control']
        self.assertTrue(blocked(row))
        self.assertFalse(blocked(dict(row, failed='net::ERR_FAILED')))
        self.assertFalse(blocked(dict(row, status=200)))
        with self.assertRaises(ProbeError):
            observer('Network.loadingFinished', dict(requestId='one', encodedDataLength=12))
        response = dict(url=url, status=200, securityState='secure', securityDetails=dict(protocol='TLS 1.3'))
        for cached in (False, True):
            observer = observe()
            observer('Network.requestWillBeSent', start)
            if cached:
                observer('Network.requestServedFromCache', dict(requestId='one'))
            observer('Network.responseReceived', dict(requestId='one', response=response))
            observer('Network.loadingFinished', dict(requestId='one', encodedDataLength=12))
            self.assertEqual(not cached, delivered(observer.results['control']))

    def test_child_clock_and_renderer(self):
        rows = [dict(frameId=i, documentId=str(i), process=2 if parent == 0 else 1,
                     parent=parent, order='first,dom,load,start,end,idle,',
                     first=2, dom=3, load=4, start=5, saw=False)
                for i, parent in enumerate((-1, 0, 0, 1, 2))]
        self.assertEqual(5, len(validate(rows, True)))
        with self.assertRaises(ProbeError):
            validate(rows, False)
        for change in (dict(documentId='0'), dict(process=2), dict(saw=True),
                       dict(start=1), dict(order=rows[-1]['order'] + 'start,')):
            with self.subTest(change=change), self.assertRaises(ProbeError):
                validate(rows[:-1] + [dict(rows[-1], **change)], True)

    def test_fixture(self):
        early = ['isolated-start', 'second-file', 'page-first']
        rest = ['dom', 'isolated-end', 'main-end', 'load', 'isolated-idle']
        row = dict(order=early + rest, pageSawStart=True, main=True, isolated=True,
                   leaked=False, clock=[1, 2, 3, 4])
        self.assertTrue(check_trace(row))
        self.assertFalse(check_trace(dict(row, clock=[2, 2, 3, 4])))
        self.assertFalse(check_trace(dict(row, order=['page-first'] + early[:2] + rest,
                                          pageSawStart=False, clock=[5, 2, 3, 4])))
        for change in (dict(pageSawStart=False), dict(order=early + rest + early),
                       dict(leaked=True), dict(clock=[4, 1, 2, 3]),
                       dict(clock=[float('nan'), 1, 2, 3])):
            with self.subTest(change=change), self.assertRaises(ProbeError):
                check_trace(dict(row, **change))

    def test_original_script(self):
        row = dict(start=1, page=2, dom=3, load=4, runs=1, state='loading',
                   root=True, saw=True, leaked=False)
        self.assertTrue(check(row))
        self.assertFalse(check(dict(row, start=2)))
        self.assertFalse(check(dict(row, root=False, saw=False)))
        self.assertFalse(check(dict(row, start=5, saw=False, state='complete')))
        for change in (dict(saw=False), dict(start=5), dict(leaked=True),
                       dict(root='false'), dict(runs=2), dict(load=2), dict(page=None)):
            with self.subTest(change=change), self.assertRaises(ProbeError):
                check(dict(row, **change))


if __name__ == '__main__':
    unittest.main()
