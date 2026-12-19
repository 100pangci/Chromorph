#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""采集 G4 扩展运行时 APK 的结构、签名、ELF 与 GN 闭包静态证据。"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import struct
import subprocess
import sys
import zipfile
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_APK = REPO_ROOT / "builds/engine/extension-apk-arm64/apks/ChromorphExtensionRuntime.apk"
DEFAULT_SO = REPO_ROOT / "builds/engine/extension-apk-arm64/libchromorph_extension_runtime_apk.so"
DEFAULT_UNSTRIPPED_SO = (REPO_ROOT / "builds/engine/extension-apk-arm64/lib.unstripped/"
                         "libchromorph_extension_runtime_apk.so")
DEFAULT_DEPS = REPO_ROOT / "builds/engine/extension-apk-arm64/gn-deps-all.json"
DEFAULT_JNI = (REPO_ROOT / "builds/engine/extension-apk-arm64/gen/engine/extension_apk/"
               "libchromorph_extension_runtime_apk__jni_registration.srcjar")
GN_ROOT = "//engine/extension_apk:chromorph_extension_runtime_apk"
PRODUCT_LABEL = re.compile(
    r"^//(?:chrome/(?:android|browser)|content/shell)(?:[/:])|^//engine/chromium:")
KEY_TARGETS = (
    "//extensions/browser:browser",
    "//extensions/common:common",
    "//extensions/renderer:renderer",
    "//content/public/app:app",
    "//content/public/renderer:renderer",
    "//third_party/blink/public:blink",
    # CRX3 installs run SandboxedUnpacker in the utility process; the runtime
    # must link the real unzip service implementation, not only its Mojo
    # interfaces.
    "//components/services/unzip:lib",
)
EXPECTED_JNI_METHODS = (
    "ExtensionRuntimeService_nativeStart",
    "ExtensionRuntimeService_nativeStatus",
    "ExtensionRuntimeService_nativeStop",
    "ExtensionRuntimeService_nativeListExtensions",
    "ExtensionRuntimeService_nativeGetExtension",
    "ExtensionRuntimeService_nativeManagementState",
    "ExtensionRuntimeService_nativeInstallUnpacked",
    "ExtensionRuntimeService_nativeInstallCrx",
    "ExtensionRuntimeService_nativeUninstall",
    "ExtensionRuntimeService_nativeSetEnabled",
    "ExtensionRuntimeService_nativeReload",
    "ExtensionRuntimeService_nativeStorage",
    "ExtensionRuntimeService_nativeAction",
    "ExtensionRuntimeService_nativeDispatchEvent",
    "ExtensionRuntimeService_nativeBroadcastEvent",
    "ExtensionRuntimeService_nativeRuntimeMessage",
    "ExtensionRuntimeService_nativeDnrEvaluate",
)
AAPT2 = (REPO_ROOT / "upstream/chromium/src/third_party/android_sdk/public"
         "/build-tools/37.0.0/aapt2")
APKSIGNER = Path.home() / "Android/Sdk/build-tools/37.0.0/apksigner"
LLVM_NM = (REPO_ROOT / "upstream/chromium/src/third_party/llvm-build/Release+Asserts"
           "/bin/llvm-nm")
CHROME_PRODUCT_SYMBOLS = (
    "ChromeBrowserMainParts",
    "ChromeContentBrowserClient",
    "ProfileImpl",
    "BrowserProcessImpl",
    "ChromeExtensionsBrowserClient",
)
RUNTIME_SYMBOLS = (
    "ChromorphExtensionsBrowserClient",
    "ExtensionBrowserClient",
    "ExtensionRegistrar",
    "CoreExtensionsRendererAPIProvider",
    "ExtensionsRendererClient",
)


def normalize(label: str) -> str:
    return label.split("(", 1)[0]


def badging(apk: Path) -> dict:
    if not AAPT2.is_file():
        return {"available": False}
    output = subprocess.run(
        [str(AAPT2), "dump", "badging", str(apk)],
        capture_output=True, text=True, timeout=120, check=True,
    ).stdout
    package = version_name = platform_build = None
    min_sdk = target_sdk = None
    launchable = []
    debuggable = False
    for line in output.splitlines():
        if line.startswith("package:"):
            package = re.search(r"name='([^']+)'", line)
            version_name = re.search(r"versionName='([^']+)'", line)
            platform_build = re.search(r"platformBuildVersionName='([^']+)'", line)
        elif line.startswith("minSdkVersion:"):
            min_sdk = line.split(":", 1)[1].strip().strip("'")
        elif line.startswith("targetSdkVersion:"):
            target_sdk = line.split(":", 1)[1].strip().strip("'")
        elif line.startswith("launchable-activity:"):
            launchable.append(line)
        elif line.startswith("application-debuggable"):
            debuggable = True
    return {
        "available": True,
        "package": package.group(1) if package else None,
        "version_name": version_name.group(1) if version_name else None,
        "platform_build_version": platform_build.group(1) if platform_build else None,
        "min_sdk": min_sdk,
        "target_sdk": target_sdk,
        "launchable_activities": launchable,
        "debuggable": debuggable,
    }


