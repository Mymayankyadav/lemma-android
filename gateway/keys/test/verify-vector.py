#!/usr/bin/env python3
"""Check public synthetic Android ECDSA vectors independently using OpenSSL."""

import argparse
import base64
import hashlib
import re
import struct
import subprocess
import tempfile
import uuid
from pathlib import Path


VECTOR = re.compile(r"A5_VECTOR purpose=(device|rules) spki=(\S+) payload=(\S+) signature=(\S+)")
RESULT_DOMAIN = b"lemma.device-result.v1\0"
RULES_DOMAIN = b"org.lemma.browser.rules/class-relaxation/v1"
CORE_RESULT = (
    b'{"protocol_version":1,"command_id":"11111111-1111-4111-8111-111111111111",'
    b'"completed_at":"2026-12-03T10:00:00Z","outcome":"refused","payload":{"code":"denied"}}'
)


def envelope(tag, payload, version=1):
    return b"lemma.a5.local\0" + struct.pack(">BBI", version, tag, len(payload)) + payload


def device_cases(payload):
    expected = (
        RESULT_DOMAIN
        + uuid.UUID("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa").bytes
        + uuid.UUID("22222222-2222-4222-8222-222222222222").bytes
        + uuid.UUID("11111111-1111-4111-8111-111111111111").bytes
        + b"\x01"
        + uuid.UUID("33333333-3333-4333-8333-333333333333").bytes
        + hashlib.sha256(CORE_RESULT).digest()
    )
    if payload != expected:
        raise SystemExit("Device result payload does not match the Core fixture and bound context")
    first_id = len(RESULT_DOMAIN)
    for name, offset in (
        ("other owner", first_id), ("other device", first_id + 16), ("other command", first_id + 32),
        ("other session", first_id + 49), ("altered result digest", len(payload) - 1),
    ):
        changed = payload[:offset] + bytes([payload[offset] ^ 1]) + payload[offset + 1:]
        yield name, envelope(1, changed)
    yield "other purpose", envelope(2, payload)
    yield "other version", envelope(1, payload, 2)
    yield "unframed result", payload


def rules_cases(payload, public_key):
    lines = payload.split(b"\n")
    expected = [
        RULES_DOMAIN, hashlib.sha256(public_key).hexdigest().encode("ascii"),
        b"owner-a5-fixture", b"phone-a5-fixture", b"session-a5-fixture", b"a" * 64,
        b"3b3efeb237e7c9c4b19e6d996d2b48b59bfab1a86acc5f33c0a41c14732af103",
        b"https://general.fixture.invalid", b"read", b"standard", b"session-only", b"allow",
    ]
    if len(lines) != 15 or lines[:12] != expected or lines[14] != b"":
        raise SystemExit("Rules signature input does not match the B11 v1 statement")
    if any(not re.fullmatch(rb"(?:0|[1-9][0-9]{0,18})", line) for line in lines[12:14]):
        raise SystemExit("Rules v1 times must be canonical decimal epoch seconds")
    issued, expires = map(int, lines[12:14])
    if expires - issued != 270:
        raise SystemExit("Rules fixture used an unexpected lifetime")
    changes = (
        ("other purpose", RULES_DOMAIN.replace(b"class-relaxation", b"device-result")),
        ("other key ID", b"new-key"), ("other owner", b"new-owner"), ("other phone", b"new-phone"),
        ("other session", b"new-session"), ("other policy revision", b"b" * 64),
        ("other defaults revision", b"c" * 64), ("other origin", b"https://reference.fixture.invalid"),
        ("other action", b"navigate"), ("other preset", b"read-only"), ("other baseline", b"ask-every-time"),
        ("other decision", b"session-only"), ("other issue time", str(issued - 1).encode("ascii")),
        ("other expiry", str(expires + 1).encode("ascii")),
    )
    for index, (name, value) in enumerate(changes):
        yield name, b"\n".join(lines[:index] + [value] + lines[index + 1:])
    yield "other version", payload.replace(RULES_DOMAIN, RULES_DOMAIN[:-1] + b"2", 1)
    yield "missing final LF", payload[:-1]
    yield "CRLF", payload.replace(b"\n", b"\r\n")
    yield "old rules frame", envelope(2, payload)
    yield "device result frame", envelope(1, payload)


def check_vector(pattern, work):
    purpose, *encoded = pattern.groups()
    public_key, payload, signature = [base64.b64decode(part, validate=True) for part in encoded]
    if [base64.b64encode(part).decode("ascii") for part in (public_key, payload, signature)] != encoded:
        raise SystemExit(f"Noncanonical Base64 in {purpose} vector")
    (work / "public.der").write_bytes(public_key)
    (work / "signature.der").write_bytes(signature)
    subprocess.run(
        ["openssl", "pkey", "-pubin", "-inform", "DER", "-in", "public.der", "-pubout", "-out", "public.pem"],
        cwd=work,
        check=True,
    )
    message = envelope(1, payload) if purpose == "device" else payload
    changed = list(device_cases(payload) if purpose == "device" else rules_cases(payload, public_key))
    cases = [("original", message, "public.pem", True), ("other public key", message, "other.pem", False)]
    cases.extend((name, tampered, "public.pem", False) for name, tampered in changed)
    for name, case_message, public_file, expected in cases:
        (work / "message.bin").write_bytes(case_message)
        result = subprocess.run(
            ["openssl", "dgst", "-sha256", "-verify", public_file, "-signature", "signature.der", "message.bin"],
            cwd=work,
            capture_output=True,
        )
        reported_success = result.returncode == 0 and result.stdout.strip() == b"Verified OK"
        if reported_success != expected or (not expected and b"Verification failure" not in result.stdout):
            raise SystemExit(f"Unexpected OpenSSL result for {purpose} / {name}: {result}")

    (work / "message.bin").write_bytes(message)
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
    print(f"A5_OPENSSL_PASS {purpose} valid context={len(changed)} wrong_key malformed_der malformed_spki")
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
