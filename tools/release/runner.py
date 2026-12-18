"""专用 Linux 构建机预检。缓存不匹配时拒绝复用，不删除已有工作区。"""
from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import tempfile

from tools.lib import cem_common as cc
from tools.release.bundle import digest
from tools.sync.apply_patches import load_stack, patch_target_files, resolve_entry_path

ROOT = cc.REPO_ROOT
SRC = ROOT / 'upstream/chromium/src'
OUT = ROOT / 'builds/engine/extension-apk-arm64'
TARGET = '//engine/extension_apk:chromorph_extension_runtime_apk'


def output(*cmd):
    return subprocess.check_output(cmd, text=True, cwd=ROOT).strip()


def patch_hash():
    stack = load_stack('chromorph-production')
    h = hashlib.sha256(json.dumps(stack, sort_keys=True).encode())
    for entry in stack['patches']:
        h.update(bytes.fromhex(digest(resolve_entry_path(entry, stack))))
    return h.hexdigest()


def checkout_delta():
    stack = load_stack('chromorph-production')
    allowed = {target for entry in stack['patches']
               for target in patch_target_files(resolve_entry_path(entry, stack))}
    changed = set(output('git', '-C', SRC, 'diff', '--no-renames', '--name-only', 'HEAD').splitlines())
    if changed - allowed:
        raise ValueError('检出含生产补丁栈以外的改动：' + ', '.join(sorted(changed - allowed)[:5]))
    delta = subprocess.check_output(['git', '-C', SRC, 'diff', '--no-ext-diff', '--binary', 'HEAD'])
    return hashlib.sha256(delta).hexdigest()


def identity(tag, product, dry_run):
    if tag != 'v' + product.version_name:
        raise ValueError('Tag 必须严格等于 v + version.json 产品版本')
    commit = output('git', 'rev-parse', 'HEAD')
    if not dry_run:
        if output('git', 'status', '--porcelain'):
            raise ValueError('发行必须从干净的受信任检出构建')
        if output('git', 'rev-parse', '--verify', f'refs/tags/{tag}^{{commit}}') != commit:
            raise ValueError('Tag 与 HEAD 不符')
        subprocess.run(['git', 'merge-base', '--is-ancestor', commit, 'refs/remotes/origin/main'], cwd=ROOT, check=True)
    return commit


def environment(dry_run):
    lock = cc.load_lock()
    tc = lock['toolchain']
    jdk = output(cc.java_tool('javac'), '-version').split()[-1]
    ndk = re.search(r'Pkg.Revision\s*=\s*([\d.]+)', (cc.android_ndk_root() / 'source.properties').read_text())[1]
    tools = {'jdk': jdk, 'ndk': ndk, 'build_tools': cc.android_build_tools().name,
             'platform': cc.android_platform_jar().parent.name, 'python': platform.python_version(),
             'gn': output(SRC / 'buildtools/linux64/gn', '--version'),
             'ninja': output(SRC / 'third_party/ninja/ninja', '--version'),
             'clang': output(SRC / 'third_party/llvm-build/Release+Asserts/bin/clang', '--version').splitlines()[0]}
    if not dry_run:
        for key, expected in [('jdk', tc['jdk']['version']), ('ndk', tc['android_ndk']['version']),
                              ('build_tools', tc['android_sdk']['build_tools']), ('platform', tc['android_sdk']['platform'])]:
            if tools[key] != expected:
                raise ValueError(f'{key} 实际 {tools[key]}，锁定 {expected}')
    revision = output('git', '-C', SRC, 'rev-parse', 'HEAD')
    if revision != lock['upstreams']['chromium']['commit']:
        raise ValueError('Chromium 检出与上游锁不符')
    inputs = {'tools': tools, 'abi': 'arm64-v8a', 'chromium': revision,
              'checkout_delta_sha256': checkout_delta(), 'stack_sha256': patch_hash(), 'lock_sha256': digest(ROOT / 'upstream.lock'),
              'gn_template_sha256': digest(ROOT / 'engine/configs/cem_extension_runtime.args.gn')}
    inputs['cache_key'] = hashlib.sha256(json.dumps(inputs, sort_keys=True).encode()).hexdigest()
    return inputs


@contextmanager
def workspace(inputs):
    import fcntl
    limits = cc.load_lock()['toolchain']['engine_build_host']['min_requirements']
    if platform.system() != 'Linux' or platform.machine() != 'x86_64':
        raise ValueError('需要 Linux x86_64 专用构建机')
    available = {'cpu_cores': len(os.sched_getaffinity(0)),
                 'ram_gb': os.sysconf('SC_PHYS_PAGES') * os.sysconf('SC_PAGE_SIZE') // 10**9,
                 'disk_gb': shutil.disk_usage(ROOT).free // 10**9}
    if any(available[k] < v for k, v in limits.items()):
        raise ValueError(f'构建资源不足：{available}，要求 {limits}')
    with (SRC / '.git/chromorph-release.lock').open('a') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        stamp = OUT / '.chromorph-cache'
        if OUT.is_symlink() or stamp.is_symlink():
            raise ValueError('不允许符号链接缓存')
        if OUT.exists() and any(OUT.iterdir()) and (not stamp.is_file() or stamp.read_text() != inputs['cache_key']):
            if not (OUT / '.chromorph-managed').is_file():
                raise ValueError('未知增量缓存，请换用干净的专用工作区')
            quarantine = Path(tempfile.mkdtemp(prefix='invalid-cache-', dir=OUT.parent))
            OUT.rename(quarantine / OUT.name)
            print('已隔离失效的发行缓存：', quarantine.name)

        OUT.mkdir(parents=True, exist_ok=True)
        (OUT / '.chromorph-managed').touch()
        stamp.unlink(missing_ok=True)
        yield
        stamp.write_text(inputs['cache_key'])
