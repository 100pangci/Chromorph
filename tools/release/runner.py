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
PROJECT_INPUTS = ('engine', 'loader', 'tools', 'version.json')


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
    # Git 树涵盖本仓库构建脚本、版本、ACL、共享 Java 和原生输入。
    tree = output('git', 'ls-tree', 'HEAD', '--', *PROJECT_INPUTS)
    inputs['project_tree_sha256'] = hashlib.sha256(tree.encode()).hexdigest()
    inputs['cache_key'] = hashlib.sha256(json.dumps(inputs, sort_keys=True).encode()).hexdigest()
    return inputs


def cgroup_memory(root, membership, remaining):
    group_path = next((line[3:] for line in membership.splitlines() if line.startswith('0::')), None)
    if not group_path or '..' in Path(group_path).parts or not (root / 'cgroup.controllers').is_file():
        raise ValueError('无法确认 cgroup v2 内存配额')
    group = root / group_path.lstrip('/')
    while True:
        limit_file = group / 'memory.max'
        # 宿主的统一层级根通常没有 memory.max，容器内可见的根可能有。
        if group == root and not limit_file.exists():
            return remaining
        limit = limit_file.read_text().strip()
        if limit != 'max':
            remaining = min(remaining, int(limit) - int((group / 'memory.current').read_text()))
        if group == root:
            return remaining
        group = group.parent


def memory_available():
    info = Path('/proc/meminfo').read_text()
    remaining = int(re.search(r'MemAvailable:\s+(\d+)', info)[1]) * 1024
    return cgroup_memory(Path('/sys/fs/cgroup'), Path('/proc/self/cgroup').read_text(), remaining) // 10**9


def free_bytes(path):
    while not path.exists():
        if path == path.parent:
            raise ValueError('无法确认构建目录所在磁盘')
        path = path.parent
    return shutil.disk_usage(path).free


def build_jobs(host, incremental, apk_size=0, *, bootstrap=False):
    profile = 'incremental_apk' if incremental else 'min_requirements'
    if bootstrap:
        if incremental:
            raise ValueError('冷启动不能使用增量缓存')
        profile = 'isolated_bootstrap'
    limits = dict(host[profile])
    available = {'cpu_cores': len(os.sched_getaffinity(0)),
                 'ram_gb': os.sysconf('SC_PHYS_PAGES') * os.sysconf('SC_PAGE_SIZE') // 10**9,
                 'disk_gb': min(map(free_bytes, (ROOT, OUT, ROOT / 'artifacts'))) // 10**9}
    jobs = 6
    if bootstrap:
        jobs = limits.pop('max_jobs')
        available['available_gb'] = memory_available()
    if incremental:
        available['available_gb'] = memory_available()
        jobs = min(limits.pop('max_jobs'), 1 + (available['available_gb'] >= 12))
        # 为 APK 重建、候选副本、验包和加密归档额外预留八份空间。
        limits['disk_gb'] += (8 * apk_size + 10**9 - 1) // 10**9
    if any(available[k] < v for k, v in limits.items()):
        raise ValueError(f'构建资源不足：{available}，要求 {limits}')
    print(f'构建资源 {available}，策略={profile}，Ninja 并发={jobs}', flush=True)
    return jobs


@contextmanager
def workspace(inputs, *, local_profile=False, bootstrap=False):
    import fcntl
    host = cc.load_lock()['toolchain']['engine_build_host']
    if platform.system() != 'Linux' or platform.machine() != 'x86_64':
        raise ValueError('需要 Linux x86_64 专用构建机')
    with (SRC / '.git/chromorph-release.lock').open('a') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        stamp = OUT / '.chromorph-cache'
        managed = OUT / '.chromorph-managed'
        apk = OUT / 'apks/ChromorphExtensionRuntime.apk'
        required = [apk, *(OUT / name for name in ('args.gn', 'build.ninja', '.ninja_log', '.ninja_deps'))]
        if any(p.is_symlink() for p in [OUT, stamp, managed, apk.parent, *required]):
            raise ValueError('不允许符号链接缓存')
        populated = OUT.exists() and any(OUT.iterdir())
        complete = all(p.is_file() and p.stat().st_size for p in required)
        if bootstrap and (local_profile or OUT.exists()):
            raise ValueError('隔离冷启动只允许全新的输出路径')
        if local_profile:
            if managed.exists() or stamp.exists() or not complete:
                raise ValueError('本机测量仅接受完整、非发行的开发缓存')
            yield build_jobs(host, True, apk.stat().st_size), True
            return  # 开发缓存永远不写发行标记
        if populated and not managed.is_file():
            raise ValueError('未知增量缓存，请换用干净的专用工作区')
        if output('git', 'status', '--porcelain', '--', *PROJECT_INPUTS):
            raise ValueError('发行缓存要求干净的项目构建输入')
        matched = stamp.is_file() and stamp.read_text() == inputs['cache_key']
        incremental = matched and complete
        jobs = build_jobs(host, incremental, apk.stat().st_size if incremental else 0, bootstrap=bootstrap)
        if populated and not matched:
            quarantine = Path(tempfile.mkdtemp(prefix='invalid-cache-', dir=OUT.parent))
            OUT.rename(quarantine / OUT.name)
            print('已隔离失效的发行缓存：', quarantine.name)
        OUT.mkdir(parents=True, exist_ok=True)
        managed.touch()
        stamp.unlink(missing_ok=True)
        yield jobs, incremental
        if output('git', 'status', '--porcelain', '--', *PROJECT_INPUTS):
            raise ValueError('构建期间项目输入发生变化，拒绝写入发行缓存标记')
        stamp.write_text(inputs['cache_key'])
