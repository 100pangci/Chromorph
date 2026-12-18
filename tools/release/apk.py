"""复验最终 APK；不信任中间目录的身份或静态检查报告。"""
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import zipfile

from tools.build import build_extension_apk as runtime, build_module, signing, version
from tools.release.bundle import digest

PACKAGES = {'runtime': 'org.chromorph.extension_runtime', 'loader': 'org.cem.loader'}
LIBS = {'runtime': {runtime.LIBRARY}, 'loader': {'libcem_loader.so', 'libcem_host_probe.so'}}
ACL = {'acl': '1', 'allow.1.package': 'com.android.chrome',
       'allow.1.signer_sha256': 'f0fd6c5b410f25cb25c3b53346c8972fae30f8ee7411df910480ad6b2d60db83'}


def properties(data):
    values = {}
    for line in data.decode('ascii').splitlines():
        if not line or line.startswith('#'):
            continue
        key, sep, value = line.partition('=')
        if not sep or key in values or '\\' in line:
            raise ValueError('属性格式歧义')
        values[key] = value
    return values


def components(tree, role):
    expected = {}
    if role == 'runtime':
        expected['service', runtime.EXPECTED_EXPORTED_COMPONENT] = 'true'
        expected['provider', 'androidx.startup.InitializationProvider'] = 'false'
        for prefix, count in [('Sandboxed', 2), ('NativeOnlySandboxed', 2), ('Privileged', 5)]:
            for i in range(count):
                expected['service', f'org.chromium.content.app.{prefix}ProcessService{i}'] = 'false'
    if 'E: application ' not in tree or re.search(r'android:(?:debuggable|testOnly)\([^)]*\)=true', tree):
        raise ValueError('无有效的生产 application')
    for node in re.split(r'(?m)^\s*E: ', tree):
        tag = node.partition(' ')[0]
        if tag not in ('service', 'activity', 'activity-alias', 'provider', 'receiver', 'instrumentation'):
            continue
        name = re.search(r'android:name\([^)]*\)="([^"]+)"', node)
        exported = re.search(r'android:exported\([^)]*\)=(true|false)', node)
        if not name or not exported or expected.pop((tag, name[1]), None) != exported[1]:
            raise ValueError(f'禁止的组件或导出属性：{tag}')
    if expected:
        raise ValueError('缺少必要组件')


def elf_id(z, name):
    with tempfile.TemporaryDirectory() as tmp:
        path = Path(tmp) / 'library.so'
        with z.open(name) as src, path.open('wb') as dst:
            shutil.copyfileobj(src, dst)
        text = subprocess.check_output(['readelf', '-hlnW', path], text=True, env={'LC_ALL': 'C', 'PATH': '/usr/bin:/bin'})
    align = [int(line.split()[-1], 16) for line in text.splitlines() if line.strip().startswith('LOAD ')]
    match = re.search('Build ID: ([0-9a-f]+)', text)
    if not match or 'AArch64' not in text or not align or min(align) < 16384:
        raise ValueError(f'ELF 架构、Build ID 或页对齐不符：{name}')
    return match[1]


def inspect_pair(runtime_apk, loader, version_name, version_code, pins):
    product = version.parse_version(version_name, version_code)
    tc = build_module.Toolchain()
    result = {}
    for role, path in [('runtime', runtime_apk), ('loader', loader)]:
        meta = signing.apk_badging(tc, path)
        if (meta['package'] != PACKAGES[role] or meta['version_name'] != version_name
                or meta['version_code'] != str(version_code) or meta['debuggable'] or meta['launchable_activity']):
            raise ValueError(f'{role} 包身份或版本不符')
        log = subprocess.check_output([tc.apksigner, 'verify', '--verbose', '--print-certs', path], text=True)
        certificate, schemes = signing.parse_verification(log)
        if certificate != pins[role]:
            raise ValueError(f'{role} 证书或签名方案不符')
        subprocess.run([tc.zipalign, '-c', '-P', '16', '4', path], check=True)
        components(subprocess.check_output([tc.aapt2, 'dump', 'xmltree', '--file', 'AndroidManifest.xml', path], text=True), role)
        with zipfile.ZipFile(path) as z:
            names = z.namelist()
            libs = {n for n in names if n.endswith('.so') or n.startswith('lib/')}
            if len(set(names)) != len(names) or libs != {'lib/arm64-v8a/' + n for n in LIBS[role]}:
                raise ValueError('重复条目或原生库集合不符')
            has_build_id = False
            for n in names:
                if re.search(r'acceptance|fixture|\.keystore$|\.jks$|\.p12$|\.apk$|\.pem$|\.key$|^/|\.\./', n, re.I):
                    raise ValueError('混入测试、密钥或异常条目')
                if n.endswith('.dex'):
                    dex = z.read(n)
                    if b'AcceptanceHarness' in dex:
                        raise ValueError('混入验收驱动')
                    has_build_id |= runtime.runtime_build_id(product).encode() + b'\0' in dex
            if role == 'runtime':
                if not has_build_id:
                    raise ValueError('Runtime DEX 缺少版本化身份')
                if properties(z.read('assets/engine-host/acl.properties')) != ACL:
                    raise ValueError('非官方 Chrome ACL')
                runtime.apk_static_checks(path, runtime.cc.UPSTREAM_DIR / 'chromium/src', version=product, aapt2=tc.aapt2)
            else:
                if not z.read('assets/xposed_init').strip():
                    raise ValueError('Loader 缺少 Xposed 入口')
                pin = properties(z.read('assets/engine/host.properties'))
                if pin != {'package': PACKAGES['runtime'], 'action': runtime.read_runtime_const('ACTION'),
                           'signer_sha256': pins['runtime'], 'engine_build_id': runtime.runtime_build_id(product),
                           'protocol_version': str(runtime.read_runtime_int('PROTOCOL_VERSION')),
                           'runtime_sha256': digest(runtime_apk)}:
                    raise ValueError('Loader 与最终 Runtime 绑定不符')
                result['binding'] = pin
            result[role] = dict(meta, bytes=path.stat().st_size, sha256=digest(path), signer_sha256=certificate,
                                schemes=schemes, elf_build_ids={n: elf_id(z, n) for n in sorted(libs)})
    return result
