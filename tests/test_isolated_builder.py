"""隔离构建机的来源与挂载边界，测试过程不访问 GitHub。"""
import hashlib
import json
import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from ci import isolated_builder as builder


class BuilderTests(unittest.TestCase):
    def setUp(self):
        self.blob = {'sha': builder.CI_BLOB}
        self.rules = [{'type': name} for name in ('pull_request', 'non_fast_forward', 'deletion')]
        self.sha = 'c' * 40
        self.branch = {'protected': True, 'commit': {'sha': self.sha}}
        self.workflow = {'state': 'active', 'id': 5, 'path': builder.WORKFLOW}
        self.run = dict(id=12, workflow_id=5, path=builder.WORKFLOW, repository=dict(full_name=builder.REPO),
                        head_repository=dict(full_name=builder.REPO), event='push', head_branch='main',
                        head_sha=self.sha, status='completed', conclusion='success', run_attempt=2)
        self.jobs = dict(total_count=4, jobs=[dict(name=f'tests (python {py})', labels=[os_name+'-latest'],
                                                 head_sha=self.sha, conclusion='success')
                                              for py in ('3.11', '3.12') for os_name in ('ubuntu', 'windows')])

    def authorize(self):
        data = {'rules/branches/main': self.rules, f'contents/{builder.WORKFLOW}?ref={self.sha}': self.blob,
                'branches/main': self.branch, 'actions/workflows/ci.yml': self.workflow,
                'actions/runs/12': self.run, 'actions/runs/12/attempts/2/jobs': self.jobs}
        with patch.object(builder, 'api', side_effect=data.__getitem__):
            return builder.authorize('12', self.sha)

    def test_main_only(self):
        self.assertEqual(self.authorize(), 2)
        for key, value in [('head_repository', {'full_name': 'fork/Chromorph'}), ('event', 'pull_request'),
                           ('head_branch', 'topic'), ('head_sha', 'f'*40), ('workflow_id', 2),
                           ('path', '.github/workflows/other.yml'), ('conclusion', 'failure')]:
            with self.subTest(key=key), patch.dict(self.run, {key: value}), self.assertRaises(ValueError):
                self.authorize()
        with patch.dict(self.blob, sha='a'*40), self.assertRaises(ValueError):
            self.authorize()
        with patch.dict(self.branch, protected=False), self.assertRaises(ValueError):
            self.authorize()
        with patch.object(builder, 'api') as api, self.assertRaises(ValueError):
            builder.authorize('../12', self.sha)
        api.assert_not_called()

    def test_matrix(self):
        for fields in [dict(labels=['self-hosted']), dict(conclusion='skipped'), dict(head_sha='a'*40)]:
            with patch.dict(self.jobs['jobs'][0], fields), self.assertRaises(ValueError):
                self.authorize()
        self.jobs['jobs'][0] = self.jobs['jobs'][1]
        with self.assertRaises(ValueError):
            self.authorize()

    def test_cache_identity(self):
        with tempfile.TemporaryDirectory() as tmp:
            project = Path(tmp).resolve()
            cache = project/'builds/engine/extension-apk-arm64'
            cache.mkdir(parents=True)
            (cache/'one').write_bytes(b'object')
            record = project/'receipt'
            record.write_text(json.dumps(dict(commit=self.sha, workflow=builder.CI_BLOB,
                                              cache=builder.cache_digest(project))))
            digest = hashlib.sha256(record.read_bytes()).hexdigest()
            builder.check_receipt(project, record, self.sha, digest)
            with self.assertRaises(ValueError):
                builder.check_receipt(project, record, self.sha, '0'*64)
            (cache/'one').write_bytes(b'tamper')
            with self.assertRaises(ValueError):
                builder.check_receipt(project, record, self.sha, digest)
            if sys.platform.startswith('linux'):
                (cache/'outside').symlink_to(record)
                with self.assertRaises(ValueError):
                    builder.cache_digest(project)

    @unittest.skipUnless(sys.platform.startswith('linux'), 'Linux 文件锁')
    def test_changed_authorization_quarantines_cache(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp).resolve()
            project = root/'project'
            for name in ['builds', 'upstream', 'artifacts']:
                (project/name).mkdir(parents=True)
            for file in ['bin/javac', 'platforms/android-36/android.jar']:
                (root/file).parent.mkdir(parents=True)
                (root/file).touch()
            cache = project/'builds/engine/extension-apk-arm64'
            def build(*args, **kwargs):
                cache.mkdir(parents=True)
                (cache/'.chromorph-cache').write_text('test')
            argv = ['isolated_builder.py', 'initialize', '--run', '12', '--commit', self.sha, '--root', str(root)]
            old = os.umask(0o077)
            self.addCleanup(os.umask, old)
            with patch('builtins.print'), patch.object(sys, 'argv', argv), patch.dict(os.environ, JAVA_HOME=tmp, ANDROID_SDK_ROOT=tmp), \
                    patch.object(builder, 'authorize', side_effect=[1, 2, 2, 2]), \
                    patch.object(builder.subprocess, 'run', side_effect=build):
                with self.assertRaisesRegex(ValueError, 'CI 已变化'):
                    builder.main()
                self.assertFalse((root/'verified-run.json').exists())
                self.assertFalse(cache.exists())
                self.assertEqual(len(list(root.glob('failed-*/builds/engine/*/.chromorph-cache'))), 1)
                builder.main()
                self.assertTrue((root/'verified-run.json').is_file())

    def test_sandbox(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp).resolve()
            project = root/'project'
            for name in ['builds', 'upstream', 'artifacts']:
                (project/name).mkdir(parents=True)
            def command(mode):
                return builder.sandbox(project, root/'jdk', root/'sdk', root, self.sha, mode, '12')
            with self.assertRaises(ValueError):
                command('sign')
            args = command('probe')
            for flag in ('--clearenv', '--unshare-net', '--unshare-pid', '--disable-userns', '--new-session'):
                self.assertIn(flag, args)
            self.assertEqual({args[i+1] for i, item in enumerate(args) if item == '--bind'},
                             {project/'upstream', project/'builds', project/'artifacts'})
            if sys.platform.startswith('linux'):
                (project/'builds').rmdir()
                (project/'builds').symlink_to(root)
                with self.assertRaises(ValueError):
                    command('initialize')


if __name__ == '__main__':
    unittest.main()
