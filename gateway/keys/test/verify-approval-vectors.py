import base64
import hashlib
import json
import pathlib
import subprocess
import sys
import tempfile


def canonical(value):
    if isinstance(value, dict):
        names = sorted(value, key=lambda name: name.encode("utf-16-be"))
        return "{" + ",".join(canonical(name) + ":" + canonical(value[name]) for name in names) + "}"
    if isinstance(value, list):
        return "[" + ",".join(map(canonical, value)) + "]"
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"), allow_nan=False)


def verify_vectors():
    directory = pathlib.Path(__file__).parent / "vectors" / "approval"
    paths = sorted(directory.glob("*.json"))
    expected = {"account-change", "account-create", "delete", "order", "send"}
    assert {path.stem for path in paths} == expected, "Expected one fixture per approval action"
    with tempfile.TemporaryDirectory() as work:
        root = pathlib.Path(work)
        public = root / "public.der"
        signature = root / "signature.der"
        verify = ["openssl", "dgst", "-sha256", "-keyform", "DER", "-verify", str(public),
                  "-signature", str(signature)]
        for path in paths:
            vector = json.loads(path.read_text(encoding="utf-8"))
            frame = vector["frame"]
            message = canonical(frame).encode("utf-8")
            assert message.hex() == vector["signing_bytes_hex"], path.name
            spki = base64.b64decode(vector["public_key_spki_base64"], validate=True)
            assert hashlib.sha256(spki).hexdigest() == vector["key_id"], path.name
            public.write_bytes(spki)
            signature.write_bytes(base64.b64decode(vector["signature_der_base64"], validate=True))
            subprocess.run(verify, input=message, stdout=subprocess.PIPE, check=True)

            frame["summary"]["target"] += "-changed"
            assert subprocess.run(verify, input=canonical(frame).encode("utf-8"), capture_output=True).returncode == 1

            print(path.stem, vector["signing_bytes_hex"], vector["public_key_spki_base64"], vector["key_id"],
                  vector["signature_der_base64"], sep="\t")
    print(f"A18 OpenSSL verified {len(paths)} approval vectors and rejected changed targets", file=sys.stderr)


if __name__ == "__main__":
    verify_vectors()
