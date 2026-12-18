"""验收证据只记录可公开的环境标识和逐项结论，禁止从历史报告继承通过状态。"""
import re

CASES = '''chrome_start loader_load ipc_auth menu_toolbar native_management crx3_permission
stylus dark_reader coexist popup editor_ime enable_disable_remove manual_update
permission_increase tamper_rejected downgrade_rejected cold_start runtime_recovery
mixed_versions upgrade_data host_resolution_failure browsing_account_sync'''.split()
STATES = {'device_verified', 'partial', 'static', 'untested', 'incompatible'}


def template(tag, hashes):
    return {'schema': 1, 'tag': tag, 'apk_sha256': hashes, 'status': 'untested',
            'environment': {}, 'cases': dict.fromkeys(CASES, 'untested'), 'report': None}


def validate(data, tag, hashes, *, public=False):
    base = template(tag, hashes)
    if set(data) != set(base) or any(data[k] != base[k] for k in ('schema', 'tag', 'apk_sha256')):
        raise ValueError('证据未绑定本次发行双 APK')
    cases = data['cases']
    if set(cases) != set(CASES) or not set(cases.values()) <= STATES:
        raise ValueError('验收项目缺失或状态非法')
    states = set(cases.values())
    expected = ('incompatible' if 'incompatible' in states else
                next(iter(states)) if len(states) == 1 else 'partial')
    if data['status'] != expected or (public and expected != 'device_verified'):
        raise ValueError('真机验收未全部通过或汇总结论不符')
    if data == base:
        return
    patterns = {'android': r'\d+(?:\.\d+)*', 'abi': 'arm64-v8a',
                'chrome': r'\d+\.\d+\.\d+\.\d+', 'chrome_elf_build_id': '[a-f0-9]{16,128}'}
    env = data['environment']
    if set(env) != set(patterns) or not all(re.fullmatch(p, env[k]) for k, p in patterns.items()):
        raise ValueError('缺少真实宿主标识或存在额外设备信息')
    if not re.fullmatch(r'https://github.com/100pangci/Chromorph/blob/[0-9a-f]{40}/artifacts/[A-Za-z0-9_./-]+', data['report'] or '') or '..' in data['report']:
        raise ValueError('必须提供固定提交的脱敏证据链接')
