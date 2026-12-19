"""从仓库根目录执行 python -m tools.release.package。只产出本地候选包。"""
import argparse
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile

from tools.build import build_extension_apk as runtime, build_module, signing, version
from tools.lib import cem_common as cc
from tools.release import apk, bundle, evidence, runner
from tools.release.runner import ROOT, SRC, OUT, TARGET


def production_pins():
    pins = json.loads((ROOT / 'release-certificates.json').read_bytes())
    if set(pins) != set(bundle.APKS) or not all(isinstance(p, str) and re.fullmatch('[a-f0-9]{64}', p)
                                               and p not in signing.DEBUG_CERTIFICATE_SHA256 for p in pins.values()):
        raise ValueError('尚未登记两项生产签名证书 SHA-256，或登记了开发证书')
    return pins


def run(script, *args, **env):
    subprocess.run([sys.executable, script, *args], cwd=ROOT, check=True, env={**os.environ, **env})


def notices(folder, commit):
    for name in ('LICENSE', 'NOTICE'):
        shutil.copyfile(ROOT / name, folder / name)
    notice = folder / 'THIRD-PARTY.txt'
    run(SRC / 'tools/licenses/licenses.py', 'license_file', '--target-os', 'android', '--gn-out-dir', OUT,
        '--gn-target', TARGET, '--format', 'notice', notice,
        LICENSES_GN_PATH=str(ROOT / 'tools/release/license_gn.py'))
    if 'License notice for ' not in notice.read_text():
        raise ValueError('Chromium 依赖归属为空')
    with notice.open('a') as f:
        for text in sorted((ROOT / 'licenses').glob('*.txt')):
            f.write('\n' + text.read_text())
    (folder / 'SOURCE.txt').write_text(
        f'https://github.com/100pangci/Chromorph/tree/{commit}\n'
        '按 upstream.lock 检出上游及其 DEPS；使用 patches/chromorph/chromorph-production.stack.json，'
        '参见 docs/RELEASE.md、docs/LICENSE_COMPLIANCE.md 和 docs/INSTALLATION.md。\n' +
        json.dumps(cc.load_lock()['upstreams'], ensure_ascii=False, indent=2) + '\n')


def notes(m, compat):
    tag = m['tag']
    return (f"# Chromorph {tag}{'（仅演练）' if m['dry_run'] else ''}\n\n"
            'ARM64 研究版本。Phase 8.6 已实验本地 CRX3 权限确认、手动更新与双扩展并行；'
            '历史证据不代表此安装包。尚无 Web Store 一键安装和扩展自动更新。\n\n'
            f"本次验收：{compat['status']}；环境：{compat['environment']}；报告：{compat['report'] or '尚无'}。\n\n"
            '先检查 SHA256SUMS、证书与 compatibility.json，再依次安装 Runtime 和 LSPosed 模块；'
            '升级必须成对，完全停止并重启 Chrome。build-manifest.json 与 provenance.json 记录来源。\n\n'
            f"证书 SHA-256：{m['certificates']}\n\n"
            f"[变更](https://github.com/100pangci/Chromorph/blob/{m['commit']}/CHANGELOG.md) · "
            f"[安装](https://github.com/100pangci/Chromorph/blob/{m['commit']}/docs/INSTALLATION.md)\n")


def metadata(folder, product, commit, inputs, pins, gates, dry_run):
    tag = 'v' + product.version_name
    pair = apk.inspect_pair(*(folder / n for n in bundle.APKS.values()), product.version_name, product.version_code, pins)
    hashes = {name: pair[role]['sha256'] for role, name in bundle.APKS.items()}
    compat = evidence.template(tag, hashes)
    bundle.write_json(folder / 'compatibility.json', compat)
    upstreams = cc.load_lock()['upstreams']
    build = dict(inputs, upstreams={k: v['commit'] for k, v in upstreams.items()},
                 chromium_version=upstreams['chromium']['tag'], gn_args_sha256=bundle.digest(OUT / 'args.gn'),
                 workflow=os.getenv('GITHUB_WORKFLOW_REF', 'local'), run=os.getenv('GITHUB_RUN_ID'),
                 attempt=os.getenv('GITHUB_RUN_ATTEMPT'), gates=gates)
    m = dict(schema=1, version=product.version_name, version_code=product.version_code, tag=tag,
             commit=commit, abi='arm64-v8a', dry_run=dry_run, build=build, certificates=pins, apks=pair,
             ipc_protocol=int(pair['binding']['protocol_version']), apk_sha256=hashes,
             evidence={'report': None, 'sha256': bundle.digest(folder / 'compatibility.json')})
    bundle.write_json(folder / 'build-manifest.json', m)
    bundle.write_json(folder / 'provenance.json', dict(schema=1, subject=hashes, build=build, commit=commit, tag=tag))
    (folder / 'RELEASE-NOTES.md').write_text(notes(m, compat))
    (folder / 'SHA256SUMS').write_bytes(bundle.sums(folder).encode())
    bundle.verify(folder, tag, pins, apk.inspect_pair)


