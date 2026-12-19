#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""APK signing helpers with explicit development and production modes.

Development signing keeps the historical repository debug keystore
(``builds/keys/cem-debug.keystore``) and is the default so existing CI and
dry-run builds are unchanged.  Production signing is opt-in via the build
scripts' ``--production-signing`` flag and reads credentials only from the
environment:

    CHROMORPH_KEYSTORE           path to the PKCS12/JKS production keystore
    CHROMORPH_KEYSTORE_PASSWORD  keystore password
    CHROMORPH_KEY_ALIAS          private-key alias
    CHROMORPH_KEY_PASSWORD       key password (optional; defaults to store)

Production mode is fail-closed: missing variables, a debug keystore path, or a
known debug signing certificate are rejected.  Passwords are handed to
keytool/apksigner via environment variables (``*:env`` options), never in the
command line, and production signing passes
``--debuggable-apk-permitted false`` to apksigner so a debuggable APK can
never receive a production signature.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
import tempfile
from dataclasses import dataclass, field
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.build import jrun  # noqa: E402
from tools.lib import cem_common as cc  # noqa: E402

ENV_KEYSTORE = "CHROMORPH_KEYSTORE"
ENV_KEYSTORE_PASSWORD = "CHROMORPH_KEYSTORE_PASSWORD"
ENV_KEY_ALIAS = "CHROMORPH_KEY_ALIAS"
ENV_KEY_PASSWORD = "CHROMORPH_KEY_PASSWORD"

DEBUG_KEY_ALIAS = "cem"
DEBUG_KEY_PASSWORD = "cemdebug"
DEBUG_KEYSTORE = cc.BUILDS_DIR / "keys" / "cem-debug.keystore"
CHROMIUM_DEBUG_KEYSTORE = (cc.UPSTREAM_DIR / "chromium/src/build/android"
                           / "chromium-debug.keystore")

# SHA-256 of the DER signing certificates shipped by the development tooling.
DEBUG_CERTIFICATE_SHA256 = frozenset({
    "1d7935d6a524286eb25a10d909a38a03946ef2f640764f8748127b611846cb6e",
    "32a2fc74d731105859e5a85df16d95f102d85b22099b8064c5d8915c61dad1e0",
})
_DEBUG_KEYSTORE_NAMES = frozenset({
    "cem-debug.keystore",
    "chromium-debug.keystore",
    "debug.keystore",
})

# Internal env names consumed by keytool/apksigner via *:env.
_KEYSTORE_PASS_ENV = "CHROMORPH_SIGNING_STORE_PASS"
_KEY_PASS_ENV = "CHROMORPH_SIGNING_KEY_PASS"


@dataclass(frozen=True)
class SigningConfig:
    """Resolved signing configuration; passwords are excluded from repr."""

    kind: str  # "debug" or "production"
    keystore: Path
    key_alias: str
    keystore_password: str = field(repr=False)
    key_password: str = field(repr=False)

    @property
    def debug(self) -> bool:
        return self.kind == "debug"

    @property
    def production(self) -> bool:
        return self.kind == "production"


def debug_signing() -> SigningConfig:
    return SigningConfig(
        kind="debug",
        keystore=DEBUG_KEYSTORE,
        key_alias=DEBUG_KEY_ALIAS,
        keystore_password=DEBUG_KEY_PASSWORD,
        key_password=DEBUG_KEY_PASSWORD,
    )


def _environment_value(name: str) -> str | None:
    value = os.environ.get(name)
    if value is None or value == "":
        return None
    return value


