"""Apply and verify the offline policy for the pinned, real Core app."""

from html.parser import HTMLParser
import json
from pathlib import Path
import sys
from zipfile import ZipFile


POLICY = (
    "default-src 'self'; connect-src 'self'; script-src 'self' 'unsafe-inline' 'wasm-unsafe-eval'; "
    "style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; font-src 'self' data:; "
    "worker-src 'self' blob:; media-src 'self' blob:; frame-src 'none'; object-src 'none'; "
    "base-uri 'none'; form-action 'none'"
)
START_PATH = "/lemma/?demo=1"
PACKAGE = "io.github.mymayankyadav.lemma.canary"


class Entry(HTMLParser):
    def __init__(self):
        super().__init__()
        self.modules = []
        self.policies = []

    def handle_starttag(self, tag, attrs):
        fields = dict(attrs)
        if tag == "script" and fields.get("type") == "module" and fields.get("src"):
            self.modules.append(fields["src"])
        if tag == "meta" and (fields.get("http-equiv") or "").lower() == "content-security-policy":
            self.policies.append(fields.get("content"))


def replace_source(path, expected, replacement):
    original = path.read_text()
    if original.count(expected) != 1:
        raise ValueError(f"Pinned Core source seam changed in {path.name}")
    path.write_text(original.replace(expected, replacement))


def source(root):
    replace_source(root / "data/mode.ts",
                   "export function getMode():DataMode{return selectedDemo()?'demo':'live'}",
                   "export function getMode():DataMode{return 'demo'}")
    replace_source(root / "main.tsx",
                   " // N123: the Android app's system surfaces load only inside the app, after the first render.\n"
                   " if(nativeApp)void import('./platform/start').then(platform=>platform.startNative()).catch(()=>undefined)\n",
                   "")
    replace_source(root / "app/App.tsx", "import {trackPendingInbox}",
                   "import {installCanaryBack} from '../platform/canary-back'\nimport {trackPendingInbox}")
    replace_source(root / "app/App.tsx", "export default function App(){",
                   "installCanaryBack(() => router.state.location.pathname, () => void router.navigate(-1),\n"
                   " () => void router.navigate('/', {replace:true}));\n"
                   "export default function App(){")


def bundle(path):
    original = path.read_text()
    entry = Entry()
    entry.feed(original)
    if original.count("<head>") != 1 or entry.policies or not entry.modules:
        raise ValueError("Expected the compiled Core document and a single head")
    meta = f'<meta http-equiv="Content-Security-Policy" content="{POLICY}">'
    path.write_text(original.replace("<head>", "<head>\n" + meta, 1))


def apk(path, package=PACKAGE):
    with ZipFile(path) as archive:
        assets = "assets/"
        root = assets + "public"
        index = archive.read(root + "/lemma/index.html")
        if archive.read(root + "/index.html") != index:
            raise ValueError("Core entry documents disagree")
        entry = Entry()
        entry.feed(index.decode())
        if entry.policies != [POLICY] or not entry.modules:
            raise ValueError("Missing Core entry modules or offline policy")
        for module in entry.modules:
            if not module.startswith("/lemma/assets/"):
                raise ValueError("Unexpected entry module location")
            archive.getinfo(root + module)
        config = json.loads(archive.read(assets + "capacitor.config.json"))
        if config["appId"] != package or config["server"] != {
            "hostname": "localhost", "androidScheme": "https", "appStartPath": START_PATH,
        } or config["android"] != {"allowMixedContent": False, "webContentsDebuggingEnabled": False}:
            raise ValueError("Unexpected canary bridge configuration")
        if json.loads(archive.read(assets + "capacitor.plugins.json")) != []:
            raise ValueError("Unexpected native plugins")
        if root + "/lemma/navigation.js" in archive.namelist():
            raise ValueError("Legacy preview code must not be in the feature APK")


if __name__ == "__main__":
    {"source": source, "bundle": bundle, "apk": apk}[sys.argv[1]](Path(sys.argv[2]))
