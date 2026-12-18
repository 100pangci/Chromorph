"""让 Chromium 的 licenses.py 使用与生产架构门禁相同的 GN 根目标。"""
import os
from pathlib import Path
import sys

if __name__ == '__main__':
    gn = Path(__file__).resolve().parents[2] / 'upstream/chromium/src/buildtools/linux64/gn'
    if sys.argv[1] != 'desc':
        raise SystemExit('只允许 gn desc')
    os.execv(gn, [str(gn), 'desc', '--root-target=//engine/extension_apk:chromorph_extension_runtime_apk', *sys.argv[2:]])