def production_signing() -> SigningConfig:
    """Resolve production credentials from the environment (fail-closed)."""
    keystore_raw = _environment_value(ENV_KEYSTORE)
    store_password = _environment_value(ENV_KEYSTORE_PASSWORD)
    alias = _environment_value(ENV_KEY_ALIAS)
    missing = []
    if keystore_raw is None:
        missing.append(ENV_KEYSTORE)
    if store_password is None:
        missing.append(ENV_KEYSTORE_PASSWORD)
    if alias is None:
        missing.append(ENV_KEY_ALIAS)
    if missing:
        raise cc.CemError(
            "--production-signing requires environment variables: "
            + ", ".join(missing))
    key_password = _environment_value(ENV_KEY_PASSWORD) or store_password
    keystore = Path(keystore_raw).expanduser()
    resolved = keystore.resolve()
    debug_paths = {DEBUG_KEYSTORE.resolve(), CHROMIUM_DEBUG_KEYSTORE.resolve()}
    if resolved in debug_paths or resolved.name in _DEBUG_KEYSTORE_NAMES:
        raise cc.CemError(
            f"production signing refuses debug keystore path: {resolved}")
    if not resolved.is_file() or resolved.is_relative_to(cc.REPO_ROOT):
        raise cc.CemError("正式密钥必须是仓库外的普通文件")
    return SigningConfig(
        kind="production",
        keystore=resolved,
        key_alias=alias,
        keystore_password=store_password,
        key_password=key_password,
    )


def consume_environment(production: bool) -> SigningConfig | None:
    """仅在 CLI 边界取一次凭据，避免任何后续编译子进程继承。"""
    try:
        return production_signing() if production else None
    finally:
        for name in (ENV_KEYSTORE, ENV_KEYSTORE_PASSWORD, ENV_KEY_ALIAS, ENV_KEY_PASSWORD,
                     _KEYSTORE_PASS_ENV, _KEY_PASS_ENV):
            os.environ.pop(name, None)


def resolve_signing(*, release: bool = False,
                    production: bool = False) -> SigningConfig:
    """Return the signing config for a build.

    Production signing is an explicit opt-in; when false the historical
    development signature is used for both debug and release builds,
    preserving existing CI behavior.
    """
    if production:
        if not release:
            raise cc.CemError("--production-signing requires a release build")
        return production_signing()
    return debug_signing()


def ensure_debug_keystore(tc) -> Path:
    """Create the repository debug keystore if absent; return its path."""
    ks = DEBUG_KEYSTORE
    if ks.exists():
        return ks
    ks.parent.mkdir(parents=True, exist_ok=True)
    result = jrun.run_java(
        [
            str(tc.keytool), "-genkeypair",
            "-keystore", str(ks),
            "-alias", DEBUG_KEY_ALIAS,
            "-keyalg", "RSA",
            "-keysize", "2048",
            "-validity", "10000",
            "-storepass:env", _KEYSTORE_PASS_ENV,
            "-keypass:env", _KEY_PASS_ENV,
            "-dname", "CN=CEM Debug,O=CEM,C=US",
        ],
        env={
            _KEYSTORE_PASS_ENV: DEBUG_KEY_PASSWORD,
            _KEY_PASS_ENV: DEBUG_KEY_PASSWORD,
        },
        quiet=True,
    )
    if not result.ok:
        raise cc.CemError(f"keytool failed:\n{result.tail()}")
    try:
        ks.chmod(0o600)
    except OSError:
        pass
    cc.ok(f"created debug keystore {cc.rel(ks)}")
    return ks


def certificate_sha256(tc, config: SigningConfig) -> str:
    """SHA-256 of the configured signing certificate's DER encoding."""
    if config.debug:
        ensure_debug_keystore(tc)
    if not config.keystore.is_file():
        raise cc.CemError(f"signing keystore not found: {config.keystore}")
    with tempfile.TemporaryDirectory(prefix="chromorph-cert-") as tmp:
        der = Path(tmp) / "cert.der"
        result = jrun.run_java(
            [
                str(tc.keytool), "-exportcert",
                "-keystore", str(config.keystore),
                "-alias", config.key_alias,
                "-storepass:env", _KEYSTORE_PASS_ENV,
                "-file", str(der),
            ],
            env={_KEYSTORE_PASS_ENV: config.keystore_password},
            quiet=True,
        )
        if not result.ok:
            raise cc.CemError(
                "keytool exportcert failed (check alias and keystore "
                f"password):\n{result.tail()}")
        digest = hashlib.sha256(der.read_bytes()).hexdigest()
    if not re.fullmatch(r"[0-9a-f]{64}", digest):
        raise cc.CemError(f"unexpected certificate digest {digest!r}")
    return digest


