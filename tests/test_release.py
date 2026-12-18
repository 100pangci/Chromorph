"""无 SDK 的发行门禁测试；真实签名回归另见 test_signing.py。"""
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from tools.build import version
from tools.release import apk, bundle, check, evidence, package, runner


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
        (self.folder / 'SHA256SUMS').write_text(bundle.sums(self.folder))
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
