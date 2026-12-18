"""仅对固定仓库续传草稿。缺失附件可重试；已有内容不同则停止，不覆盖。"""
import argparse
import json
import os
from pathlib import Path
import subprocess

from tools.build.version import load_version
from tools.release import bundle, package, runner

REPO = '100pangci/Chromorph'


def gh(*args):
    return subprocess.check_output(['gh', *args], text=True).strip()


def api(endpoint):
    return json.loads(gh('api', f'repos/{REPO}/{endpoint}'))


def existing(tag):
    pages = json.loads(gh('api', '--paginate', '--slurp', f'repos/{REPO}/releases?per_page=100'))
    matches = [r for page in pages for r in page if r['tag_name'] == tag]
    if len(matches) > 1 or (matches and not matches[0]['draft']):
        raise ValueError('标签已有公开发行或存在歧义，拒绝修改')
    return matches[0] if matches else None


def missing(release, tag, commit, prerelease, files):
    if (release['draft'] is not True or release['tag_name'] != tag or release['target_commitish'] != commit
            or release['prerelease'] != prerelease):
        raise ValueError('草稿身份、渠道或目标提交已变化')
    remaining = set(files)
    for item in release['assets']:
        name = item['name']
        if (name not in remaining or item['state'] != 'uploaded' or item['digest'] != 'sha256:' + files[name]):
            raise ValueError('远端附件缺少摘要、冲突或非预期，需人工复核')
        remaining.remove(name)
    return sorted(remaining)


def upload(folder, tag, expected):
    product = load_version()
    commit = runner.identity(tag, product, False)
    if os.environ['GITHUB_REPOSITORY'] != REPO or os.environ['GITHUB_REF'] != 'refs/tags/' + tag:
        raise ValueError('仅允许正式仓库的标签任务')
    if api('commits/' + tag)['sha'] != commit:
        raise ValueError('远端标签发生变化')
    files = bundle.FILES | {'SHA256SUMS'}
    if {p.name for p in folder.iterdir()} != files or any(p.is_symlink() or not p.is_file() for p in folder.iterdir()):
        raise ValueError('附件集合不符')
    if bundle.digest(folder / 'SHA256SUMS') != expected or (folder / 'SHA256SUMS').read_bytes() != bundle.sums(folder).encode():
        raise ValueError('跨作业校验和不符')
    m = json.loads((folder / 'build-manifest.json').read_bytes())
    if (m['dry_run'] is not False or m['commit'] != commit or m['tag'] != tag or m['certificates'] != package.production_pins()
            or m['build']['run'] != os.environ['GITHUB_RUN_ID'] or not m['build']['gates']['ok']):
        raise ValueError('拒绝演练、旧运行或未通过检查的制品')
    pre = not product.is_stable
    release = existing(tag)
    if not release:
        gh('release', 'create', tag, '-R', REPO, '--verify-tag', '--draft', '--target', commit,
           '--title', 'Chromorph ' + tag, '--notes-file', str(folder / 'RELEASE-NOTES.md'), *(['--prerelease'] if pre else []))
        release = existing(tag)
    if not release:
        raise ValueError('找不到唯一草稿')
    hashes = {n: bundle.digest(folder / n) for n in files}
    endpoint = 'releases/' + str(release['id'])
    for name in missing(release, tag, commit, pre, hashes):
        current = api(endpoint)
        if name in missing(current, tag, commit, pre, hashes):
            gh('release', 'upload', tag, str(folder / name), '-R', REPO)
    final = api(endpoint)
    if missing(final, tag, commit, pre, hashes):
        raise ValueError('上传不完整')
    print(final['html_url'])


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--tag', required=True)
    parser.add_argument('--folder', type=Path, required=True)
    upload(**vars(parser.parse_args()), expected=os.environ['EXPECTED_SUMS'])