def manifest_tree(apk: Path) -> dict:
    if not AAPT2.is_file():
        return {"available": False}
    output = subprocess.run(
        [str(AAPT2), "dump", "xmltree", "--file", "AndroidManifest.xml", str(apk)],
        capture_output=True, text=True, timeout=120, check=True,
    ).stdout
    return {
        "available": True,
        "application_class": ("org.chromorph.extension_runtime.ExtensionRuntimeApplication"
                              in output),
        "service_component": (
            "org.chromorph.extension_runtime.ExtensionRuntimeService" in output),
        "service_exported": "exported(0x01010010)=true" in output,
        "foreground_service_type": "foregroundServiceType(0x01010599)" in output,
        "extract_native_libs_false": "extractNativeLibs(0x010104ea)=false" in output,
        "no_activity": "\n        E: activity" not in output
        and "\n      E: activity" not in output,
    }


def local_data_offset(apk: Path, item: zipfile.ZipInfo) -> int:
    with apk.open("rb") as source:
        source.seek(item.header_offset)
        header = source.read(30)
    fields = struct.unpack("<IHHHHHIIIHH", header)
    return item.header_offset + 30 + fields[9] + fields[10]


def language_defaults(apk: Path, out: Path) -> dict[str, bool]:
    """Compare the packaged defaults with GRIT output from this exact build."""
    sys.path.insert(0, str(REPO_ROOT / "upstream/chromium/src/tools/grit"))
    try:
        from grit.format.data_pack import ReadDataPackFromString
    finally:
        sys.path.pop(0)
    generated = out / "gen/components/strings"
    header = (generated / "grit/components_locale_settings.h").read_text(encoding="utf-8")
    [value] = re.findall(r"^#define IDS_ACCEPT_LANGUAGES (\d+)$", header, re.M)
    resource_id = int(value)
    checked = {}
    with zipfile.ZipFile(apk) as archive:
        for locale in ("en-US", "zh-CN", "zh-TW"):
            name = ("chromorph_extension_runtime" if locale == "en-US"
                    else f"chromorph_strings_{locale}")
            source = generated / f"components_locale_settings_{locale}.pak"
            original = ReadDataPackFromString(source.read_bytes())
            expected = original.resources.get(resource_id)
            entry = f"assets/{name}.pak"
            checked[locale] = False
            if expected and entry in archive.namelist():
                pack = ReadDataPackFromString(archive.read(entry))
                checked[locale] = (pack.encoding == original.encoding and
                                   pack.resources.get(resource_id) == expected)
    return checked


def apk_layout(apk: Path) -> dict:
    with zipfile.ZipFile(apk) as archive:
        entries = archive.infolist()
        dex = [{"name": item.filename, "size": item.file_size}
               for item in entries if item.filename.endswith(".dex")]
        libraries = [{"name": item.filename, "size": item.file_size,
                      "stored": item.compress_type == zipfile.ZIP_STORED,
                      "data_offset": local_data_offset(apk, item)}
                     for item in entries if item.filename.endswith(".so")]
        for library in libraries:
            library["sixteen_kb_aligned"] = library["data_offset"] % 16384 == 0
        assets = {name: any(item.filename == name for item in entries)
                  for name in ("assets/chromorph_extension_runtime.pak",
                               "assets/icudtl.dat",
                               "assets/snapshot_blob_64.bin")}
        java_classes = {}
        if dex:
            payload = b"".join(archive.read(item["name"]) for item in dex)
            for name in ("ExtensionRuntimeService", "ExtensionRuntimeApplication"):
                java_classes[name] = (
                    f"Lorg/chromorph/extension_runtime/{name};".encode() in payload)
            java_classes["J.N"] = b"LJ/N;" in payload
    return {
        "entries": len(entries),
        "dex": dex,
        "libraries": libraries,
        "assets": assets,
        "java_classes": java_classes,
    }


