"""无 SDK 的发行门禁测试；真实签名回归另见 test_signing.py。"""
from pathlib import Path
import sys
import os
import json
import tempfile
import unittest
import zipfile
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from tools.build import version
from tools.release import apk, bundle, check, draft, evidence, package, runner


class ReleaseTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.folder = Path(tmp.name)
        self.v = version.load_version()
        self.tag = 'v' + self.v.version_name
        self.pins = {'runtime': 'a' * 64, 'loader': 'b' * 64}
        for n in bundle.FILES:
            (self.folder / n).write_text(n)
        self.hashes = {n: bundle.digest(self.folder / n) for n in bundle.APKS.values()}
        self.pair = {role: {'sha256': self.hashes[n]} for role, n in bundle.APKS.items()}
        self.pair['binding'] = {'protocol_version': '1', 'runtime_sha256': self.pair['runtime']['sha256']}
        with tempfile.TemporaryDirectory() as gn, patch.object(apk, 'inspect_pair', return_value=self.pair), patch.object(package, 'OUT', Path(gn)):
            (Path(gn) / 'args.gn').write_text('target_os = "android"')
            package.metadata(self.folder, self.v, 'c' * 40, {}, self.pins, {}, True)

    def verify(self):
        return bundle.verify(self.folder, self.tag, self.pins, lambda *args: self.pair)

    def test_pair(self):
        self.assertEqual(self.verify()['apk_sha256'], self.hashes)
        self.pair['binding']['runtime_sha256'] = '0' * 64
        with self.assertRaises(ValueError):
            self.verify()

    def test_tamper(self):
        (self.folder / bundle.APKS['runtime']).write_bytes(b'tampered')
        with self.assertRaises(ValueError):
            self.verify()
        (self.folder / 'SHA256SUMS').write_bytes(bundle.sums(self.folder).encode())
        with self.assertRaises(ValueError):
            self.verify()

    def test_mixed_and_missing(self):
        extra = self.folder / 'acceptance.apk'
        extra.touch()
        with self.assertRaises(ValueError):
            self.verify()
        extra.unlink()
        (self.folder / bundle.APKS['loader']).unlink()
        with self.assertRaises(ValueError):
            self.verify()

    def test_wrong_cert_and_version(self):
        with self.assertRaises(ValueError):
            runner.identity(self.tag + '0', self.v, True)
        self.pins['runtime'] = 'f' * 64
        with self.assertRaises(ValueError):
            self.verify()

    def test_evidence(self):
        data = evidence.template(self.tag, self.hashes)
        with self.assertRaises(ValueError):
            evidence.validate(data, self.tag, self.hashes, public=True)
        data.update(status='device_verified', cases=dict.fromkeys(evidence.CASES, 'device_verified'),
                    environment={'android': '16', 'abi': 'arm64-v8a', 'chrome': '1.2.3.4', 'chrome_elf_build_id': 'e' * 16},
                    report='https://github.com/100pangci/Chromorph/blob/' + '0' * 40 + '/artifacts/test.json')
        evidence.validate(data, self.tag, self.hashes, public=True)
        with self.assertRaises(ValueError):
            evidence.validate(data, self.tag, {}, public=True)

    def test_components(self):
        apk.components('E: application (line=1)', 'loader')
        with self.assertRaises(ValueError):
            apk.components('E: application (line=1)\n  E: activity (line=2)', 'loader')
        with self.assertRaises(ValueError):
            apk.properties(b'a=b\na=c')

    def test_draft_retry(self):
        commit = 'c' * 40
        existing = {'name': 'LICENSE', 'state': 'uploaded', 'digest': 'sha256:' + 'a' * 64}
        release = dict(draft=True, tag_name=self.tag, target_commitish=commit, prerelease=True, assets=[existing])
        files = {'LICENSE': 'a' * 64, 'NOTICE': 'b' * 64}
        self.assertEqual(draft.missing(release, self.tag, commit, True, files), ['NOTICE'])
        for change in (dict(draft=False), dict(prerelease=False), dict(target_commitish='main'),
                       dict(assets=[dict(existing, digest=None)]), dict(assets=[dict(existing, name='extra')])):
            with self.assertRaises(ValueError):
                draft.missing({**release, **change}, self.tag, commit, True, files)

    def test_draft_upload(self):
        commit = 'c' * 40
        manifest = self.folder / 'build-manifest.json'
        data = json.loads(manifest.read_bytes())
        data.update(dry_run=False, build={'run': '42', 'gates': {'ok': True}})
        bundle.write_json(manifest, data)
        sums = self.folder / 'SHA256SUMS'
        sums.write_bytes(bundle.sums(self.folder).encode())
        release = dict(id=1, draft=True, tag_name=self.tag, target_commitish=commit,
                       prerelease=not self.v.is_stable, assets=[], html_url='mock')
        def command(*args):
            self.assertEqual(args[0], 'release')
            if args[1] == 'create':
                self.assertIn('--draft', args)
                self.assertEqual('--prerelease' in args, not self.v.is_stable)
            else:
                self.assertEqual(args[1], 'upload')
                path = Path(args[3])
                release['assets'].append(dict(name=path.name, state='uploaded', digest='sha256:' + bundle.digest(path)))
        with patch.dict(os.environ, GITHUB_REPOSITORY=draft.REPO, GITHUB_REF='refs/tags/' + self.tag, GITHUB_RUN_ID='42'), \
                patch.object(runner, 'identity', return_value=commit), patch.object(package, 'production_pins', return_value=self.pins), \
                patch.object(draft, 'existing', side_effect=[None, release, release]), patch.object(draft, 'gh', side_effect=command) as gh, \
                patch.object(draft, 'api', side_effect=lambda path: {'sha': commit} if path.startswith('commits/') else release):
            draft.upload(self.folder, self.tag, bundle.digest(sums))
            draft.upload(self.folder, self.tag, bundle.digest(sums))
            self.assertEqual(gh.call_count, len(bundle.FILES) + 2)

    def test_runtime_needs_chromium_version_separate_from_product(self):
        expected = '123.0.4567.89'
        marker = bytes([len(expected)]) + expected.encode() + b'\0'
        check_version = package.runtime.check_chromium_version
        with zipfile.ZipFile(self.folder / 'test.apk', 'w') as archive:
            archive.writestr('classes.dex', self.v.version_name.encode() + b'\0')
            archive.writestr('assets/version', marker)
            with self.assertRaises(runner.cc.CemError):
                check_version(archive, expected)
            archive.writestr('classes2.dex', marker)
            check_version(archive, expected)
            for invalid in ('0.9.0-alpha.1', '123.0.4567.90', '23.0.4567.89'):
                with self.assertRaises(runner.cc.CemError):
                    check_version(archive, invalid)

    def test_apk_plan(self):
        check_plan = package.runtime.check_apk_plan
        action = '[1/1] ACTION //engine/extension_apk:extension_runtime_java__compile_java(toolchain)\n'
        check_plan(action)
        check_plan('[1/1] ACTION //engine/extension_apk:extension_runtime_chromium_version(toolchain)')
        check_plan('[1/1] COPY gen/engine/extension_apk/chromorph_extension_runtime_apk__compile_resources_R.txt apks/ChromorphExtensionRuntime.apk.R.txt')
        check_plan('ninja: no work to do.\n')
        for plan in ('', action * 65, '[1/1] CXX obj/foo.o', '[1/1] LINK runtime.so',
                     '[1/1] ACTION //engine/extension_apk:unknown(toolchain)', '[1/1] ACTION //other:build', '[1/1] Regenerating ninja files'):
            with self.assertRaises(runner.cc.CemError):
                check_plan(plan)

    def test_cgroup_memory(self):
        root = self.folder
        (root / 'cgroup.controllers').write_text('memory')
        (root / 'memory.max').write_text('100')
        (root / 'memory.current').write_text('75')
        self.assertEqual(runner.cgroup_memory(root, '0::/', 200), 25)
        (root / 'child').mkdir()
        (root / 'child/memory.max').write_text('max')
        self.assertEqual(runner.cgroup_memory(root, '0::/child', 200), 25)
        for membership in ['2:memory:/', '0::/../outside']:
            with self.assertRaises(ValueError):
                runner.cgroup_memory(root, membership, 200)
        self.assertGreater(runner.free_bytes(root / 'missing/subdir'), 0)

    def test_resource_budget(self):
        host = runner.cc.load_lock()['toolchain']['engine_build_host']
        with patch.object(runner.os, 'sched_getaffinity', create=True, return_value=range(8)), \
                patch.object(runner.os, 'sysconf', create=True, side_effect=lambda k: 32 if k == 'SC_PHYS_PAGES' else 10**9), \
                patch.object(runner.shutil, 'disk_usage') as disk, patch.object(runner, 'memory_available') as mem:
            disk.return_value.free = 64 * 10**9
            mem.return_value = 13
            self.assertEqual(runner.build_jobs(host, False, bootstrap=True), 5)
            with self.assertRaisesRegex(ValueError, '资源不足'):
                runner.build_jobs(host, False)
            for ram, storage in [(12, 64), (13, 63)]:
                mem.return_value = ram
                disk.return_value.free = storage * 10**9
                with self.assertRaisesRegex(ValueError, '资源不足'):
                    runner.build_jobs(host, False, bootstrap=True)
            disk.return_value.free = 20 * 10**9
            mem.return_value = 12
            self.assertEqual(runner.build_jobs(host, True, 10**9), 2)
            mem.return_value = 8
            self.assertEqual(runner.build_jobs(host, True, 10**9), 1)
            for incremental, size in [(True, 10**9 + 1), (False, 0)]:
                with self.assertRaisesRegex(ValueError, '资源不足'):
                    runner.build_jobs(host, incremental, size)
            mem.return_value = 7
            with self.assertRaisesRegex(ValueError, '资源不足'):
                runner.build_jobs(host, True)

    @unittest.skipUnless(sys.platform.startswith('linux'), '专属 Linux 构建机')
    def test_local_profile(self):
        from argparse import Namespace
        with self.assertRaisesRegex(ValueError, '隔离冷启动'):
            package.build(Namespace(local_profile=False, dry_run=False, isolated_bootstrap=True))
        for dry, actions in [(False, ''), (True, 'true')]:
            with patch.dict(os.environ, GITHUB_ACTIONS=actions), self.assertRaisesRegex(ValueError, '仅允许本机'):
                package.build(Namespace(local_profile=True, dry_run=dry))
        src, out = self.folder / 'src', self.folder / 'out'
        (src / '.git').mkdir(parents=True)
        (out / 'apks').mkdir(parents=True)
        for name in ('args.gn', 'build.ninja', '.ninja_log', '.ninja_deps', 'apks/ChromorphExtensionRuntime.apk'):
            (out / name).write_bytes(b'x')
        inputs = {'cache_key': 'test'}
        with patch.object(runner, 'output', return_value=''), patch.object(runner, 'SRC', src), patch.object(runner, 'OUT', out), \
                patch.object(runner.platform, 'machine', return_value='x86_64'), patch.object(runner, 'build_jobs', return_value=1):
            with self.assertRaisesRegex(ValueError, '全新的输出'), runner.workspace(inputs, bootstrap=True):
                pass
            with runner.workspace(inputs, local_profile=True) as plan:
                self.assertEqual(plan, (1, True))
            self.assertFalse(list(out.glob('.chromorph-*')))
            with self.assertRaisesRegex(ValueError, '未知增量缓存'), runner.workspace(inputs):
                pass
            (out / '.chromorph-managed').touch()
            (out / '.chromorph-cache').write_text('test')
            with self.assertRaisesRegex(ValueError, '非发行'), runner.workspace(inputs, local_profile=True):
                pass
            with runner.workspace(inputs) as plan:
                self.assertEqual(plan, (1, True))
            with patch.object(runner, 'build_jobs', side_effect=ValueError('资源不足')) as preflight:
                with self.assertRaisesRegex(ValueError, '资源不足'), runner.workspace({'cache_key': 'changed'}):
                    pass
                self.assertFalse(preflight.call_args.args[1])
                self.assertEqual((out / '.chromorph-cache').read_text(), 'test')
                self.assertFalse(list(self.folder.glob('invalid-cache-*')))
            with patch.object(runner, 'output', side_effect=['', ' M version.json']):
                with self.assertRaisesRegex(ValueError, '构建期间'), runner.workspace(inputs):
                    pass
            self.assertFalse((out / '.chromorph-cache').exists())

    @unittest.skipUnless(sys.platform.startswith('linux'), '专属 Linux 构建机')
    def test_cache_recovery(self):
        src = self.folder / 'src'
        (src / '.git').mkdir(parents=True)
        out = self.folder / 'gn'
        with patch.object(runner, 'output', return_value=''), patch.object(runner, 'SRC', src), patch.object(runner, 'OUT', out), \
                patch.object(runner.cc, 'load_lock', return_value={'toolchain': {'engine_build_host': {'min_requirements': {}}}}), \
                patch.object(runner.platform, 'machine', return_value='x86_64'):
            with self.assertRaises(RuntimeError):
                with runner.workspace({'cache_key': 'one'}):
                    (out / 'partial').touch()
                    raise RuntimeError('模拟中断')
            with runner.workspace({'cache_key': 'one'}):
                self.assertFalse((out / 'partial').exists())
                (out / 'successful').touch()
            with runner.workspace({'cache_key': 'one'}):
                self.assertTrue((out / 'successful').exists())
            with runner.workspace({'cache_key': 'two'}):
                self.assertFalse((out / 'successful').exists())
            self.assertEqual(len(list(self.folder.glob('invalid-cache-*'))), 2)

    def test_workflow_permissions(self):
        text = (runner.ROOT / '.github/workflows/release.yml').read_text(encoding='utf-8')
        before, publish = text.split('\n  draft:\n')
        self.assertNotIn('contents: write', before)
        self.assertEqual(publish.count('contents: write'), 1)
        self.assertNotIn('CHROMORPH_KEYSTORE_PASSWORD', publish)
        self.assertNotIn('pull_request', text)
        self.assertIn('github.ref_protected', before)
        self.assertIn('!inputs.dry_run', publish)
        self.assertIn('persist-credentials: false', publish)
        self.assertLess(publish.index('tools.release.check --verify'), publish.index('GH_TOKEN:'))

    def test_update_channels(self):
        tag = 'v0.2.0-rc.1'
        entry = dict(tag_name=tag, draft=False, prerelease=True, assets=[
            dict(name=n, browser_download_url=f'https://github.com/{check.REPO}/releases/download/{tag}/{n}')
            for n in bundle.FILES | {'SHA256SUMS'}])
        old = version.parse_version('0.1.0')
        self.assertIsNone(check.latest([entry], old))
        self.assertEqual(check.latest([entry], old, True)['version'], tag[1:])
        entry['assets'].pop()
        self.assertIsNone(check.latest([entry], old, True))


if __name__ == '__main__':
    unittest.main()
