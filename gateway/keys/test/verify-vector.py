#!/usr/bin/env python3
"""Check public synthetic Android ECDSA vectors independently using OpenSSL."""

import argparse
import base64
import re
import struct
import subprocess
import tempfile
from pathlib import Path


VECTOR = re.compile(r"A5_VECTOR purpose=(device|rules) spki=(\S+) payload=(\S+) signature=(\S+)")
PURPOSES = {"device": 1, "rules": 2}


def envelope(tag, payload, version=1):
    return b"lemma.a5.local\0" + struct.pack(">BBI", version, tag, len(payload)) + payload


def check_vector(pattern, work):
    purpose, *encoded = pattern.groups()
    public_key, payload, signature = [base64.b64decode(part, validate=True) for part in encoded]
    (work / "public.der").write_bytes(public_key)
    (work / "signature.der").write_bytes(signature)
    subprocess.run(
        ["openssl", "pkey", "-pubin", "-inform", "DER", "-in", "public.der", "-pubout", "-out", "public.pem"],
        cwd=work,
        check=True,
    )
    tag = PURPOSES[purpose]
    changed_payload = bytes([payload[0] ^ 1]) + payload[1:]
    for name, message, public_file, expected in (
        ("original", envelope(tag, payload), "public.pem", True),
        ("changed payload", envelope(tag, changed_payload), "public.pem", False),
        ("other purpose", envelope(3 - tag, payload), "public.pem", False),
        ("other version", envelope(tag, payload, 2), "public.pem", False),
        ("other public key", envelope(tag, payload), "other.pem", False),
    ):
        (work / "message.bin").write_bytes(message)
        result = subprocess.run(
            ["openssl", "dgst", "-sha256", "-verify", public_file, "-signature", "signature.der", "message.bin"],
            cwd=work,
            capture_output=True,
        )
        reported_success = result.returncode == 0 and result.stdout.strip() == b"Verified OK"
        if reported_success != expected or (not expected and b"Verification failure" not in result.stdout):
            raise SystemExit(f"Unexpected OpenSSL result for {purpose} / {name}: {result}")

    (work / "signature.der").write_bytes(signature[:-1])
    result = subprocess.run(
        ["openssl", "dgst", "-sha256", "-verify", "public.pem", "-signature", "signature.der", "message.bin"],
        cwd=work,
        capture_output=True,
    )
    if result.returncode == 0:
        raise SystemExit(f"OpenSSL accepted truncated DER for {purpose}")
    (work / "public.der").write_bytes(public_key[:-1])
    result = subprocess.run(
        ["openssl", "pkey", "-pubin", "-inform", "DER", "-in", "public.der", "-noout"],
        cwd=work,
        capture_output=True,
    )
    if result.returncode == 0:
        raise SystemExit(f"OpenSSL accepted truncated SPKI for {purpose}")
    print(f"A5_OPENSSL_PASS {purpose} valid altered_payload wrong_purpose wrong_version wrong_key malformed_der malformed_spki")
    return purpose


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("log", type=Path, help="Captured am instrument -w -r output")
    parser.add_argument("--mode", required=True, choices=("no-lock", "secured", "prompt", "after-clear"))
    arguments = parser.parse_args()
    log = arguments.log.read_text()
    codes = re.findall(r"^INSTRUMENTATION_CODE: (.*)$", log, re.MULTILINE)
    if codes != ["-1"] or f"A5_PASS {arguments.mode}\n" not in log or "A5_FAIL" in log:
        raise SystemExit(f"Instrumentation did not report success for {arguments.mode}")

    with tempfile.TemporaryDirectory() as directory:
        work = Path(directory)
        other = subprocess.run(
            ["openssl", "ecparam", "-name", "prime256v1", "-genkey", "-noout"],
            capture_output=True,
            check=True,
        ).stdout
        subprocess.run(["openssl", "pkey", "-pubout", "-out", "other.pem"], input=other, cwd=work, check=True)
        purposes = [check_vector(pattern, work) for pattern in VECTOR.finditer(log)]
    required = ["device", "rules"] if arguments.mode == "prompt" else ["device"]
    if purposes != required:
        raise SystemExit(f"Expected public vectors for {required}, found {purposes}")


if __name__ == "__main__":
    main()
