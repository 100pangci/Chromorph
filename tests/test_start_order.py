#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""First-inline ordering and actual response byte boundaries, without a device."""
import io
from pathlib import Path
import re
import sys
import unittest
from unittest.mock import Mock

sys.path.insert(0, str(Path(__file__).resolve().parent / 'official-chrome-acceptance'))
from cem_device import ProbeError
from run_start_order import (CASES, Delivery, ELEMENT, PAGE, PREAMBLE, SCRIPT,
                             StartOrderTrial, reattached, summarize)


class ReconnectTests(unittest.TestCase):
    def test_report_must_correlate_with_revalidated_session(self):
        host = dict(complete=True, package='com.android.chrome', version='v', version_code=1,
                    native_build_id='ab', signer_sha256='a' * 64, process_abi='arm64-v8a',
                    resolver_version=1, base_apk_sha256='b' * 64, split_apk_sha256={})
        report = dict(host=host, session=dict(state='ACTIVE', session_id='new'))
        installed = dict(chrome='v', abi=host['process_abi'], chrome_apks={'base.apk': 'b' * 64},
                         observed_host={key: host[key] for key in (
                             'version_code', 'native_build_id', 'process_abi', 'signer_sha256',
                             'resolver_version')})
        before = 'CEM engine session old gen=1\n'
        verified = 'CEM reconnect host artifact verified\n'
        after = 'CEM engine session new gen=1\n'
        valid = before + verified + after
        self.assertTrue(reattached(report, installed, 'old', valid))
        for stale in (before, verified + before + after, before + after, valid + before):
            self.assertFalse(reattached(report, installed, 'old', stale))
        self.assertFalse(reattached(None, installed, 'old', valid))
        host['native_build_id'] = 'cd'
        with self.assertRaises(ProbeError):
            reattached(report, installed, 'old', valid)
        host['split_apk_sha256']['feature.apk'] = 'c' * 64
        with self.assertRaises(ProbeError):
            reattached(report, installed, 'old', valid)


def sample(case, before):
    order = ['isolated-start', 'second-file']
    order.insert(2 if before else 0, 'page-first')
    order.extend(['dom', 'main-end', 'isolated-end', 'load', 'isolated-idle'])
    return dict(action=case, held_inline_until_start=case == 'stream',
                root_absent_before_release=case in ('burst', 'stream', 'headers'),
                order=order, start_ready_state='loading', page_saw_start=before,
                before_first_page_script=before, main_unprivileged=True, isolated=True,
                leaked=False, clock_ms=dict(start=1 if before else 3, page=2, dom=4, load=5))


