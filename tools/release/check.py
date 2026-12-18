"""显式运行的更新查询和候选包复验，不在 Chrome 进程内运行。"""
import argparse
import json
import shutil
import sys
import tempfile
from pathlib import Path
import urllib.request

from tools.build import version
from tools.lib import cem_common as cc
from tools.release import apk, bundle, evidence, package, runner

REPO = '100pangci/Chromorph'


def latest(releases, current, prerelease=False):
    choices = {}
    for item in releases:
        tag = item['tag_name']
        if item['draft'] or not tag.startswith('v'):
            continue
        try:
            product = version.parse_version(tag[1:])
        except cc.CemError:
            continue
        if item['prerelease'] != (not product.is_stable) or (not product.is_stable and not prerelease):
            continue
        if product.version_code <= current.version_code:
            continue
        urls = {a['name']: a['browser_download_url'] for a in item['assets']}
        expected = {n: f'https://github.com/{REPO}/releases/download/{tag}/{n}'
                    for n in bundle.FILES | {'SHA256SUMS'}}
        if urls != expected:
            continue
        choices[product.version_code] = {'version': product.version_name, 'downloads': urls,
            'notes': f'https://github.com/{REPO}/releases/tag/{tag}',
            'warning': '必须复验双 APK 和 compatibility.json；未匹配真机记录的宿主不保证兼容。'}
    return choices[max(choices)] if choices else None


def verify_local(folder, public):
    product = version.load_version()
    tag = 'v' + product.version_name
    m = bundle.verify(folder, tag, package.production_pins(), apk.inspect_pair, public=public)
    if m['dry_run'] is not False or m['version_code'] != product.version_code:
        raise ValueError('演练包或产品版本不符')
    if runner.identity(tag, product, False) != m['commit']:
        raise ValueError('提交不符')
    build = m['build']
    if (build['stack_sha256'] != runner.patch_hash() or build['lock_sha256'] != bundle.digest(runner.ROOT / 'upstream.lock')
            or not build['gates']['strict'] or not build['gates']['ok'] or not build['gates']['results']
            or not all(g['ok'] for g in build['gates']['results'])):
        raise ValueError('来源或架构门禁失败')
    if public:
        policy = json.loads((runner.ROOT / 'licenses/SOURCES.json').read_bytes())['binary_redistribution']
        if policy['status'] != 'complete' or not all(policy[k] is True for k in (
                'apk_third_party_bom', 'bundled_license_notices_verified', 'corresponding_source_offer', 'lgpl_ffmpeg_materials')):
            raise ValueError('尚未完成对应源码及第三方许可证审核')
    return m


def attach(folder, report, destination):
    """保留草稿和两个已签名 APK 原样，只在新目录更新验收元数据。"""
    m = verify_local(folder, False)
    compat = json.loads(report.read_bytes())
    evidence.validate(compat, m['tag'], m['apk_sha256'], public=True)
    if destination.exists() or destination.is_symlink():
        raise ValueError('验收输出必须为新目录')
    with tempfile.TemporaryDirectory(dir=destination.parent) as work:
        out = Path(work) / 'verified'
        shutil.copytree(folder, out)
        bundle.write_json(out / 'compatibility.json', compat)
        m['evidence'] = {'report': compat['report'], 'sha256': bundle.digest(out / 'compatibility.json')}
        bundle.write_json(out / 'build-manifest.json', m)
        (out / 'RELEASE-NOTES.md').write_text(package.notes(m, compat))
        (out / 'SHA256SUMS').write_bytes(bundle.sums(out).encode())
        verify_local(out, True)
        out.rename(destination)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument('--updates', choices=['stable', 'prerelease'])
    mode.add_argument('--verify', type=Path)
    parser.add_argument('--public', action='store_true', help='额外要求发行真机证据和许可证审核；不会发布')
    parser.add_argument('--evidence', type=Path)
    parser.add_argument('--out', type=Path)
    args = parser.parse_args()
    if args.evidence or args.out:
        if not (args.verify and args.evidence and args.out):
            parser.error('需要 --verify、--evidence 和 --out')
        attach(args.verify, args.evidence, args.out)
        sys.exit(0)
    if args.updates:
        with urllib.request.urlopen(f'https://api.github.com/repos/{REPO}/releases?per_page=100', timeout=15) as response:
            print(json.dumps(latest(json.load(response), version.load_version(), args.updates == 'prerelease'), ensure_ascii=False, indent=2))
    else:
        print(verify_local(args.verify, args.public)['tag'])