def is_development_certificate(tc, digest: str) -> bool:
    return digest in DEBUG_CERTIFICATE_SHA256 or (DEBUG_KEYSTORE.is_file() and
            digest == certificate_sha256(tc, debug_signing()))


def validate_production_config(tc, config: SigningConfig) -> str:
    """Validate production credentials and return the certificate digest."""
    if not config.production:
        raise cc.CemError("validate_production_config requires production config")
    digest = certificate_sha256(tc, config)
    if is_development_certificate(tc, digest):
        raise cc.CemError(
            "production signing refuses a development/debug certificate "
            f"(sha256={digest})")
    return digest


def verify_apk_signature(tc, apk: Path) -> str:
    """Verify an APK and return its single signer's certificate SHA-256."""
    result = jrun.run_java(
        [str(tc.apksigner), "verify", "--verbose", "--print-certs", str(apk)],
        quiet=True,
    )
    if not result.ok:
        raise cc.CemError(
            f"apksigner verification failed for {cc.rel(apk)}:\n{result.tail()}")
    return parse_verification(result.stdout)[0]


def parse_verification(log: str) -> tuple[str, list[str]]:
    """Android Build Tools 36 和 37 使用不同的签名者标签。"""
    counts = re.findall(r"^Number of signers:\s*(\d+)\s*$", log, re.MULTILINE)
    certs = re.findall(
        r"^(?:Signer #1|V[23](?:\.\d+)? Signer:) certificate SHA-256 digest:\s*([a-fA-F0-9:]+)\s*$",
        log, re.MULTILINE)
    schemes = re.findall(r"^Verified using (v[23](?:\.\d+)?) scheme .*: true$", log, re.MULTILINE)
    if counts != ['1'] or len(certs) != 1 or not schemes:
        raise cc.CemError('需要唯一签名者和有效的 v2/v3 签名')
    digest = certs[0].replace(':', '').lower()
    if not re.fullmatch('[0-9a-f]{64}', digest):
        raise cc.CemError('证书摘要格式错误')
    return digest, schemes


def apk_signer_sha256(tc, apk: Path) -> str:
    return verify_apk_signature(tc, apk)


def apk_badging(tc, apk: Path) -> dict:
    """Parse package/version/debuggable/activity from aapt2 badging."""
    proc = subprocess.run(
        [str(tc.aapt2), "dump", "badging", str(apk)],
        capture_output=True, text=True, timeout=120, check=False,
    )
    if proc.returncode != 0:
        raise cc.CemError(
            f"aapt2 dump badging failed for {cc.rel(apk)}:\n"
            + (proc.stdout + proc.stderr)[-2000:])
    badging = proc.stdout
    match = re.search(
        r"^package: name='([^']+)' versionCode='([^']*)' "
        r"versionName='([^']*)'",
        badging, re.MULTILINE)
    if not match:
        # Some manifests omit versionName; still require package/versionCode.
        partial = re.search(
            r"^package: name='([^']+)' versionCode='([^']*)'",
            badging, re.MULTILINE)
        if not partial:
            raise cc.CemError(
                f"aapt2 badging lacks package identity for {cc.rel(apk)}")
        package, version_code, version_name = (
            partial.group(1), partial.group(2), "")
    else:
        package, version_code, version_name = (
            match.group(1), match.group(2), match.group(3))
    return {
        "package": package,
        "version_code": version_code,
        "version_name": version_name,
        "debuggable": bool(re.search(r"^application-debuggable\s*$", badging,
                                     re.MULTILINE)),
        "launchable_activity": bool(
            re.search(r"^launchable-activity:", badging, re.MULTILINE)),
    }


def inspect_apk(tc, apk: Path) -> dict:
    """Return package metadata and verified signer digest for an APK."""
    metadata = apk_badging(tc, apk)
    metadata["signer_sha256"] = verify_apk_signature(tc, apk)
    metadata["path"] = str(apk)
    return metadata


