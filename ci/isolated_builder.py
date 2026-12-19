"""Linux 本机主动拉取式演练。控制端只读取 GitHub，永远不注册 Runner 或接收作业命令。"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import stat
import subprocess
import tempfile

REPO = '100pangci/Chromorph'
WORKFLOW = '.github/workflows/ci.yml'
# 工作流变更时须在受控主机重新审核。
CI_BLOB = '2c69ea857d6b6ad63ecb119ab7948b4143f3b744'


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def api(path):
    return json.loads(subprocess.check_output(
        ['/usr/bin/gh', 'api', '--hostname', 'github.com', f'repos/{REPO}/{path}'],
        cwd='/', timeout=45))


def authorize(run_id, commit):
    require(re.fullmatch('[1-9][0-9]{0,19}', run_id) and re.fullmatch('[0-9a-f]{40}', commit), '无效的运行编号或提交')
    main = api('branches/main')
    rules = {item['type'] for item in api('rules/branches/main')}
    require({'pull_request', 'deletion', 'non_fast_forward'} <= rules, '主分支保护规则不完整')
    require(api(f'contents/{WORKFLOW}?ref={commit}')['sha'] == CI_BLOB, 'CI 工作流内容未经控制端审核')
    workflow = api('actions/workflows/ci.yml')
    run = api(f'actions/runs/{run_id}')
    require(main['protected'] is True and main['commit']['sha'] == commit, '只接受受保护 main 的当前提交')
    require(workflow['state'] == 'active' and workflow['path'] == run['path'] == WORKFLOW
            and run['workflow_id'] == workflow['id'] and str(run['id']) == run_id
            and run['repository']['full_name'] == run['head_repository']['full_name'] == REPO
            and run['event'] == 'push' and run['head_branch'] == 'main' and run['head_sha'] == commit
            and run['status'] == 'completed' and run['conclusion'] == 'success', '拒绝非本仓库 main 的成功 push CI')
    attempt = int(run['run_attempt'])
    jobs = api(f'actions/runs/{run_id}/attempts/{attempt}/jobs')
    expected = {(f'tests (python {py})', (os_name + '-latest',))
                for py in ('3.11', '3.12') for os_name in ('ubuntu', 'windows')}
    actual = {(job['name'], tuple(job['labels'])) for job in jobs['jobs']
              if job['conclusion'] == 'success' and job['head_sha'] == commit}
    require(jobs['total_count'] == len(jobs['jobs']) == 4 and actual == expected, 'CI 矩阵缺项或未通过')
    return attempt


# 固定程序在新的命名空间内运行。先核验检出，再导入构建工具。
GUEST = r'''
import os, socket, subprocess, sys
from pathlib import Path
commit, mode, run_id, nonce = sys.argv[1:]
def git(*args):
    return subprocess.check_output(['git', *args], text=True).strip()
if (set(os.environ) - {'JAVA_HOME','ANDROID_SDK_ROOT','PATH','HOME','USER','PWD','LANG','PYTHONDONTWRITEBYTECODE',
                       'GIT_CONFIG_NOSYSTEM','GIT_TERMINAL_PROMPT','GIT_OPTIONAL_LOCKS','LC_CTYPE'}
    or any(Path(p).exists() for p in ['/home','/run/user','/dev/kvm','/dev/bus/usb','/root'])
    or [name for _, name in socket.if_nameindex()] != ['lo']):
    raise SystemExit('隔离探针失败')
if git('rev-parse','HEAD') != commit or git('status','--porcelain'):
    raise SystemExit('工作区与批准提交不符')
sys.path.insert(0, '/work')
from tools.release import runner
from tools.build.version import load_version
inputs = runner.environment(False)
print('isolated', commit, inputs['cache_key'], 'available_gb', runner.memory_available(), flush=True)
subprocess.run([sys.executable,'tools/sync/verify_upstream.py'], check=True)
subprocess.run([sys.executable,'tools/sync/apply_patches.py','--verify-applied','--stack','chromorph-production'],check=True)
subprocess.run([sys.executable,'tools/sync/gen_provenance.py','--check'],check=True)
if mode == 'probe':
    raise SystemExit(0)
if mode == 'initialize' and (runner.OUT.is_symlink() or runner.OUT.exists()):
    raise SystemExit('首次初始化要求不存在的输出目录')
if mode == 'reuse':
    stamp = runner.OUT / '.chromorph-cache'
    if (runner.OUT.resolve() != runner.OUT or stamp.is_symlink() or not stamp.is_file()
        or stamp.read_text() != inputs['cache_key']):
        raise SystemExit('发行缓存身份不匹配')
cmd = [sys.executable,'-m','tools.release.package','--dry-run','--tag','v'+load_version().version_name,
       '--out','artifacts/isolated-'+run_id+'-'+mode+'-'+nonce]
if mode == 'initialize':
    cmd.append('--isolated-bootstrap')
subprocess.run(cmd,check=True)
if runner.environment(False) != inputs or (runner.OUT / '.chromorph-cache').read_text() != inputs['cache_key']:
    raise SystemExit('缓存身份变化')
'''


def sandbox(project, jdk, sdk, identity, commit, mode, run_id):
    require(mode in {'probe', 'initialize', 'reuse'}, '不支持此任务')
    args = ['/usr/bin/bwrap', '--unshare-user', '--unshare-net', '--unshare-pid', '--unshare-ipc',
            '--unshare-uts', '--disable-userns', '--die-with-parent', '--new-session', '--cap-drop', 'ALL',
            '--clearenv', '--ro-bind', '/usr', '/usr', '--symlink', 'usr/bin', '/bin', '--symlink', 'usr/lib', '/lib',
            '--symlink', 'usr/lib64', '/lib64', '--dev', '/dev', '--proc', '/proc', '--tmpfs', '/tmp', '--dir', '/tmp/home',
            '--ro-bind', '/sys/fs/cgroup', '/sys/fs/cgroup', '--ro-bind', '/etc/ld.so.cache', '/etc/ld.so.cache',
            '--ro-bind', identity/'passwd', '/etc/passwd', '--ro-bind', identity/'group', '/etc/group',
            '--ro-bind', jdk, '/jdk', '--ro-bind', project, '/work']
    if Path('/usr/bin/ld').is_symlink() and Path('/usr/bin/ld').resolve() == Path('/usr/bin/ld.bfd'):
        args.extend(['--symlink', '/usr/bin/ld.bfd', '/etc/alternatives/ld'])
    for rel in ('build-tools/36.0.0', 'platforms/android-36', 'ndk/28.2.13676358'):
        args.extend(['--ro-bind', sdk/rel, '/sdk/'+rel])
    for name in ('upstream', 'builds', 'artifacts'):
        directory = project/name
        require(directory.is_dir() and directory.resolve() == directory, '工作目录必须是独立的真实目录')
        args.extend(['--bind', directory, '/work/'+name])
    env = dict(JAVA_HOME='/jdk', ANDROID_SDK_ROOT='/sdk', PATH='/jdk/bin:/usr/bin', HOME='/tmp/home',
               USER='builder', LANG='C.UTF-8', PYTHONDONTWRITEBYTECODE='1', GIT_CONFIG_NOSYSTEM='1',
               GIT_TERMINAL_PROMPT='0', GIT_OPTIONAL_LOCKS='0')
    for name, value in env.items():
        args.extend(['--setenv', name, value])
    return [*args, '--chdir', '/work', '--', '/usr/bin/python3', '-I', '-c', GUEST, commit, mode, run_id, secrets.token_hex(8)]


def cache_digest(project):
    """只读校验 GN 缓存。包含路径、模式、内容和内部链接，不跟随链接。"""
    base = project/'builds/engine/extension-apk-arm64'
    require(base.resolve(strict=True) == base and base.is_dir(), '缓存目录包含符号链接')
    result = hashlib.sha256()
    for path in sorted(base.rglob('*')):
        mode = path.lstat().st_mode
        if stat.S_ISLNK(mode):
            require(path.resolve(strict=True).is_relative_to(base) and not path.readlink().is_absolute(),
                    '缓存链接越界')
            content = str(path.readlink())
        elif stat.S_ISREG(mode):
            with path.open('rb') as stream:
                content = hashlib.file_digest(stream, 'sha256').hexdigest()
        else:
            require(stat.S_ISDIR(mode), '缓存中有特殊文件')
            content = ''
        result.update(json.dumps([str(path.relative_to(base)), mode, content]).encode() + b'\n')
    return result.hexdigest()


def check_receipt(project, receipt, commit, trusted_digest):
    require(receipt.is_file() and not receipt.is_symlink(), '缺少控制端的完整初始化记录')
    raw = receipt.read_bytes()
    require(hashlib.sha256(raw).hexdigest() == trusted_digest, '控制端记录与独立保管的摘要不符')
    previous = json.loads(raw)
    require(previous.get('commit') == commit and previous.get('workflow') == CI_BLOB,
            '初始化记录与批准提交不符')
    require(previous.get('cache') == cache_digest(project), '缓存内容与控制端记录不符')


def main():
    import fcntl
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=['probe', 'initialize', 'reuse'])
    parser.add_argument('--receipt-sha256', help='通过独立可信渠道取得的控制端记录摘要')
    parser.add_argument('--run', required=True)
    parser.add_argument('--commit', required=True)
    parser.add_argument('--root', required=True, type=Path)
    args = parser.parse_args()
    root = args.root.resolve(strict=True)
    require(root.stat().st_uid == os.getuid() and not root.stat().st_mode & 0o077, '专用目录必须私有')
    project = root/'project'
    require(project.resolve(strict=True) == project and not Path(__file__).resolve().is_relative_to(project),
            '控制器必须位于专用检出之外')
    jdk = Path(os.environ['JAVA_HOME']).resolve(strict=True)
    sdk = Path(os.environ['ANDROID_SDK_ROOT']).resolve(strict=True)
    require((jdk/'bin/javac').is_file() and (sdk/'platforms/android-36/android.jar').is_file(), '工具链路径无效')
    os.umask(0o077)
    with (root/'builder.lock').open('a') as lock, tempfile.TemporaryDirectory(dir=root) as folder:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        attempt = authorize(args.run, args.commit)
        # 成功凭据只存在于沙箱以外。首次信任必须从空目录产生，失败绝不沿用旧凭据。
        receipt = root/'verified-run.json'
        if args.mode == 'initialize':
            require(not receipt.exists() and not any((project/'builds').iterdir()), '仅允许空构建目录初始化')
        if args.mode == 'reuse':
            check_receipt(project, receipt, args.commit, args.receipt_sha256)
        identity = Path(folder)
        (identity/'passwd').write_text(f'builder:x:{os.getuid()}:{os.getgid()}:builder:/tmp/home:/bin/bash\n')
        (identity/'group').write_text(f'builder:x:{os.getgid()}:\n')
        cmd = sandbox(project, jdk, sdk, identity, args.commit, args.mode, args.run)
        if args.mode == 'reuse':
            receipt.rename(root/('previous-'+secrets.token_hex(8)+'.json'))
        try:
            subprocess.run(['/usr/bin/systemd-run', '--user', '--wait', '--pipe', '--collect', '--quiet',
                            '-p', 'RuntimeMaxSec=12h', '-p', 'TasksMax=1600', '-p', 'Nice=12',
                            '-p', 'MemoryMax=16G', '-p', 'MemorySwapMax=0', '-p', 'CPUQuota=650%', *cmd],
                           cwd='/', stdin=subprocess.DEVNULL, check=True)
            digest = cache_digest(project) if args.mode != 'probe' else None
            require(authorize(args.run, args.commit) == attempt, '运行期间 CI 已变化')
            if args.mode != 'probe':
                record = dict(commit=args.commit, run=args.run, attempt=attempt, mode=args.mode,
                              workflow=CI_BLOB, cache=digest)
                proof = identity/'receipt'
                proof.write_text(json.dumps(record) + '\n')
                proof.replace(receipt)
                print('控制端记录 SHA-256', hashlib.sha256(receipt.read_bytes()).hexdigest())
        except BaseException:
            if args.mode != 'probe' and not receipt.exists():
                # 整体移出可挂载范围，不能复用只通过内部检查的缓存。
                failed = Path(tempfile.mkdtemp(prefix='failed-', dir=root))
                (project/'builds').rename(failed/'builds')
                (project/'builds').mkdir()
            raise
        print('已复核', args.mode, args.commit, args.run, attempt)


if __name__ == '__main__':
    main()
