#!/usr/bin/env python3
"""Verify all published A5 result vectors with OpenSSL and emit inputs for the Java checks."""

import argparse
import base64
import hashlib
import json
import struct
import subprocess
import sys
import tempfile
from pathlib import Path
from uuid import UUID


CORE_HEAD = "2ed68a65593dd7ba387a1cb88d8df48b193e75b9"
VECTOR_DIR = Path(__file__).with_name("vectors")
FIXTURES = {
    1: ("contracts/v1/device-result.fixtures.json", "valid", 13),
    2: ("contracts/v2/device-tab-command.fixtures.json", "validResults", 1),
}


def signing_frame(context, result_bytes):
    session = context["session_id"]
    payload = (
        b"lemma.device-result.v1\0"
        + UUID(context["account_id"]).bytes
        + UUID(context["device_id"]).bytes
        + UUID(context["command_id"]).bytes
        + (b"\x00" if session is None else b"\x01" + UUID(session).bytes)
        + hashlib.sha256(result_bytes).digest()
    )
    return b"lemma.a5.local\0\x01\x01" + struct.pack(">I", len(payload)) + payload


def read_core_fixtures(checkout, version):
    source, examples, count = FIXTURES[version]
    fixtures = json.loads(subprocess.check_output(["git", "-C", checkout, "show", f"{CORE_HEAD}:{source}"]))
    if len(fixtures[examples]) != count:
        raise SystemExit(f"Unexpected example count in pinned Core {source}")
    return fixtures


def verify_vector(path, version, index, fixtures, work):
    vector = json.loads(path.read_text(encoding="utf-8"))
    context = vector["context"]
    result_bytes = vector["result_json"].encode("utf-8")
    result = json.loads(result_bytes)
    if result["protocol_version"] != version or result["command_id"] != context["command_id"]:
        raise SystemExit(f"{path.name}: result version or command ID does not match")
    if version == 2 and context["session_id"] is None:
        raise SystemExit(f"{path.name}: v2 result requires a session")
    if fixtures is not None:
        _, examples, _ = FIXTURES[version]
        if result != fixtures[examples][index]:
            raise SystemExit(f"{path.name}: result differs from pinned Core example")
        if version == 2:
            command = fixtures["valid"][index]
            for field in ("device_id", "command_id", "session_id"):
                if context[field] != command[field]:
                    raise SystemExit(f"{path.name}: {field} differs from pinned Core command")

    frame = signing_frame(context, result_bytes)
    if frame.hex() != vector["signing_bytes_hex"]:
        raise SystemExit(f"{path.name}: published bytes do not match the signing frame")

    public_key = work / "public.der"
    signature = work / "signature.der"
    public_key.write_bytes(base64.b64decode(vector["public_key_spki_base64"], validate=True))
    signature.write_bytes(base64.b64decode(vector["signature_der_base64"], validate=True))
    checked = subprocess.run(
        ["openssl", "dgst", "-sha256", "-verify", str(public_key), "-signature", str(signature)],
        input=frame,
        capture_output=True,
    )
    if checked.returncode != 0 or checked.stdout.strip() != b"Verified OK":
        raise SystemExit(f"{path.name}: OpenSSL signature verification failed")

    # The host JVM compiles against Android stubs, so pass decoded JSON input without an Android JSON parser.
    print("\t".join((
        path.stem,
        context["account_id"],
        context["device_id"],
        context["command_id"],
        context["session_id"] or "",
        base64.b64encode(result_bytes).decode("ascii"),
        vector["signing_bytes_hex"],
        vector["device_key"],
        vector["public_key_spki_base64"],
        vector["signature_der_base64"],
    )))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("core_checkout", nargs="?", type=Path, help="Compare results with the pinned Core fixtures")
    args = parser.parse_args()

    expected = {
        f"device-result-v{version}-{index:02}.json": (version, index)
        for version, (_, _, count) in FIXTURES.items()
        for index in range(count)
    }
    actual = {path.name for path in VECTOR_DIR.glob("device-result-*.json")}
    if actual != expected.keys():
        raise SystemExit(f"Device result vectors differ from the expected set: {sorted(actual ^ expected.keys())}")
    fixtures = {}
    if args.core_checkout is not None:
        fixtures = {version: read_core_fixtures(args.core_checkout, version) for version in FIXTURES}
    with tempfile.TemporaryDirectory() as directory:
        for name, (version, index) in expected.items():
            verify_vector(VECTOR_DIR / name, version, index, fixtures.get(version), Path(directory))
    print(f"A5_OPENSSL_RESULT_PASS {len(expected)} published vectors", file=sys.stderr)


if __name__ == "__main__":
    main()
