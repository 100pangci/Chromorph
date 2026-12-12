#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Build a signed CRX3 fixture for the extension runtime acceptance.

The output is consumed by ``tests/ipc-driver`` which embeds the bytes into its
APK and asks the runtime to install them through Chromium's real
``extensions::CrxInstaller``. The RSA key is generated for this one build and
never written to disk: the CRX carries only the SPKI, exactly like a developer
CRX3. The extension id is the first 16 bytes of SHA-256(SPKI) mapped to the
a-p alphabet that ``crx_file::id_util`` defines.

A second file is emitted with one signature byte flipped. Installing it must
fail signature verification, which proves the runtime runs the real CRX3
verifier instead of trusting the header.

    python tests/fixtures/crx/build_crx3.py
    python tests/fixtures/crx/build_crx3.py --self-test

Outputs default to ``builds/crx-fixture``. Nothing under the repository is
written except through ``--out``; the private key is discarded.
"""

from __future__ import annotations

import argparse
import hashlib
import io
import json
import struct
import sys
import tempfile
import zipfile
from pathlib import Path

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding, rsa

HERE = Path(__file__).resolve().parent
REPO_ROOT = HERE.parents[2]
DEFAULT_SOURCE = HERE / "src"
DEFAULT_OUT = REPO_ROOT / "builds" / "crx-fixture"

CRX_MAGIC = b"Cr24"
CRX_VERSION = 3
SIGNATURE_CONTEXT = b"CRX3 SignedData\x00"
MAX_HEADER_BYTES = 1024 * 1024
# CrxFileHeader fields used by this fixture.
FIELD_SHA256_WITH_RSA = 2
FIELD_SIGNED_HEADER_DATA = 10000
# AsymmetricKeyProof fields.
FIELD_PUBLIC_KEY = 1
FIELD_SIGNATURE = 2
# SignedData fields.
FIELD_CRX_ID = 1


def varint(value: int) -> bytes:
    if value < 0:
        raise ValueError("varint cannot be negative")
    out = bytearray()
    while True:
        chunk = value & 0x7F
        value >>= 7
        if value:
            out.append(chunk | 0x80)
        else:
            out.append(chunk)
            return bytes(out)


def field_bytes(number: int, payload: bytes) -> bytes:
    """Encodes one length-delimited protobuf field."""
    return varint((number << 3) | 2) + varint(len(payload)) + payload


def read_varint(data: bytes, offset: int) -> tuple[int, int]:
    value = 0
    shift = 0
    while offset < len(data) and shift <= 63:
        byte = data[offset]
        offset += 1
        value |= (byte & 0x7F) << shift
        if not byte & 0x80:
            return value, offset
        shift += 7
    raise ValueError("truncated varint")


def iter_fields(data: bytes):
    """Yields (field_number, wire_type, payload) for one protobuf message."""
    offset = 0
    while offset < len(data):
        tag, offset = read_varint(data, offset)
        number, wire = tag >> 3, tag & 0x7
        if wire == 2:
            size, offset = read_varint(data, offset)
            end = offset + size
            if end > len(data):
                raise ValueError("length-delimited field runs past its message")
            yield number, wire, data[offset:end]
            offset = end
        elif wire == 0:
            value, offset = read_varint(data, offset)
            yield number, wire, value
        elif wire == 1:
            end = offset + 8
            if end > len(data):
                raise ValueError("64-bit field runs past its message")
            yield number, wire, data[offset:end]
            offset = end
        elif wire == 5:
            end = offset + 4
            if end > len(data):
                raise ValueError("32-bit field runs past its message")
            yield number, wire, data[offset:end]
            offset = end
        else:
            raise ValueError(f"unsupported protobuf wire type {wire}")


def find_bytes_field(data: bytes, number: int) -> bytes | None:
    for field_number, wire, payload in iter_fields(data):
        if field_number == number and wire == 2:
            return payload
    return None


def extension_id_from_spki(spki: bytes) -> tuple[bytes, str]:
    """Returns (raw crx_id bytes, a-p id), as crx_file::id_util computes it."""
    digest = hashlib.sha256(spki).digest()[:16]
    return digest, "".join(chr(ord("a") + int(ch, 16)) for ch in digest.hex())


def pack_source(source: Path) -> tuple[bytes, dict[str, str]]:
    """Zips one extension source directory deterministically enough to test."""
    files: dict[str, str] = {}
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w", zipfile.ZIP_DEFLATED) as archive:
        for path in sorted(p for p in source.rglob("*") if p.is_file()):
            relative = str(path.relative_to(source))
            data = path.read_bytes()
            files[relative] = hashlib.sha256(data).hexdigest()
            info = zipfile.ZipInfo(relative, (2026, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            info.external_attr = 0o644 << 16
            archive.writestr(info, data)
    return buffer.getvalue(), files


def signature_input(signed_data: bytes, archive: bytes) -> bytes:
    return (SIGNATURE_CONTEXT
            + struct.pack("<I", len(signed_data))
            + signed_data
            + archive)


def build_crx(public_key: bytes, signature: bytes, signed_data: bytes,
              archive: bytes) -> bytes:
    proof = field_bytes(FIELD_PUBLIC_KEY, public_key) + field_bytes(
        FIELD_SIGNATURE, signature)
    header = (field_bytes(FIELD_SHA256_WITH_RSA, proof)
              + field_bytes(FIELD_SIGNED_HEADER_DATA, signed_data))
    if len(header) > MAX_HEADER_BYTES:
        raise ValueError("CRX header exceeds the verifier's limit")
    return (CRX_MAGIC + struct.pack("<I", CRX_VERSION)
            + struct.pack("<I", len(header)) + header + archive)


def parse_crx(data: bytes) -> tuple[bytes, bytes, bytes, bytes]:
    """Returns (public_key, signature, signed_data, archive)."""
    if data[:4] != CRX_MAGIC:
        raise ValueError("bad CRX magic")
    version = struct.unpack("<I", data[4:8])[0]
    if version != CRX_VERSION:
        raise ValueError(f"unexpected CRX version {version}")
    header_size = struct.unpack("<I", data[8:12])[0]
    if header_size == 0 or header_size > MAX_HEADER_BYTES:
        raise ValueError("CRX header size out of range")
    header = data[12:12 + header_size]
    if len(header) != header_size:
        raise ValueError("CRX header is truncated")
    proof = find_bytes_field(header, FIELD_SHA256_WITH_RSA)
    signed_data = find_bytes_field(header, FIELD_SIGNED_HEADER_DATA)
    if proof is None or signed_data is None:
        raise ValueError("CRX header has no RSA proof or signed data")
    public_key = find_bytes_field(proof, FIELD_PUBLIC_KEY)
    signature = find_bytes_field(proof, FIELD_SIGNATURE)
    if public_key is None or signature is None:
        raise ValueError("CRX proof has no public key or signature")
    return public_key, signature, signed_data, data[12 + header_size:]


def verify_crx(data: bytes, expected_id: str) -> dict[str, str]:
    public_key, signature, signed_data, archive = parse_crx(data)
    raw_id = find_bytes_field(signed_data, FIELD_CRX_ID)
    if raw_id is None or len(raw_id) != 16:
        raise ValueError("signed header data has no 16-byte crx id")
    declared_id = "".join(chr(ord("a") + int(ch, 16)) for ch in raw_id.hex())
    if declared_id != expected_id:
        raise ValueError(
            f"declared crx id {declared_id} != expected {expected_id}")
    spki_id = extension_id_from_spki(public_key)[1]
    if spki_id != declared_id:
        raise ValueError("crx id does not hash the embedded public key")
    public = serialization.load_der_public_key(public_key)
    public.verify(signature, signature_input(signed_data, archive),
                  padding.PKCS1v15(), hashes.SHA256())
    return {
        "declared_id": declared_id,
        "archive_sha256": hashlib.sha256(archive).hexdigest(),
        "public_key_sha256": hashlib.sha256(public_key).hexdigest(),
    }


def build(source: Path, out_dir: Path) -> dict:
    archive, files = pack_source(source)
    manifest = json.loads((source / "manifest.json").read_text("utf-8"))

    private_key = rsa.generate_private_key(public_exponent=65537,
                                           key_size=2048)
    spki = private_key.public_key().public_bytes(
        serialization.Encoding.DER,
        serialization.PublicFormat.SubjectPublicKeyInfo)
    raw_id, extension_id = extension_id_from_spki(spki)
    signed_data = field_bytes(FIELD_CRX_ID, raw_id)
    specific = signature_input(signed_data, archive)
    signature = private_key.sign(specific, padding.PKCS1v15(),
                                 hashes.SHA256())

    crx = build_crx(spki, signature, signed_data, archive)
    bad_signature = signature[:-1] + bytes([signature[-1] ^ 0x01])
    tampered = build_crx(spki, bad_signature, signed_data, archive)

    out_dir.mkdir(parents=True, exist_ok=True)
    crx_path = out_dir / "cem-crx-fixture.crx"
    tampered_path = out_dir / "cem-crx-fixture-tampered.crx"
    crx_path.write_bytes(crx)
    tampered_path.write_bytes(tampered)

    verified = verify_crx(crx, extension_id)
    try:
        verify_crx(tampered, extension_id)
    except InvalidSignature:
        tampered_rejected = "invalid-signature"
    else:
        raise ValueError("tampered CRX unexpectedly passed verification")

    report = {
        "schema": "cem.crx-fixture/1",
        "generated_by": "tests/fixtures/crx/build_crx3.py",
        "source": str(source.relative_to(REPO_ROOT))
        if source.is_relative_to(REPO_ROOT) else str(source),
        "files": files,
        "extension": {
            "id": extension_id,
            "name": manifest.get("name"),
            "version": manifest.get("version"),
            "manifest_version": manifest.get("manifest_version"),
        },
        "crx": {
            "file": crx_path.name,
            "size": len(crx),
            "sha256": hashlib.sha256(crx).hexdigest(),
            "signed_data_sha256": hashlib.sha256(signed_data).hexdigest(),
            "signature_algorithm": "RSA_PKCS1_SHA256",
            "archive_sha256": verified["archive_sha256"],
        },
        "tampered": {
            "file": tampered_path.name,
            "size": len(tampered),
            "sha256": hashlib.sha256(tampered).hexdigest(),
            "mutation": "flip one signature byte; signed header and archive"
                        " are identical",
            "verification": tampered_rejected,
        },
        "public_key_spki_sha256": verified["public_key_sha256"],
        "private_key_persisted": False,
    }
    report_path = out_dir / "cem-crx-fixture.json"
    report_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(f"CRX fixture: {crx_path} ({len(crx)} bytes) id={extension_id}")
    print(f"CRX metadata: {report_path}")
    return report


def self_test() -> int:
    """Builds into a temporary directory and re-verifies the CRX3 chain."""
    with tempfile.TemporaryDirectory(prefix="cem-crx-selftest-") as tmp:
        report = build(DEFAULT_SOURCE, Path(tmp))
        crx = Path(tmp) / report["crx"]["file"]
        assert hashlib.sha256(crx.read_bytes()).hexdigest() == report["crx"]["sha256"]
        assert report["tampered"]["verification"] == "invalid-signature"
        assert len(report["extension"]["id"]) == 32
    print("CRX fixture self-test: OK")
    return 0


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, default=DEFAULT_SOURCE)
    parser.add_argument("--out", type=Path, default=DEFAULT_OUT)
    parser.add_argument("--self-test", action="store_true",
                        help="build into a temporary directory and verify")
    args = parser.parse_args(argv)
    if args.self_test:
        return self_test()
    if not (args.source / "manifest.json").is_file():
        print(f"error: {args.source} has no manifest.json", file=sys.stderr)
        return 1
    build(args.source.resolve(), args.out.resolve())
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