def sign_apk(tc, aligned: Path, final: Path,
             config: SigningConfig | None = None, *,
             preserve_alignment: bool = False) -> Path:
    """Sign ``aligned`` into ``final``, replacing any stale output atomically.

    Passwords are passed through environment variables to apksigner; the
    resulting APK is verified immediately.  Production configs additionally
    require non-debug credentials, reject debuggable APKs, and must match the
    configured certificate.
    """
    if config is None:
        config = debug_signing()
    if not aligned.is_file():
        raise cc.CemError(f"input APK not found: {aligned}")
    final = Path(final)
    try:
        same = aligned.resolve() == final.resolve()
    except OSError:
        same = False
    if same:
        raise cc.CemError("sign_apk refuses to overwrite its input APK")
    if config.debug:
        ensure_debug_keystore(tc)
        expected_digest = None
    else:
        expected_digest = validate_production_config(tc, config)

    final.parent.mkdir(parents=True, exist_ok=True)
    tmp_out = final.with_name(f".{final.name}.signing.apk")
    tmp_idsig = tmp_out.with_name(tmp_out.name + ".idsig")
    final_idsig = final.with_name(final.name + ".idsig")
    for stale in (tmp_out, tmp_idsig):
        if stale.exists():
            stale.unlink()
    cmd = [
        str(tc.apksigner), "sign",
        "--ks", str(config.keystore),
        "--ks-pass", f"env:{_KEYSTORE_PASS_ENV}",
        "--key-pass", f"env:{_KEY_PASS_ENV}",
        "--ks-key-alias", config.key_alias,
    ]
    if preserve_alignment:
        cmd.append("--alignment-preserved")
    if config.production:
        cmd += ["--debuggable-apk-permitted", "false"]
    cmd += ["--out", str(tmp_out), str(aligned)]
    env = {
        _KEYSTORE_PASS_ENV: config.keystore_password,
        _KEY_PASS_ENV: config.key_password,
    }
    try:
        result = jrun.run_java(cmd, env=env, quiet=True)
        if not result.ok:
            raise cc.CemError(f"apksigner failed:\n{result.tail()}")
        digest = verify_apk_signature(tc, tmp_out)
        if expected_digest is not None and digest != expected_digest:
            raise cc.CemError(
                "signed APK certificate mismatch: signed with "
                f"{digest}, expected {expected_digest}")
        if config.production and is_development_certificate(tc, digest):
            raise cc.CemError("production signing produced a debug certificate")
        os.replace(tmp_out, final)
        if tmp_idsig.exists():
            os.replace(tmp_idsig, final_idsig)
        elif final_idsig.exists():
            final_idsig.unlink()
    except Exception:
        for stale in (tmp_out, tmp_idsig):
            try:
                stale.unlink(missing_ok=True)
            except OSError:
                pass
        raise
    cc.ok(f"signed and verified {cc.rel(final)} "
          f"({config.kind}, signer={digest[:16]}...)")
    return final


def resign_apk(tc, source: Path, destination: Path,
               config: SigningConfig, *,
               preserve_alignment: bool = True) -> Path:
    """Sign a copy of ``source`` to ``destination``; never touch ``source``.

    Used to production-sign the GN-built extension runtime without
    overwriting Ninja's output APK.
    """
    source, destination = Path(source), Path(destination)
    if not source.is_file():
        raise cc.CemError(f"source APK not found: {source}")
    if source.resolve() == destination.resolve():
        raise cc.CemError(
            "resign_apk refuses to overwrite its input (Ninja output): "
            f"{source}")
    return sign_apk(tc, source, destination, config,
                    preserve_alignment=preserve_alignment)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--inspect", type=Path, metavar="APK",
                        help="print package/version/signer metadata for an APK")
    parser.add_argument("--check-production", action="store_true",
                        help="validate production signing environment and cert")
    args = parser.parse_args(argv)
    if not args.inspect and not args.check_production:
        parser.print_help()
        return 2
    try:
        from tools.build import build_module as bm  # local import: avoid cycle
        tc = bm.Toolchain()
        if args.check_production:
            config = consume_environment(True)
            digest = validate_production_config(tc, config)
            print(json.dumps({
                "kind": config.kind,
                "certificate_sha256": digest,
            }, indent=2))
        if args.inspect:
            print(json.dumps(inspect_apk(tc, args.inspect), indent=2))
    except cc.CemError as exc:
        cc.error(str(exc))
        return 1
    finally:
        jrun.sweep_orphans(quiet=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
