"""本地初始化唯一的发行证书。禁止覆盖既有密钥或已登记的证书。"""
import argparse
import getpass
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile

from tools.lib import cem_common as cc

DIRECTORY = Path.home() / '.local/share/chromorph/signing'
STORE = DIRECTORY / 'chromorph-release.p12'
PINS = cc.REPO_ROOT / 'release-certificates.json'
ALIAS = 'chromorph-release'


def prompt(message, gui):
    if gui:
        result = subprocess.run(['kdialog', '--title', 'Chromorph · 正式签名初始化', '--password', message],
                                stdout=subprocess.PIPE, text=True, check=False)
        if result.returncode:
            raise SystemExit('已取消，未生成密钥')
        return result.stdout.removesuffix('\n')
    if not sys.stdin.isatty():
        raise SystemExit('需要交互终端或 --gui；禁止管道传递密码')
    return getpass.getpass(message + '：')


def initialize(gui):
    os.umask(0o077)
    unregistered = {'runtime': None, 'loader': None}
    if json.loads(PINS.read_bytes()) != unregistered or STORE.exists() or STORE.is_symlink():
        raise SystemExit('已有密钥或已登记证书，拒绝覆盖。请按 SIGNING.md 恢复。')
    if DIRECTORY.resolve().is_relative_to(cc.REPO_ROOT) or DIRECTORY.is_symlink():
        raise SystemExit('密钥必须位于仓库外的私有目录')
    password = prompt('请设置正式发行密钥密码（至少 10 个可打印 ASCII 字符，先保存到密码管理器）', gui)
    if len(password) < 10 or not password.isascii() or not password.isprintable():
        raise SystemExit('PKCS12 需要至少 10 个可打印 ASCII 字符，请重新运行')
    if password != prompt('请再次输入同一密码，确认生成正式发行密钥', gui):
        raise SystemExit('密码不一致，未生成密钥')
    DIRECTORY.mkdir(parents=True, exist_ok=True, mode=0o700)
    if DIRECTORY.stat().st_uid != os.getuid() or DIRECTORY.stat().st_mode & 0o077:
        raise SystemExit('密钥目录必须仅由当前用户访问')
    with tempfile.TemporaryDirectory(dir=DIRECTORY) as tmp:
        path = Path(tmp) / STORE.name
        env = {'PATH': '/usr/bin:/bin', 'CHROMORPH_INIT_PASS': password, 'LC_ALL': 'C'}
        def keytool(action, *args):
            return subprocess.check_output([cc.java_tool('keytool'), action, '-alias', ALIAS,
                '-keystore', path, '-storetype', 'PKCS12', '-storepass:env', 'CHROMORPH_INIT_PASS', *args],
                env=env, stdin=subprocess.DEVNULL, timeout=120)
        keytool('-genkeypair', '-keyalg', 'RSA', '-keysize', '4096', '-validity', '12000',
                '-keypass:env', 'CHROMORPH_INIT_PASS', '-dname', 'CN=Chromorph Release,O=Chromorph')
        cert = keytool('-exportcert')
        if not cert or cert[0] != 0x30:
            raise SystemExit('无法导出 DER 证书')
        fingerprint = hashlib.sha256(cert).hexdigest()
        path.chmod(0o600)
        os.link(path, STORE)  # 同一文件系统；存在时原子失败，永不替换旧密钥。
    print('正式密钥已生成，请立即离线备份。证书 SHA-256：', fingerprint, flush=True)
    if json.loads(PINS.read_bytes()) != unregistered:
        raise SystemExit('证书登记文件已变化，请人工复核；不要重新生成密钥')
    with tempfile.NamedTemporaryFile('w', dir=PINS.parent, delete=False) as f:
        json.dump(dict.fromkeys(unregistered, fingerprint), f, indent=2)
        f.write('\n')
    os.replace(f.name, PINS)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--gui', action='store_true')
    initialize(parser.parse_args().gui)