def signature(apk: Path) -> dict:
    if not APKSIGNER.is_file():
        return {"available": False}
    result = subprocess.run(
        [str(APKSIGNER), "verify", "--verbose", "--print-certs", str(apk)],
        capture_output=True, text=True, timeout=180, check=False,
    )
    text = result.stdout + result.stderr
    schemes = {}
    for scheme in ("v1", "v2", "v3", "v3.1", "v3.2", "v4"):
        match = re.search(rf"Verified using {re.escape(scheme)} scheme.*: (true|false)", text)
        schemes[scheme] = match.group(1) == "true" if match else None
    digest = re.search(r"certificate SHA-256 digest: (\w+)", text)
    return {
        "available": True,
        "exit_code": result.returncode,
        "schemes": schemes,
        "signer_count": len(re.findall(r"Signer #\d+ certificate DN:", text))
                            or len(re.findall(r"V2 Signer: certificate DN:", text)),
        "certificate_sha256": digest.group(1) if digest else None,
    }


def elf_evidence(so: Path) -> dict:
    headers = subprocess.run(
        ["readelf", "-W", "-hnd", str(so)],
        capture_output=True, text=True, timeout=120, check=True,
        env={"LC_ALL": "C"},
    ).stdout
    symbols = subprocess.run(
        ["readelf", "-W", "--dyn-syms", str(so)],
        capture_output=True, text=True, timeout=120, check=True,
        env={"LC_ALL": "C"},
    ).stdout
    segments = subprocess.run(
        ["readelf", "-W", "-l", str(so)],
        capture_output=True, text=True, timeout=120, check=True,
        env={"LC_ALL": "C"},
    ).stdout
    build_id = re.search(r"Build ID: (\w+)", headers)
    machine = re.search(r"Machine:\s*(.+)", headers)
    exported = set(re.findall(r"\b(Java_J_N_[A-Z]+|JNI_OnLoad)\b", symbols))
    alignments = [int(value, 16) for value in
                  re.findall(r"^\s*LOAD\s+.*?\s(0x[0-9a-fA-F]+)\s*$",
                             segments, re.MULTILINE)]
    return {
        "name": so.name,
        "build_id": build_id.group(1) if build_id else None,
        "machine": machine.group(1).strip() if machine else None,
        "size_bytes": so.stat().st_size,
        "dt_needed": re.findall(r"\(NEEDED\).*?\[([^\]]+)\]", headers),
        "load_alignments": alignments,
        "sixteen_kb_aligned": bool(alignments) and min(alignments) >= 0x4000,
        "exports": sorted(exported),
        "jni_onload": "JNI_OnLoad" in exported,
        "muxed_entrypoints": {name: name in exported
                              for name in ("Java_J_N_O", "Java_J_N_OI")},
    }


def jni_registration(srcjar: Path) -> dict:
    if not srcjar.is_file():
        return {"available": False}
    with zipfile.ZipFile(srcjar) as archive:
        gen_jni = archive.read("org/jni_zero/GEN_JNI.java").decode("utf-8")
        java = archive.read("J/N.java").decode("utf-8")
    return {
        "available": True,
        "java_mux_class": "package J;" in java,
        "service_methods": {name: name in gen_jni for name in EXPECTED_JNI_METHODS},
    }


def symbol_evidence(so: Path) -> dict:
    if not so.is_file() or not LLVM_NM.is_file():
        return {"available": False}
    output = subprocess.run(
        [str(LLVM_NM), "-C", "--defined-only", str(so)],
        capture_output=True, text=True, timeout=900, check=True,
    ).stdout
    return {
        "available": True,
        "defined_symbols": len(output.splitlines()),
        "product_symbol_hits": {name: output.count(name)
                                for name in CHROME_PRODUCT_SYMBOLS},
        "runtime_symbol_hits": {name: output.count(name)
                                for name in RUNTIME_SYMBOLS},
    }


def gn_closure(path: Path) -> dict:
    graph = json.loads(path.read_text(encoding="utf-8"))
    if GN_ROOT not in graph:
        raise ValueError(f"GN 依赖文件缺少根目标 {GN_ROOT}")
    edges = graph[GN_ROOT]["deps"]
    unique = sorted({normalize(edge) for edge in edges})
    return {
        "root": GN_ROOT,
        "dependency_edges": len(edges),
        "unique_targets": len(unique),
        "browser_product_targets": [name for name in unique if PRODUCT_LABEL.match(name)],
        "key_targets": {name: name in unique for name in KEY_TARGETS},
    }