def build(args):
    if args.local_profile and (not args.dry_run or os.environ.get('GITHUB_ACTIONS')):
        raise ValueError('开发缓存测量仅允许本机 --dry-run')
    if args.isolated_bootstrap:
        if (not args.dry_run or args.local_profile or os.environ.get('GITHUB_ACTIONS') or ROOT != Path('/work')
                or not Path('/proc/self/ns/net').exists()):
            raise ValueError('隔离冷启动只允许专用沙箱中的无密钥演练')
        import socket
        if [name for _, name in socket.if_nameindex()] != ['lo']:
            raise ValueError('隔离冷启动要求断网')
    product = version.load_version()
    config = signing.consume_environment(not args.dry_run)
    commit = runner.identity(args.tag, product, args.dry_run)
    pins = {} if args.dry_run else production_pins()
    allow_unlocked_tools = args.dry_run and not args.isolated_bootstrap
    inputs = runner.environment(allow_unlocked_tools)
    destination = args.out.resolve()
    if not destination.is_relative_to(ROOT / 'artifacts') or destination.exists():
        raise ValueError('必须指定 artifacts 下不存在的新目录')
    (ROOT / 'artifacts').mkdir(exist_ok=True)
    with (runner.workspace(inputs, local_profile=args.local_profile, bootstrap=args.isolated_bootstrap) as (jobs, incremental),
          tempfile.TemporaryDirectory(dir=ROOT / 'artifacts') as work):
        tc = build_module.Toolchain()
        if config and set(pins.values()) != {signing.validate_production_config(tc, config)}:
            raise ValueError('生产证书与双 APK 登记不符')
        run('tools/sync/verify_upstream.py')
        run('tools/sync/apply_patches.py', '--verify-applied', '--stack', 'chromorph-production')
        run('tools/sync/gen_provenance.py', '--check')
        run('tests/run_tests.py', '--verbose')
        run('tests/test_signing.py')
        if build_module.engine_asset_root().exists():
            raise ValueError('候选工作区不允许历史引擎资源目录')
        run('tools/build/build_extension_apk.py', '--jobs', str(jobs),
            *(['--apk-incremental-only'] if incremental else []))
        report = Path(work) / 'gates.json'
        run('tools/analysis/architecture_gates.py', '--strict', '--json', report)
        gates = json.loads(report.read_bytes())
        if not any(re.fullmatch(r'[1-9]\d* targets, 0 browser product targets', g['detail']) for g in gates['results']):
            raise ValueError('生产闭包为空或无法证明产品目标为零')
        folder = Path(work) / 'candidate'
        folder.mkdir()
        notices(folder, commit)
        for tool in ('loader_native', 'host_probe'):
            run(f'tools/build/build_{tool}.py', '--abis', 'arm64-v8a')
        for role, name in bundle.APKS.items():
            if role == 'runtime':
                source = OUT / 'apks' / runtime.APK_NAME
            else:
                pin = runtime.write_host_pin(Path(work), folder / bundle.APKS['runtime'], product)
                run('tools/build/build_module.py', '--release', '--arm64-only', '--engine-host-pin', pin)
                source = build_module.BUILD_ROOT / f'cem-loader-{product.version_name}-release.apk'
            if config:
                signing.resign_apk(tc, source, folder / name, config)
                (folder / (name + '.idsig')).unlink(missing_ok=True)
            else:
                shutil.copyfile(source, folder / name)
                pins[role] = signing.apk_signer_sha256(tc, folder / name)
        metadata(folder, product, commit, inputs, pins, gates, args.dry_run)
        if runner.identity(args.tag, product, args.dry_run) != commit or runner.environment(allow_unlocked_tools) != inputs:
            raise ValueError('构建期间输入发生变化')
        folder.rename(destination)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--tag', required=True)
    parser.add_argument('--out', type=Path, required=True)
    parser.add_argument('--isolated-bootstrap', action='store_true')
    parser.add_argument('--local-profile', action='store_true')
    parser.add_argument('--dry-run', action='store_true')
    try:
        build(parser.parse_args())
    except (ValueError, OSError, cc.CemError, subprocess.CalledProcessError) as error:
        parser.error(str(error))
