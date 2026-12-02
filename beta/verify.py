"""Verify Beta 1 package identity and constrain the local web payload."""

from html.parser import HTMLParser
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET
from zipfile import BadZipFile, ZipFile


class DocumentPolicy(HTMLParser):
    def __init__(self):
        super().__init__()
        self.policies = []

    def handle_starttag(self, tag, attributes):
        values = dict(attributes)
        if tag == "meta" and (values.get("http-equiv") or "").lower() == "content-security-policy":
            self.policies.append((values.get("content") or "").split(";"))


def web(root):
    if not (root / "index.html").is_file():
        raise ValueError("missing beta/web/index.html")
    policy = DocumentPolicy()
    policy.feed((root / "index.html").read_text())
    if len(policy.policies) != 1 or [
        directive.strip() for directive in policy.policies[0]
        if directive.strip().startswith("connect-src ")
    ] != ["connect-src 'none'"]:
        raise ValueError("missing network-denying CSP in beta/web/index.html")
    for path in root.rglob("*"):
        if path.is_symlink():
            raise ValueError(f"symlink in web payload: {path}")
        if path.is_dir():
            continue
        if path.suffix.lower() not in {".html", ".css", ".js", ".woff", ".woff2", ".svg", ".png", ".json", ".txt"}:
            raise ValueError(f"unexpected web payload file: {path}")


def assets(path):
    with ZipFile(path) as archive:
        root = archive.read("assets/public/index.html")
        entry = archive.read("assets/public/lemma/index.html")
        if root != entry:
            raise ValueError("the root and /lemma/ entry pages differ")
        for asset in ("navigation.js", "styles/beta.css"):
            archive.getinfo(f"assets/public/lemma/{asset}")


def apk(path):
    lines = path.read_text().splitlines()
    expected = {
        "package": "package: name='io.github.mymayankyadav.lemma.canary'",
        "label": "application-label:'Lemma Canary'",
        "launcher": "launchable-activity: name='io.github.mymayankyadav.lemma.canary.MainActivity'",
    }
    for name, prefix in expected.items():
        if not any(line.startswith(prefix) for line in lines):
            raise ValueError(f"unexpected Canary APK {name}")
    # AndroidX can insert a self-defined receiver permission on newer SDKs.
    allowed = "io.github.mymayankyadav.lemma.canary.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
    if any(re.match(r"uses-permission\b", line) and f"name='{allowed}'" not in line for line in lines):
        raise ValueError("unexpected Android permission")



def manifest(path):
    root = ET.parse(path).getroot()
    android = "{http://schemas.android.com/apk/res/android}"
    app = root.find("application")
    if app is None or app.get(android + "allowBackup") != "false":
        raise ValueError("Canary backups must be disabled")
    activities = app.findall("activity")
    if len(activities) != 1 or not activities[0].get(android + "name", "").endswith(".canary.MainActivity"):
        raise ValueError("expected a single Canary activity")
    filters = app.findall(".//intent-filter")
    if len(filters) != 1 or filters[0] not in activities[0].findall("intent-filter"):
        raise ValueError("only the launcher intent filter is permitted")
    if [node.get(android + "name") for node in filters[0].findall("action")] != ["android.intent.action.MAIN"]:
        raise ValueError("unexpected Canary intent action")
    if [node.get(android + "name") for node in filters[0].findall("category")] != ["android.intent.category.LAUNCHER"]:
        raise ValueError("unexpected Canary intent category")
    if filters[0].find("data") is not None:
        raise ValueError("Canary must not register deep links")
    if any(node.get(android + "exported") != "false"
           for node in app if node.tag in {"receiver", "service", "provider"}):
        raise ValueError("Canary must not export receivers, services, or providers")


if __name__ == "__main__":
    if len(sys.argv) != 3 or sys.argv[1] not in {"web", "assets", "apk", "manifest"}:
        raise SystemExit("usage: verify.py {web|assets|apk|manifest} PATH")
    try:
        {"web": web, "assets": assets, "apk": apk, "manifest": manifest}[sys.argv[1]](Path(sys.argv[2]))
    except (OSError, ValueError, ET.ParseError, BadZipFile, KeyError) as exc:
        raise SystemExit(f"Beta 1 validation failed: {exc}") from None
