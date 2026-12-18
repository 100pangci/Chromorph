#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Tests for the unified version file and production APK signing.

Runs without pytest, a device, or Chromium:

    python tests/test_signing.py

The only external tools used are the Android build-tools/JDK already required
by the repository (aapt2, apksigner, zipalign, keytool), all launched through
jrun.run_java so every JVM process tree is reaped.  All keystores and APKs are
created in temporary directories; nothing in the repository is modified.
"""

from __future__ import annotations

import contextlib
import io
import json
import os
import secrets
import shutil
import subprocess
import sys
import tempfile
import traceback
import zipfile
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO_ROOT))

from tools.build import build_extension_apk as be  # noqa: E402
from tools.build import build_module as bm  # noqa: E402
from tools.build import jrun  # noqa: E402
from tools.build import signing  # noqa: E402
from tools.build import version  # noqa: E402
from tools.lib import cem_common as cc  # noqa: E402

PRODUCTION_ENV = (
    signing.ENV_KEYSTORE,
    signing.ENV_KEYSTORE_PASSWORD,
    signing.ENV_KEY_ALIAS,
    signing.ENV_KEY_PASSWORD,
)


@contextlib.contextmanager
def managed_env(values: dict[str, str | None]):
    previous = {key: os.environ.get(key) for key in values}
    try:
        for key, value in values.items():
            if value is None:
                os.environ.pop(key, None)
            else:
                os.environ[key] = value
        yield
    finally:
        for key, value in previous.items():
            if value is None:
                os.environ.pop(key, None)
            else:
                os.environ[key] = value


def assert_raises_cem(callable_, *args, **kwargs) -> cc.CemError:
    try:
        callable_(*args, **kwargs)
    except cc.CemError as exc:
        return exc
    raise AssertionError(
        f"expected CemError from {getattr(callable_, '__name__', callable_)}")


def make_apk(tc, root: Path, *, package: str = "dev.cem.signingtest",
             debuggable: bool = False, version_value: version.BuildVersion,
             align_page_kb: int | None = None) -> Path:
    """Build a minimal real APK with aapt2 for signing tests."""
    root.mkdir(parents=True, exist_ok=True)
    manifest = root / "AndroidManifest.xml"
    debug_attr = '\n        android:debuggable="true"' if debuggable else ""
    manifest.write_text(
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<manifest xmlns:android="http://schemas.android.com/apk/res/android"\n'
        f'    package="{package}">\n'
        '    <application\n'
        f'        android:label="SigningTest"{debug_attr} />\n'
        '</manifest>\n',
        encoding="utf-8",
    )
    raw = root / "raw.apk"
    result = jrun.run_java([
        str(tc.aapt2), "link",
        "-o", str(raw),
        "-I", str(tc.platform_jar),
        "--manifest", str(manifest),
        "--min-sdk-version", "31",
        "--target-sdk-version", "36",
        "--version-code", str(version_value.version_code),
        "--version-name", version_value.version_name,
    ], quiet=True)
    if not result.ok:
        raise cc.CemError(f"aapt2 link failed:\n{result.tail()}")
    if align_page_kb is not None:
        return bm.step_align(tc, root, raw, page_size_kb=align_page_kb)
    return raw


def make_keystore(tc, path: Path, *, alias: str, password: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    result = jrun.run_java([
        str(tc.keytool), "-genkeypair",
        "-keystore", str(path),
        "-alias", alias,
        "-keyalg", "RSA",
        "-keysize", "2048",
        "-validity", "1000",
        "-storepass:env", "TEST_STORE_PASS",
        "-keypass:env", "TEST_KEY_PASS",
        "-dname", "CN=Chromorph Test,O=Chromorph,C=US",
    ], env={
        "TEST_STORE_PASS": password,
        "TEST_KEY_PASS": password,
    }, quiet=True)
    if not result.ok:
        raise cc.CemError(f"keytool genkeypair failed:\n{result.tail()}")


def parse_properties(path: Path) -> dict[str, str]:
    result = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        key, sep, value = line.partition("=")
        if not sep:
            raise AssertionError(f"malformed property line: {line!r}")
        result[key] = value
    return result


# ---------------------------------------------------------------------------
# Tests
# ---------------------------------------------------------------------------


def test_version_file_and_semver_codes() -> None:
    ver = version.load_version()
    assert ver.version_code == version.version_code_for(ver.version_name)
    ver = version.parse_version("0.1.0-alpha.1")
    assert ver.version_code == 524289, ver.version_code
    assert ver.version_code == version.version_code_for(ver.version_name)
    assert ver.stage == "alpha"
    assert ver.prerelease == 1
    assert not ver.is_stable

    ordered = [
        "0.1.0-alpha.1",
        "0.1.0-alpha.2",
        "0.1.0-beta.1",
        "0.1.0-rc.1",
        "0.1.0",
        "0.1.1-alpha.1",
        "0.2.0-alpha.1",
        "1.0.0-alpha.1",
        "1.0.0",
    ]
    codes = [version.version_code_for(name) for name in ordered]
    assert codes == sorted(codes), list(zip(ordered, codes))
    assert len(set(codes)) == len(codes)
    assert all(0 < code <= version.ANDROID_MAX_VERSION_CODE for code in codes)
    stable = version.parse_version("1.0.0")
    assert stable.stage == "stable" and stable.is_stable
    assert stable.version_code == version.version_code_for("1.0.0")

    invalid_names = [
        "0.1",
        "01.0.0",
        "0.1.0-alpha",
        "0.1.0-alpha.0",
        "0.1.0-alpha.01",
        "0.1.0-dev.1",
        "0.1.0-stable",
        "31.0.0",
        "0.128.0",
        "0.0.1024",
        "0.1.0-alpha.128",
        "0.1.0+meta",
        "v0.1.0",
    ]
    for name in invalid_names:
        assert_raises_cem(version.version_code_for, name)

    with tempfile.TemporaryDirectory(prefix="chromorph-version-") as tmp:
        root = Path(tmp)
        valid = {"schema_version": 1, "version_name": "0.1.0-alpha.1",
                 "version_code": 524289}
        mismatch = root / "mismatch.json"
        mismatch.write_text(json.dumps({**valid, "version_code": 1}),
                            encoding="utf-8")
        assert_raises_cem(version.load_version, mismatch)

        unknown = root / "unknown.json"
        unknown.write_text(json.dumps({**valid, "extra": True}),
                           encoding="utf-8")
        assert_raises_cem(version.load_version, unknown)

        missing = root / "missing.json"
        missing.write_text(json.dumps({"schema_version": 1,
                                       "version_name": "0.1.0-alpha.1"}),
                           encoding="utf-8")
        assert_raises_cem(version.load_version, missing)

        bad_schema = root / "schema.json"
        bad_schema.write_text(json.dumps({**valid, "schema_version": 2}),
                              encoding="utf-8")
        assert_raises_cem(version.load_version, bad_schema)

        bad_json = root / "broken.json"
        bad_json.write_text("{", encoding="utf-8")
        assert_raises_cem(version.load_version, bad_json)

        assert_raises_cem(version.load_version, root / "absent.json")


def test_staged_version_injection_and_build_id() -> None:
    ver = version.load_version()
    base_id = be.read_runtime_const("ENGINE_BUILD_ID")
    expected_id = f"{base_id}-{ver.version_name}"
    assert be.runtime_build_id(ver) == expected_id
    assert be.appended_engine_build_id(expected_id, ver.version_name) == expected_id

    original = be.RUNTIME_INFO.read_text(encoding="utf-8")
    staged = be.versioned_runtime_info(original, ver)
    assert f'ENGINE_BUILD_ID = "{expected_id}"' in staged, staged
    assert staged.count("ENGINE_BUILD_ID") == original.count("ENGINE_BUILD_ID")
    assert be.versioned_runtime_info(staged, ver) == staged
    assert_raises_cem(
        be.versioned_runtime_info,
        'class X { static final String OTHER = "x"; }\n', ver)

    gn = (cc.REPO_ROOT / "engine/extension_apk/BUILD.gn").read_text(
        encoding="utf-8")
    staged_gn = be.versioned_build_gn(gn, ver)
    block = staged_gn.split(
        'android_apk("chromorph_extension_runtime_apk") {', 1)[1]
    assert f'version_code = "{ver.version_code}"' in block
    assert f'version_name = "{ver.version_name}"' in block
    assert staged_gn.count(f'version_code = "{ver.version_code}"') == 1
    assert be.versioned_build_gn(staged_gn, ver) == staged_gn
    assert_raises_cem(be.versioned_build_gn, gn + "\n" + gn, ver)


def test_production_config_fail_closed() -> None:
    cleared = {key: None for key in PRODUCTION_ENV}
    with managed_env(cleared):
        err = assert_raises_cem(signing.production_signing)
        text = str(err)
        for key in (signing.ENV_KEYSTORE,
                    signing.ENV_KEYSTORE_PASSWORD,
                    signing.ENV_KEY_ALIAS):
            assert key in text, text
        assert_raises_cem(signing.resolve_signing, release=True, production=True)
        assert_raises_cem(signing.resolve_signing, release=False, production=True)
        assert signing.resolve_signing(release=True, production=False).debug
        debug_cfg = signing.debug_signing()
        assert debug_cfg.keystore == signing.DEBUG_KEYSTORE
        assert "cemdebug" not in repr(debug_cfg)
        assert "cemdebug" not in repr(signing.debug_signing())

    partial = {
        signing.ENV_KEYSTORE: str(signing.DEBUG_KEYSTORE),
        signing.ENV_KEYSTORE_PASSWORD: "x",
        signing.ENV_KEY_ALIAS: "cem",
        signing.ENV_KEY_PASSWORD: None,
    }
    with managed_env(partial):
        err = assert_raises_cem(signing.production_signing)
        assert "debug keystore" in str(err).lower(), str(err)

    with tempfile.TemporaryDirectory(prefix="chromorph-signcfg-") as tmp:
        missing = Path(tmp) / "not-there.keystore"
        with managed_env({
            signing.ENV_KEYSTORE: str(missing),
            signing.ENV_KEYSTORE_PASSWORD: "x",
            signing.ENV_KEY_ALIAS: "prod",
            signing.ENV_KEY_PASSWORD: None,
        }):
            assert_raises_cem(signing.production_signing)


def test_real_signing_and_resign() -> None:
    ver = version.load_version()
    tc = bm.Toolchain()
    with tempfile.TemporaryDirectory(prefix="chromorph-signing-") as tmp_raw:
        tmp = Path(tmp_raw)
        prod_store = tmp / "prod.keystore"
        alias = "prod-release"
        store_password = secrets.token_hex(16)
        # PKCS12 rejects differing store/key passwords; use one secret and
        # verify the optional-var fallback path.
        make_keystore(tc, prod_store, alias=alias, password=store_password)

        env_values = {
            signing.ENV_KEYSTORE: str(prod_store),
            signing.ENV_KEYSTORE_PASSWORD: store_password,
            signing.ENV_KEY_ALIAS: alias,
            signing.ENV_KEY_PASSWORD: None,
        }
        with managed_env(env_values):
            config = signing.production_signing()
            assert config.production
            assert config.key_password == store_password
            assert signing.consume_environment(True) == config
            assert not any(key in os.environ for key in PRODUCTION_ENV)
            assert store_password not in repr(config)
            expected_digest = signing.validate_production_config(tc, config)
            assert expected_digest not in signing.DEBUG_CERTIFICATE_SHA256

            aligned = make_apk(tc, tmp / "prod-build", version_value=ver,
                               align_page_kb=16)
            out_apk = tmp / "signed" / "prod.apk"
            captured = io.StringIO()
            with contextlib.redirect_stdout(captured):
                signing.sign_apk(tc, aligned, out_apk, config)
            assert store_password not in captured.getvalue()
            assert out_apk.is_file()
            assert signing.apk_signer_sha256(tc, out_apk) == expected_digest
            meta = signing.inspect_apk(tc, out_apk)
            assert meta["package"] == "dev.cem.signingtest", meta
            assert meta["version_name"] == ver.version_name, meta
            assert meta["version_code"] == str(ver.version_code), meta
            assert meta["debuggable"] is False, meta
            assert meta["signer_sha256"] == expected_digest

            # Resigning a GN-like output must produce a separate APK and
            # leave the source bytes untouched.
            gn_apk = tmp / "gn-output" / "ChromorphExtensionRuntime.apk"
            signing.sign_apk(tc, aligned, gn_apk, signing.debug_signing())
            gn_bytes = gn_apk.read_bytes()
            gn_digest = cc.sha256_file(gn_apk)
            assert (signing.apk_signer_sha256(tc, gn_apk)
                    == signing.certificate_sha256(tc, signing.debug_signing()))
            prod_apk = tmp / "production" / "ChromorphExtensionRuntime.apk"
            signing.resign_apk(tc, gn_apk, prod_apk, config,
                               preserve_alignment=True)
            assert gn_apk.read_bytes() == gn_bytes
            assert cc.sha256_file(gn_apk) == gn_digest
            assert signing.apk_signer_sha256(tc, prod_apk) == expected_digest
            assert prod_apk.read_bytes() != gn_bytes
            damaged = tmp / "damaged.apk"
            altered = bytearray(prod_apk.read_bytes())
            altered[40] ^= 1
            damaged.write_bytes(altered)
            assert_raises_cem(signing.verify_apk_signature, tc, damaged)
            assert_raises_cem(
                signing.resign_apk, tc, gn_apk, gn_apk, config)

            # host.properties must carry the versioned engine_build_id, the
            # final APK signer and the final APK sha256.
            pin_dir = tmp / "runtime-out"
            pin = be.write_host_pin(pin_dir, prod_apk, ver)
            props = parse_properties(pin)
            assert props["package"] == be.read_runtime_const("PACKAGE")
            assert props["action"] == be.read_runtime_const("ACTION")
            assert props["signer_sha256"] == expected_digest
            assert props["engine_build_id"] == be.runtime_build_id(ver)
            assert props["protocol_version"] == str(
                be.read_runtime_int("PROTOCOL_VERSION"))
            assert props["runtime_sha256"] == cc.sha256_file(prod_apk)
            assert props["runtime_sha256"] != gn_digest

            # A copied debug keystore with a non-debug filename is rejected
            # by certificate digest, not only by path.
            copied_debug = tmp / "copied-release.keystore"
            shutil.copyfile(signing.DEBUG_KEYSTORE, copied_debug)
            copied_cfg = signing.SigningConfig(
                kind="production",
                keystore=copied_debug,
                key_alias=signing.DEBUG_KEY_ALIAS,
                keystore_password=signing.DEBUG_KEY_PASSWORD,
                key_password=signing.DEBUG_KEY_PASSWORD,
            )
            err = assert_raises_cem(signing.validate_production_config,
                                    tc, copied_cfg)
            assert "debug" in str(err).lower(), str(err)

            # Production signing refuses debuggable APKs and leaves no output.
            debug_aligned = make_apk(tc, tmp / "debug-build",
                                     debuggable=True, version_value=ver)
            assert signing.apk_badging(tc, debug_aligned)["debuggable"] is True
            blocked_out = tmp / "blocked" / "debuggable.apk"
            assert_raises_cem(signing.sign_apk, tc, debug_aligned, blocked_out,
                              config)
            assert not blocked_out.exists()

            # zipalign page-size wiring accepts -P 16 and rejects bad sizes.
            sized = make_apk(tc, tmp / "align-build", version_value=ver)
            aligned16 = bm.step_align(tc, tmp / "align-build", sized,
                                      page_size_kb=16)
            check = subprocess.run(
                [str(tc.zipalign), "-c", "-P", "16", "4", str(aligned16)],
                capture_output=True, text=True, check=False)
            assert check.returncode == 0, check.stdout + check.stderr
            assert_raises_cem(bm.step_align, tc, tmp / "align-build", sized,
                              page_size_kb=3)


def make_module_apk(tc, root: Path, version_value: version.BuildVersion, *,
                    debuggable: bool = False,
                    abis: tuple[str, ...] = ("arm64-v8a",)) -> Path:
    apk = make_apk(tc, root, package="org.cem.loader",
                   debuggable=debuggable, version_value=version_value,
                   align_page_kb=16)
    with zipfile.ZipFile(apk, "a") as archive:
        archive.writestr("assets/xposed_init", "org.cem.loader.LoaderInit\n")
        for abi in abis:
            archive.writestr(f"lib/{abi}/libcem_loader.so", b"test")
    return apk


def test_loader_static_gate() -> None:
    ver = version.load_version()
    tc = bm.Toolchain()
    with tempfile.TemporaryDirectory(prefix="chromorph-loadergate-") as tmp_raw:
        tmp = Path(tmp_raw)
        prod_store = tmp / "prod.keystore"
        password = secrets.token_hex(16)
        make_keystore(tc, prod_store, alias="prodgate", password=password)
        with managed_env({
            signing.ENV_KEYSTORE: str(prod_store),
            signing.ENV_KEYSTORE_PASSWORD: password,
            signing.ENV_KEY_ALIAS: "prodgate",
            signing.ENV_KEY_PASSWORD: None,
        }):
            prod = signing.production_signing()

            good_unsigned = make_module_apk(tc, tmp / "good", ver)
            good = tmp / "good" / "signed.apk"
            signing.sign_apk(tc, good_unsigned, good, prod)
            bm.verify_apk(tc, good, debug=False, arm64_only=True,
                          production_signing=True)

            foreign_unsigned = make_module_apk(
                tc, tmp / "foreign", ver,
                abis=("arm64-v8a", "armeabi-v7a"))
            foreign = tmp / "foreign" / "signed.apk"
            signing.sign_apk(tc, foreign_unsigned, foreign, prod)
            assert_raises_cem(bm.verify_apk, tc, foreign, debug=False,
                              arm64_only=True, production_signing=True)

            wrong_ver = version.parse_version("0.1.1-alpha.1")
            wrong_unsigned = make_module_apk(tc, tmp / "wrongver", wrong_ver)
            wrong = tmp / "wrongver" / "signed.apk"
            signing.sign_apk(tc, wrong_unsigned, wrong, prod)
            assert_raises_cem(bm.verify_apk, tc, wrong, debug=False,
                              arm64_only=True, production_signing=True)

            dev_unsigned = make_module_apk(tc, tmp / "devsigned", ver)
            dev_signed = tmp / "devsigned" / "signed.apk"
            signing.sign_apk(tc, dev_unsigned, dev_signed,
                             signing.debug_signing())
            assert_raises_cem(bm.verify_apk, tc, dev_signed, debug=False,
                              arm64_only=True, production_signing=True)

            debuggable_unsigned = make_module_apk(
                tc, tmp / "debuggable", ver, debuggable=True)
            debuggable = tmp / "debuggable" / "signed.apk"
            signing.sign_apk(tc, debuggable_unsigned, debuggable,
                             signing.debug_signing())
            assert_raises_cem(bm.verify_apk, tc, debuggable, debug=True,
                              arm64_only=True)


def main(argv=None) -> int:
    tests = [
        ("version file and semantic version codes",
         test_version_file_and_semver_codes),
        ("staged version injection and build id",
         test_staged_version_injection_and_build_id),
        ("production config fail-closed",
         test_production_config_fail_closed),
        ("real production signing and resign",
         test_real_signing_and_resign),
        ("loader static verify gate",
         test_loader_static_gate),
    ]
    failures = 0
    try:
        for name, func in tests:
            try:
                func()
            except Exception:
                failures += 1
                print(f"[FAIL] {name}")
                traceback.print_exc()
            else:
                print(f"[PASS] {name}")
    finally:
        jrun.sweep_orphans(quiet=True)
    if failures:
        print(f"\n{failures} test(s) failed")
        return 1
    print(f"\n{len(tests)} test(s) passed")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
