#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Measure production APK entries, ELF sections, GN deps and LLD input sections."""
import argparse
from collections import Counter
import gzip
import hashlib
import json
from pathlib import Path
import re
import struct
import zipfile


def group(path):
    if path.endswith('.so'):
        return 'native'
    if path.endswith('.dex'):
        return 'dex'
    if path.endswith('.pak'):
        return 'pak'
    if path.endswith('icudtl.dat'):
        return 'icu'
    if path.startswith('res/') or path == 'resources.arsc':
        return 'android_resources'
    return 'other'


def elf(blob):
    if blob[:6] != b'\x7fELF\x02\x01' or struct.unpack_from('<H', blob, 18)[0] != 183:
        raise ValueError('requires an arm64 ELF64 shared object')
    offset, = struct.unpack_from('<Q', blob, 40)
    stride, count, strings = struct.unpack_from('<HHH', blob, 58)
    if stride != 64 or strings >= count or offset + count * stride > len(blob):
        raise ValueError('invalid section table')
    headers = [struct.unpack_from('<II4QII2Q', blob, offset + i * stride) for i in range(count)]
    start, length = headers[strings][4:6]
    table = blob[start:start + length]
    sections, symbols = {}, {}
    for h in headers[1:]:
        name = table[h[0]:table.index(b'\0', h[0])].decode()
        if h[1] != 8:  # NOBITS contributes to virtual memory only
            sections[name] = h[5]
        if h[1] in (2, 11):
            symbols[name] = h[5] // h[9]
    return dict(sections=sections, symbol_table_entries=symbols,
                sha256=hashlib.sha256(blob).hexdigest())


def apk_report(path):
    sizes, unpacked, dex, packs, native = Counter(), Counter(), {}, {}, {}
    with zipfile.ZipFile(path) as z:
        for item in z.infolist():
            name = item.filename
            kind = group(name)
            sizes[kind] += item.compress_size
            unpacked[kind] += item.file_size
            if kind == 'native':
                native[name] = elf(z.read(item))
            if kind == 'dex':
                with z.open(item) as source:
                    hdr = source.read(112)
                if not hdr.startswith(b'dex\n'):
                    raise ValueError('invalid DEX')
                dex[name] = dict(method_ids=struct.unpack_from('<I', hdr, 88)[0],
                                 class_defs=struct.unpack_from('<I', hdr, 96)[0])
            if kind == 'pak':
                packs[name] = item.file_size
    if len(native) != 1 or not dex:
        raise ValueError('unexpected production layout')
    total = path.stat().st_size
    sizes['container'] = total - sum(sizes.values())
    with path.open('rb') as f:
        digest = hashlib.file_digest(f, 'sha256').hexdigest()
    return dict(bytes=total, sha256=digest, stored_bytes=sizes, unpacked_bytes=unpacked,
                dex=dex, packs=packs, native=native)


def component(path):
    path = path.removeprefix('//').removeprefix('obj/').partition(':')[0]
    return '/'.join(path.split('/')[:2 if path.startswith('third_party/') else 1])


def link_inputs(lines):
    # Count file-backed input sections once. Symbol rows and output section
    # totals overlap them, and mergeable strings can be attributed to LLD.
    components = Counter()
    section = None
    for line in lines:
        cells = line.split(None, 4)
        if len(cells) != 5:
            continue
        item = cells[4].strip()
        if item.startswith('.') and re.fullmatch(r'\.[.\w]+', item):
            section = item
        if (section in ('.text', '.rodata', '.data', '.data.rel.ro') and
                item.startswith('obj/') and ':(' in item):
            components[component(item)] += int(cells[2], 16)
    if not components:
        raise ValueError('no recognized LLD input sections')
    return dict(components.most_common())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apk', type=Path, required=True)
    parser.add_argument('--map', type=Path, required=True)
    parser.add_argument('--deps', type=Path, required=True)
    parser.add_argument('--out', type=Path, required=True)
    args = parser.parse_args()
    report = apk_report(args.apk)
    with gzip.open(args.map, 'rt', encoding='utf8', errors='replace') as f:
        report['mapped_input_bytes'] = link_inputs(f)
    label = '//engine/extension_apk:chromorph_extension_runtime_apk'
    deps = json.loads(args.deps.read_text(encoding='utf8'))[label]['deps']
    report['gn_deps'] = dict(Counter(map(component, deps)).most_common())
    args.out.write_text(json.dumps(report, indent=2) + '\n', encoding='utf8')


if __name__ == '__main__':
    main()