def optimized_layout(layout: dict, apk_size: int) -> bool:
    # Observed ARM64 pre-R8 artifact c6873d2. Keep a measurable guard
    # against silently packaging the unoptimized multidex closure again.
    dex = layout["dex"]
    if not (len(dex) == 1 and dex[0]["name"] == "classes.dex" and
            0 < dex[0]["size"] < 23_139_012 and 0 < apk_size < 213_202_627):
        return False
    # Same-ABI comparison with the pre-9.7 production pair. Track the ELF
    # independently so a smaller resource pack cannot mask a native regression.
    for lib in layout.get("libraries", []):
        if lib["name"].startswith("lib/arm64-v8a/") and (
                apk_size >= 190_743_936 or not 0 < lib["size"] < 177_343_048):
            return False
    return True


def display_path(path: Path) -> str:
    try:
        return str(path.resolve().relative_to(REPO_ROOT))
    except ValueError:
        return str(path)


def sha256(path: Path) -> str:
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", type=Path, default=DEFAULT_APK)
    parser.add_argument("--so", type=Path, default=DEFAULT_SO)
    parser.add_argument("--unstripped-so", type=Path, default=DEFAULT_UNSTRIPPED_SO)
    parser.add_argument("--gn-deps", type=Path, default=DEFAULT_DEPS)
    parser.add_argument("--jni-srcjar", type=Path, default=DEFAULT_JNI)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--scope", default="g4_extension_runtime_apk_static",
                        help="证据 scope；G5 起可写 g5_extension_runtime_apk_static")
    args = parser.parse_args(argv)

    for path in (args.apk, args.so):
        if not path.is_file():
            parser.error(f"缺少文件 {path}")

    report = {
        "schema_version": 1,
        "scope": args.scope,
        "apk": {
            "path": display_path(args.apk),
            "size": args.apk.stat().st_size,
            "sha256": sha256(args.apk),
        },
        "badging": badging(args.apk),
        "manifest_tree": manifest_tree(args.apk),
        "layout": apk_layout(args.apk),
        "language_defaults": language_defaults(args.apk, args.gn_deps.parent),
        "signature": signature(args.apk),
        "elf": elf_evidence(args.so),
        "symbols": symbol_evidence(args.unstripped_so),
        "jni_registration": jni_registration(args.jni_srcjar),
        "gn_closure": gn_closure(args.gn_deps),
    }
    badging_row = report["badging"]
    report["checks"] = {
        "package": badging_row.get("package") == "org.chromorph.extension_runtime",
        "no_launchable_activity": not badging_row.get("launchable_activities"),
        "service_manifest": report["manifest_tree"]["available"]
        and report["manifest_tree"]["application_class"]
        and report["manifest_tree"]["service_component"]
        and report["manifest_tree"]["service_exported"]
        and report["manifest_tree"]["foreground_service_type"]
        and report["manifest_tree"]["extract_native_libs_false"]
        and report["manifest_tree"]["no_activity"],
        "single_arm64_library": len(report["layout"]["libraries"]) == 1
        and all(item["stored"] and item["sixteen_kb_aligned"]
                for item in report["layout"]["libraries"]),
        "assets": all(report["layout"]["assets"].values()),
        "localized_accept_languages": all(report["language_defaults"].values()),
        "java_classes": all(report["layout"]["java_classes"].values()),
        "optimized_apk_layout": optimized_layout(report["layout"], report["apk"]["size"]),
        "signature_v2": report["signature"].get("schemes", {}).get("v2") is True,
        "elf_identity": report["elf"]["build_id"] is not None,
        "sixteen_kb_aligned": report["elf"]["sixteen_kb_aligned"],
        "jni_onload": report["elf"]["jni_onload"],
        "jni_service_methods": all(report["jni_registration"]["service_methods"].values()),
        "no_chrome_product_symbols": report["symbols"]["available"]
        and not any(report["symbols"]["product_symbol_hits"].values()),
        "runtime_symbols_present": report["symbols"]["available"]
        and all(report["symbols"]["runtime_symbol_hits"].values()),
        "no_browser_product_targets": not report["gn_closure"]["browser_product_targets"],
        "key_targets": all(report["gn_closure"]["key_targets"].values()),
    }
    report["passed"] = all(report["checks"].values())
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n",
                           encoding="utf-8")
    failed = [name for name, ok in report["checks"].items() if not ok]
    print(f"APK 静态证据已写入 {args.output}，检查 {len(report['checks']) - len(failed)}"
          f"/{len(report['checks'])} 通过")
    for name in failed:
        print(f"  未通过: {name}")
    return int(bool(failed))


if __name__ == "__main__":
    raise SystemExit(main())