class StartOrderTests(unittest.TestCase):
    def test_delayed_positive_is_not_a_win(self):
        rows = [sample(case, case == 'stream') for case in CASES]
        rows[3]['root_absent_before_release'] = False
        result = summarize(rows)
        self.assertFalse(result['headers_only_commit'])
        self.assertTrue(result['positive_control_excluded'])
        self.assertEqual(5, result['unheld_documents'])
        self.assertEqual([], result['pre_inline_complete'])

    def test_complete_pair_and_strict_clock(self):
        rows = [sample(case, True) for case in CASES]
        rows[0]['order'][:3] = ['isolated-start', 'page-first', 'second-file']
        rows[1]['clock_ms']['start'] = rows[1]['clock_ms']['page']
        rows[1]['before_first_page_script'] = False
        rows[2]['start_ready_state'] = 'interactive'
        self.assertEqual(['headers', 'burst'], summarize(rows)['pre_inline_complete'])

    def test_inconsistent_or_incomplete_evidence_rejected(self):
        for index, changes in [
                (0, dict(leaked=True)), (1, dict(main_unprivileged=False)),
                (2, dict(isolated=False)), (3, dict(held_inline_until_start=True)),
                (4, dict(root_absent_before_release=False)), (4, dict(page_saw_start=True)),
                (5, sample('stream', False)), (0, dict(before_first_page_script=True)),
                (0, dict(action='warm'))]:
            with self.subTest(index=index, changes=changes), self.assertRaises(ProbeError):
                rows = [sample(case, case == 'stream') for case in CASES]
                rows[index].update(changes)
                summarize(rows)
        with self.assertRaises(ProbeError):
            summarize([sample(case, True) for case in CASES[:-1]])

    def test_same_loader_never_counts_as_reload(self):
        trial = StartOrderTrial(None, {})
        trial.loaders = {'current'}
        for loader in ('', 'current'):
            trial.loader = loader
            with self.assertRaises(ProbeError):
                trial.record('reload-warm')

    def test_controlled_delivery(self):
        for case, boundaries, body in [
                ('cold', [], PAGE), ('warm', [], PAGE), ('headers', [b''], PAGE),
                ('burst', [PREAMBLE], PREAMBLE + ELEMENT + SCRIPT),
                ('stream', [PREAMBLE, PREAMBLE + ELEMENT], PREAMBLE + ELEMENT + SCRIPT)]:
            with self.subTest(case=case):
                handler = Mock(wfile=io.BytesIO())
                delivery = Delivery()
                snapshots = []

                def observe(_timeout):
                    self.assertTrue(delivery.headers.is_set())
                    snapshots.append(handler.wfile.getvalue())
                    return True

                delivery.release.wait = observe
                delivery.inline.wait = observe
                delivery.send(handler, case)
                handler.send_header.assert_any_call('Content-Length', str(len(body)))
                self.assertEqual(boundaries, snapshots)
                self.assertEqual(body, handler.wfile.getvalue())
                self.assertFalse(delivery.timeout.is_set())

    def test_uncommitted_headers_are_not_credited(self):
        delivery = Delivery()
        handler = Mock(wfile=io.BytesIO())
        delivery.release.wait = Mock(return_value=False)
        delivery.send(handler, 'headers')
        self.assertTrue(delivery.timeout.is_set())
        self.assertEqual(PAGE, handler.wfile.getvalue())


class StandaloneRendererLifecycleTests(unittest.TestCase):
    """Keep the standalone extension renderer on Chromium's native path.

    The official Chrome tab renderer is a separate process and is intentionally
    outside this assertion. These checks protect the runtime renderer seam so
    its own extension pages continue to receive the same synchronous lifecycle
    callbacks as Chrome's ContentRendererClient.
    """

    def test_document_lifecycle_forwarding_matches_m159_api(self):
        root = Path(__file__).resolve().parents[1]
        client_header = (root / 'engine' / 'extension_apk'
                         / 'chromorph_content_renderer_client.h').read_text()
        client_source = (root / 'engine' / 'extension_apk'
                         / 'chromorph_content_renderer_client.cc').read_text()
        upstream_header = (root / 'upstream' / 'chromium' / 'src' / 'content'
                           / 'public' / 'renderer' / 'content_renderer_client.h').read_text()
        upstream_source = (root / 'upstream' / 'chromium' / 'src' / 'extensions'
                           / 'renderer' / 'extensions_renderer_client.cc').read_text()
        version = (root / 'upstream' / 'chromium' / 'src' / 'chrome' / 'VERSION').read_text()
        self.assertIn('MAJOR=159', version)
        for stage in ('Start', 'End', 'Idle'):
            signature = (f'void RunScriptsAtDocument{stage}('
                         'content::RenderFrame* render_frame)')
            self.assertIn(signature + ' override;', client_header)
            self.assertRegex(
                client_source,
                rf'void ChromorphContentRendererClient::RunScriptsAtDocument{stage}'
                rf'\(\s*content::RenderFrame\* render_frame\) \{{')
            self.assertIn(f'extensions_renderer_client_->RunScriptsAtDocument{stage}'
                          '(render_frame);', client_source)
            self.assertRegex(
                upstream_header,
                rf'virtual void RunScriptsAtDocument{stage}'
                rf'\(RenderFrame\* render_frame\) \{{\}}')
            self.assertRegex(
                upstream_source,
                rf'void ExtensionsRendererClient::RunScriptsAtDocument{stage}'
                rf'\(\s*content::RenderFrame\* render_frame\)')

        # Forwarding must stay synchronous. A browser round trip or posted task
        # would be a different timing contract and cannot claim native ordering.
        start = client_source.index('RunScriptsAtDocumentStart(')
        end = client_source.index('DidInitializeServiceWorkerContext', start)
        self.assertNotIn('PostTask', client_source[start:end])


if __name__ == '__main__':
    unittest.main()
