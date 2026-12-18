"""发行目录只允许固定平面文件集，不扫描或转发整个构建目录。"""
import hashlib
import json
from pathlib import Path
import re

from tools.release import evidence

APKS = {'runtime': 'ChromorphExtensionRuntime-arm64.apk', 'loader': 'Chromorph-LSPosed-arm64.apk'}
FILES = {*APKS.values(), 'build-manifest.json', 'compatibility.json', 'LICENSE', 'NOTICE',
         'THIRD-PARTY.txt', 'SOURCE.txt', 'provenance.json', 'RELEASE-NOTES.md'}


def digest(path):
    with path.open('rb') as f:
        return hashlib.file_digest(f, 'sha256').hexdigest()


def write_json(path, obj):
    path.write_text(json.dumps(obj, indent=2, ensure_ascii=False, sort_keys=True) + '\n', encoding='utf-8')


def sums(folder):
    return ''.join(f'{digest(folder / name)}  {name}\n' for name in sorted(FILES))


def verify(folder: Path, tag, pins, inspect_pair, *, public=False):
    if {p.name for p in folder.iterdir()} != FILES | {'SHA256SUMS'}:
        raise ValueError('发行文件缺失或混入额外文件')
    for p in folder.iterdir():
        if p.is_symlink() or not p.is_file() or not p.stat().st_size:
            raise ValueError('禁止链接、空文件或目录')
        if p.name not in APKS.values() and re.search(
                r'-----BEGIN [A-Z ]*PRIVATE KEY-----|/home/[^/\s]+/|/Users/[^/\s]+/|(?:serialno|device_serial|storepass|keypass)\s*[:=]',
                p.read_text('utf-8'), re.I):
            raise ValueError(f'{p.name} 可能含有敏感信息')
    if (folder / 'SHA256SUMS').read_bytes() != sums(folder).encode():
        raise ValueError('校验和不符')
    manifest = json.loads((folder / 'build-manifest.json').read_bytes())
    if (manifest['tag'] != tag or 'v' + manifest['version'] != tag or manifest['schema'] != 1
            or manifest['abi'] != 'arm64-v8a' or (public and manifest['dry_run'] is not False)
            or not re.fullmatch('[0-9a-f]{40}', manifest['commit'])):
        raise ValueError('发行身份不符')
    hashes = {name: digest(folder / name) for name in APKS.values()}
    if manifest['apk_sha256'] != hashes or manifest['certificates'] != pins:
        raise ValueError('APK 摘要或可信证书不符')
    pair = inspect_pair(*(folder / name for name in APKS.values()), manifest['version'], manifest['version_code'], pins)
    if pair != manifest['apks']:
        raise ValueError('制品复验结果与构建清单不符')
    compat = json.loads((folder / 'compatibility.json').read_bytes())
    evidence.validate(compat, tag, hashes, public=public)
    if manifest['evidence'] != {'report': compat['report'], 'sha256': digest(folder / 'compatibility.json')}:
        raise ValueError('验收引用不符')
    provenance = json.loads((folder / 'provenance.json').read_bytes())
    if provenance != {'schema': 1, 'subject': hashes, 'build': manifest['build'],
                      'commit': manifest['commit'], 'tag': tag}:
        raise ValueError('来源记录不符')
    return manifest
