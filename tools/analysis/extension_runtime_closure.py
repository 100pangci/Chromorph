#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""记录扩展运行时与参考 Chromium 的构建闭包及链接证据。"""

from __future__ import annotations

import argparse
import gzip
import json
import re
import subprocess
from pathlib import Path


REFERENCE_ROOTS = (
    "//chrome/android:chrome_public_apk",
    "//chrome/android:libchrome",
    "//engine:cem_engine",
    "//content/shell:content_shell_lib",
)
RUNTIME_ROOT = "//engine/extension_runtime:runtime_artifacts"
POLICY = Path(__file__).with_name("extension_runtime_dependencies.json")
PRODUCT_LABEL = re.compile(r"^//(?:chrome/(?:android|browser)|content/shell)(?:[/:])|^//engine/chromium:")
LOADED_SECTION = re.compile(r"^\.(?:text|rodata|data|bss|tdata|tbss|init_array|fini_array|eh_frame)(?:\.|$)")


def load_gn(path: Path) -> dict:
    # GN 在 JSON 前可能打印未使用参数的诊断。
    with path.open(encoding="utf-8") as source:
        for line in source:
            if line.strip() == "{":
                result = json.loads(line + source.read())
                break
        else:
            raise ValueError(f"找不到 GN JSON：{path}")
    if not result:
        raise ValueError(f"GN 图为空：{path}")
    return result


def closure(graph: dict, roots: tuple[str, ...]) -> set[str]:
    seen: set[str] = set()
    pending = list(roots)
    while pending:
        target = pending.pop()
        if target in seen:
            continue
        if target not in graph:
            raise ValueError(f"GN 图缺少目标 {target}")
        seen.add(target)
        pending.extend(graph[target].get("deps", ()))
    return seen


def elf_info(path: Path) -> dict:
    output = subprocess.check_output(["readelf", "-W", "-hnd", path], text=True,
                                     env={"LC_ALL": "C"})
    identity = re.search(r"Build ID: (\w+)", output)
    machine = re.search(r"Machine:\s*(.+)", output)
    if identity is None or machine is None:
        raise ValueError(f"ELF 缺少机器类型或 Build ID：{path}")
    return {
        "name": path.name,
        "build_id": identity.group(1),
        "machine": machine.group(1),
        "size_bytes": path.stat().st_size,
        "dt_needed": re.findall(r"\(NEEDED\).*?\[([^\]]+)\]", output),
    }


def linker_inputs(path: Path) -> set[str]:
    lines = path.read_text(encoding="utf-8").splitlines()
    if len(lines) < 3 or not lines[1].startswith(("  input: solink", "  input: link")):
        raise ValueError(f"预期 Ninja 链接节点查询：{path}")
    return {
        match.group(1)
        for line in lines[2:lines.index("  outputs:")]
        if (match := re.fullmatch(r"    (obj/\S+\.(?:o|a))", line))
    }


def map_inputs(path: Path) -> set[str]:
    with gzip.open(path, "rt", encoding="utf-8") as source:
        return {
            match.group(1)
            for line in source
            if (match := re.search(r"\s(obj/\S+?):\((\.[^)]+)\)", line))
            and LOADED_SECTION.match(match.group(2))
        }


def compile_outputs(path: Path) -> set[str]:
    return {entry["output"] for entry in json.loads(path.read_bytes())}


def selected_prefixes(paths: set[str], prefixes: list[str]) -> dict[str, int]:
    return {prefix: sum(path.startswith(prefix) for path in paths) for prefix in prefixes}


def selected_symbols(path: Path, names: set[str]) -> list[str]:
    with path.open(encoding="utf-8") as source:
        for line in source:
            for name in tuple(names):
                if name in line:
                    names.remove(name)
            if not names:
                break
    return sorted(names)


def graph_index(graph: dict, roots: tuple[str, ...]) -> dict:
    return {
        name: {"type": graph[name]["type"], "direct_dependencies": graph[name].get("deps", [])}
        for name in sorted(closure(graph, roots))
    }


