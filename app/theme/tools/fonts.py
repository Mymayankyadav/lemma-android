"""Rebuild the Latin Android resources from the immutable app font subsets."""
import hashlib
import io
import json
import subprocess
import sys
import types
from pathlib import Path

# FontTools uses Brotli to read WOFF2. Use Node's bundled decoder so the
# conversion does not need a second Python package.
brotli = types.ModuleType("brotli")
brotli.decompress = lambda data: subprocess.check_output(
    ["node", "-e", "process.stdout.write(require('node:zlib').brotliDecompressSync(require('node:fs').readFileSync(0)))"],
    input=data,
)
sys.modules["brotli"] = brotli

from fontTools.ttLib import TTFont
from fontTools.varLib.instancer import instantiateVariableFont

CORE = "5bde5337f1ca630fde9111eda5820cddeceee9cd"
FACES = (
    ("body_regular", "instrument-sans-normal-400-latin", "Lemma Native Body", "Regular", 400),
    ("body_semibold", "instrument-sans-normal-400-latin", "Lemma Native Body", "SemiBold", 600),
    ("display_medium", "newsreader-normal-500-latin", "Lemma Native Display", "Medium", 500),
    ("display_italic", "newsreader-italic-400-latin", "Lemma Native Display", "Italic", None),
    ("math_regular", "stix-two-text-normal-400-latin", "Lemma Native Math Text", "Regular", None),
    ("math_italic", "stix-two-text-italic-400-latin", "Lemma Native Math Text", "Italic", None),
    ("numbers_regular", "ibm-plex-mono-normal-400-latin", "Lemma Native Numbers", "Regular", None),
)


def source(core, name):
    return subprocess.check_output(["git", "-C", core, "show", f"{CORE}:public/fonts/v7/{name}"])


def rename(font, family, style):
    # Replace the names used for font selection and display, including Plex's
    # reserved name. Keep copyright, attribution and license records.
    names = font["name"]
    full = f"{family} {style}"
    ps = f"{family.replace(' ', '')}-{style}"
    replacement = {1: family, 2: style, 3: ps, 4: full, 6: ps, 16: family, 17: style, 18: full,
                   20: ps, 21: family, 22: style, 25: family.replace(" ", "")}
    for record in names.names[:]:
        if record.nameID in replacement:
            record.string = replacement[record.nameID].encode(record.getEncoding())


def main(core, repo):
    resources = repo / "res/font"
    licenses = repo / "app/theme/licenses"
    resources.mkdir(parents=True, exist_ok=True)
    licenses.mkdir(parents=True, exist_ok=True)
    for font in ("instrumentsans", "newsreader", "stixtwotext", "ibmplexmono"):
        name = f"{font}-OFL.txt"
        (licenses / name).write_bytes(source(core, name))
    proofs = {}
    for resource, input_name, family, style, weight in FACES:
        name = f"{input_name}.woff2"
        data = source(core, name)
        font = TTFont(io.BytesIO(data), recalcTimestamp=False)
        cmap = set(font.getBestCmap())
        if not all(ord(character) in cmap for character in "Az09") or any(0x370 <= cp <= 0x3FF for cp in cmap):
            raise ValueError(f"Unexpected Latin glyph coverage for {name}")
        if "fvar" in font:
            limits = {axis.axisTag: axis.defaultValue for axis in font["fvar"].axes}
            if weight is not None:
                limits["wght"] = weight
            font = instantiateVariableFont(font, limits, inplace=True)
        rename(font, family, style)
        font.flavor = None
        out = resources / f"{resource}.ttf"
        font.save(out)
        if set(TTFont(out).getBestCmap()) != cmap:
            raise ValueError(f"Glyph coverage changed during conversion of {name}")
        proofs[out.name] = {
            "source": name,
            "sourceSha256": hashlib.sha256(data).hexdigest(),
            "ttfSha256": hashlib.sha256(out.read_bytes()).hexdigest(),
        }
    print(json.dumps(proofs, indent=2))


if __name__ == "__main__":
    main(sys.argv[1], Path(sys.argv[2]))