def write_json(path: Path, data: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ("reference-gn", "runtime-gn", "reference-ninja", "runtime-ninja",
                "reference-compdb", "runtime-compdb", "reference-elf", "runtime-elf",
                "reference-symbols", "runtime-map", "output", "summary"):
        parser.add_argument(f"--{key}", type=Path, required=True)
    args = parser.parse_args(argv)

    reference = load_gn(args.reference_gn)
    runtime = load_gn(args.runtime_gn)
    production = closure(runtime, (RUNTIME_ROOT,))
    package = closure(reference, (REFERENCE_ROOTS[0],))
    chrome = closure(reference, (REFERENCE_ROOTS[1],))
    products = sorted(filter(PRODUCT_LABEL.match, production))

    ref_link = linker_inputs(args.reference_ninja)
    runtime_link = linker_inputs(args.runtime_ninja)
    ref_compiled = compile_outputs(args.reference_compdb)
    runtime_compiled = compile_outputs(args.runtime_compdb)
    retained_objects = map_inputs(args.runtime_map)

    policy = json.loads(POLICY.read_bytes())
    symbol_names = set().union(*(row.get("symbols", []) for row in policy))
    ref_missing = set(selected_symbols(args.reference_symbols, symbol_names.copy()))
    with gzip.open(args.runtime_map, "rt", encoding="utf-8") as source:
        runtime_symbols = {name for line in source for name in symbol_names if name in line}

    rows = {}
    for row in policy:
        target = row["target"]
        prefixes = row.get("object_prefixes", [])
        symbols = row.get("symbols", [])
        rows[target] = {
            **row,
            "in_reference_apk": target in package,
            "in_reference_native": target in chrome,
            "in_production_runtime": target in production,
            "direct_dependencies": reference[target].get("deps", []),
            "transitive_count": len(closure(reference, (target,))) - 1,
            "reference_native_inputs": selected_prefixes(ref_link, prefixes),
            "reference_compile_outputs": selected_prefixes(ref_compiled, prefixes),
            "reference_elf_symbols": [name for name in symbols if name not in ref_missing],
            "production_native_inputs": selected_prefixes(runtime_link, prefixes),
            "production_compile_outputs": selected_prefixes(runtime_compiled, prefixes),
            "production_retained_map_inputs": selected_prefixes(retained_objects, prefixes),
            "production_map_symbols": [name for name in symbols if name in runtime_symbols],
        }

    overview = {
        "schema_version": 1,
        "scope": "manifest_core_foundation",
        "reference_roots": {name: len(closure(reference, (name,))) - 1
                            for name in REFERENCE_ROOTS},
        "production_root": RUNTIME_ROOT,
        "production_transitive_count": len(production) - 1,
        "production_browser_product_targets": products,
        "reference_elf": elf_info(args.reference_elf),
        "production_elf": elf_info(args.runtime_elf),
        "counts": {
            "reference_explicit_native_link_inputs": len(ref_link),
            "production_explicit_native_link_inputs": len(runtime_link),
            "production_retained_map_inputs": len(retained_objects),
            "classified_targets": len(rows),
        },
        "dependencies": rows,
    }
    compact = {key: value for key, value in overview.items() if key != "dependencies"}
    compact["dependencies"] = {
        key: {name: detail for name, detail in row.items() if name != "direct_dependencies"}
        for key, row in rows.items()
    }
    write_json(args.summary, compact)
    write_json(args.output, {
        **overview,
        "reference_graph": graph_index(reference, (*REFERENCE_ROOTS, *rows)),
        "production_graph": graph_index(runtime, (RUNTIME_ROOT,)),
    })
    if products:
        parser.exit(1, "生产依赖闭包包含完整浏览器产品目标，详见报告。\n")
    print(f"已记录 {len(rows)} 个分类目标、{len(production) - 1} 个生产传递依赖。")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
