"""Stage and verify the separate offline appearance build."""

import hashlib
import json
from pathlib import Path
import shutil
import sys
import xml.etree.ElementTree as ET
from zipfile import ZipFile

KIT = Path(__file__).resolve().parent
sys.path.insert(0, str(KIT.parent))
import configure

PACKAGE = configure.PACKAGE + ".preflight"
LAUNCHER = configure.PACKAGE + ".AppearanceActivity"
JAVA_PACKAGE = Path("io/github/mymayankyadav/lemma/canary")
ANDROID = "{http://schemas.android.com/apk/res/android}"
VERIFICATION = "https://schema.gradle.org/dependency-verification"
NS = "{" + VERIFICATION + "}"


def source(root):
    shutil.copyfile(KIT / "web/NativeAppearancePreview.tsx", root / "platform/NativeAppearancePreview.tsx")
    settings = root / "features/settings/v7/SettingsV7.tsx"
    configure.replace_source(settings, "function Appearance({settings}",
                             "import {NativeAppearancePreview} from '../../../platform/NativeAppearancePreview';\n"
                             "function Appearance({settings}")
    configure.replace_source(settings, '  {isFlagOn(\'v7Paper\')&&<PaperChoice/>}',
                             '  <NativeAppearancePreview/>\n  {isFlagOn(\'v7Paper\')&&<PaperChoice/>}')
    shutil.copyfile(KIT / "web/localPadSave.ts", root / "platform/localPadSave.ts")
    pad = root / "features/pad/LocalPadWorkspace.tsx"
    configure.replace_source(pad, "import {useState} from 'react';", "import {useEffect, useRef, useState} from 'react';")
    configure.replace_source(pad, "  const [exporting, setExporting] = useState(false);",
                             """  const [exporting, setExporting] = useState(false);
  const saveLifetime = useRef<AbortController>(null);
  useEffect(() => {
    const lifetime = new AbortController();
    saveLifetime.current = lifetime;
    return () => {
      lifetime.abort();
      saveLifetime.current = null;
    };
  }, []);""")
    configure.replace_source(pad, "import {isNative} from '../../platform/native';",
                             "import {isNative} from '../../platform/native';\n"
                             "import {saveLocalPad} from '../../platform/localPadSave';")
    configure.replace_source(pad, """        const {shareFile} = await import('../../platform/files');
        const blob = new Blob([file.contents], {type: file.type.split(';')[0]});
        if (!await shareFile(blob, file.filename, 'Save your Local Pad', canExport)) throw new Error('Share sheet unavailable');
        setResult('Choose where to save your Pad.');""", """        setResult('');
        const lifetime = saveLifetime.current;
        if (!lifetime) return;
        const outcome = await saveLocalPad(format, file.contents, lifetime.signal);
        if (outcome === 'detached') return;
        setResult(outcome === 'saved' ? 'Pad copy saved.' : outcome === 'cancelled'
          ? 'Save As cancelled. Your Pad is unchanged.' : 'Could not save a Pad copy. Your Pad is unchanged.');""")
    stage_pad_restore(root / "features/pad/LocalPadDraftPanel.tsx")


def stage_pad_restore(panel):
    configure.replace_source(panel, "import {useEffect, useId, useRef, useState, type ChangeEvent} from 'react';",
                             "import {useEffect, useRef, useState} from 'react';\n"
                             "import {readLocalPad} from '../../platform/localPadSave';")
    configure.replace_source(panel, """  const inputId = useId();
  useEffect(() => () => {version.current++;}, []);""", """  const [importing, setImporting] = useState(false);
  const importLifetime = useRef<AbortController>(null);
  useEffect(() => {
    const lifetime = new AbortController();
    importLifetime.current = lifetime;
    setImporting(false);
    setCandidate(null);
    setFileStatus('');
    return () => {
      version.current++;
      lifetime.abort();
      importLifetime.current = null;
    };
  }, [session]);""")
    configure.replace_source(panel, """  async function chooseFile(event: ChangeEvent<HTMLInputElement>) {
    const token = ++version.current, file = event.currentTarget.files?.[0];
    event.currentTarget.value = '';
    setCandidate(null);
    if (!file) {setFileStatus(''); return;}
    if (file.size > PAD_BACKUP_MAX_BYTES) {setFileStatus('Choose a Pad JSON backup no larger than 1 MB.'); return;}
    setFileStatus('Reading the backup…');
    try {
      const draft = await readPadBackup(file);
      if (token !== version.current || session.snapshot().status === 'scope-changed') return;
      setCandidate({source: 'backup', draft});
      setFileStatus('');
    } catch {
      if (token === version.current) setFileStatus('Could not read that Pad backup. Your current work is unchanged.');
    }
  }""", """  async function chooseFile() {
    const lifetime = importLifetime.current;
    if (!lifetime || importing || session.snapshot().status === 'scope-changed') return;
    const token = ++version.current;
    const active = () => token === version.current && !lifetime.signal.aborted
      && session.snapshot().status !== 'scope-changed';
    setImporting(true);
    setCandidate(null);
    setFileStatus('');
    try {
      const result = await readLocalPad(lifetime.signal);
      if (!active() || result.status === 'detached') return;
      if (result.status === 'cancelled') {
        setFileStatus('Import cancelled. Your current work is unchanged.');
        return;
      }
      if (result.status !== 'read') throw new Error('No local Pad backup available');
      if (result.file.size > PAD_BACKUP_MAX_BYTES) {
        setFileStatus('Choose a Pad JSON backup no larger than 1 MB.');
        return;
      }
      const draft = await readPadBackup(result.file);
      if (!active()) return;
      setCandidate({source: 'backup', draft});
    } catch {
      if (active()) setFileStatus('Could not read that Pad backup. Your current work is unchanged.');
    } finally {
      if (!lifetime.signal.aborted) setImporting(false);
    }
  }""")
    configure.replace_source(panel, """    <label htmlFor={inputId}>Import a Pad JSON backup</label>
    <input id={inputId} type="file" accept="application/json,.json" onChange={event => {void chooseFile(event);}}/>""",
                             """    <Button disabled={importing || state.status === 'saving'}
      onClick={event => {if (event.nativeEvent.isTrusted) void chooseFile();}}>Import a Pad JSON backup</Button>""")


def merge_pins(host, qualified, allowed):
    ET.register_namespace("", VERIFICATION)
    target = ET.parse(host)
    existing = target.find(f"{NS}components")
    components = {
        tuple(component.attrib[key] for key in ("group", "name", "version")): component for component in existing
    }
    approved = ET.parse(qualified).find(f"{NS}components")
    for component in approved:
        group, name, version = (component.attrib[key] for key in ("group", "name", "version"))
        if not allowed(group, name):
            continue
        previous = components.get((group, name, version))
        if previous is None:
            existing.append(component)
            continue
        artifacts = {artifact.attrib["name"]: artifact for artifact in previous}
        for artifact in component:
            filename = artifact.attrib["name"]
            known = artifacts.get(filename)
            if known is None:
                previous.append(artifact)
            elif {item.attrib["value"] for item in known} != {item.attrib["value"] for item in artifact}:
                raise ValueError(f"Conflicting SHA-256 sets for {group}:{name}:{version}:{filename}")
    ET.indent(target, space="  ")
    target.write(host, encoding="utf-8", xml_declaration=True)


def runtime_family(group, name):
    return (group.startswith("androidx.") or group == "org.jetbrains.kotlinx"
            or (group == "org.jetbrains.kotlin" and name.startswith("kotlin-stdlib"))
            or (group, name) == ("org.jetbrains", "annotations"))


def aar(theme):
    # Exact 27 artifacts used by AGP 8.11.1 AAR annotation extraction, retained
    # from Browser B2/B5 at 09a2c5ae455b83daf88f73f25a5c868e75327e9b.
    merge_pins(theme / "gradle/verification-metadata.xml", KIT / "aar-build-verification.xml",
               lambda group, name: True)


def host(android, theme):
    app = android / "app"
    for src_path, name in [
        ("src/main/java", "AppearanceActivity.java"),
        ("src/main/java", "AppearanceRequest.java"),
        ("src/main/java", "PadDocuments.java"),
        ("src/main/java", "PadBackupRead.java"),
        ("src/main/java", "PadSavePayload.java"),
        ("src/androidTest/java", "AppearanceInstrumentation.java"),
        ("src/androidTest/java", "PadSaveInstrumentation.java"),
        ("src/androidTest/java", "PadRestoreInstrumentation.java"),
        ("src/androidTest/java", "NativeWorkflowsInstrumentation.java"),
    ]:
        shutil.copyfile(KIT / "host" / name, app / src_path / JAVA_PACKAGE / name)
    inputs = app / "src/androidTest/assets"
    inputs.mkdir(exist_ok=True)
    shutil.copyfile(theme / "fixture/src/main/assets/core-palettes.json", inputs / "core-palettes.json")
    shutil.copyfile(KIT / "host/appearance.gradle", app / "appearance.gradle")
    with (app / "build.gradle").open("a") as output:
        output.write("\napply from: 'appearance.gradle'\n")
    configure.replace_source(app / "src/main/AndroidManifest.xml", 'android:name=".MainActivity"',
                             'android:name=".AppearanceActivity"')
    configure.replace_source(app / "src/main/AndroidManifest.xml", "    <application",
                             """    <queries>
        <package android:name="com.android.documentsui" />
        <package android:name="com.google.android.documentsui" />
        <provider android:authorities="com.android.externalstorage.documents" />
    </queries>
    <application""")
    main = app / "src/main/java" / JAVA_PACKAGE / "MainActivity.java"
    configure.replace_source(main, "        bridge.setWebViewClient(new BridgeWebViewClient(bridge) {",
                             """        bridge.setWebViewClient(new BridgeWebViewClient(bridge) {
            @Override public void doUpdateVisitedHistory(WebView view, String url, boolean reload) {
                super.doUpdateVisitedHistory(view, url, reload);
                bundledHistoryChanged(url);
            }
""")
    configure.replace_source(main, "    protected boolean closeLocalSurface() { return false; }",
                             "    protected void bundledHistoryChanged(String url) {}\n\n"
                             "    protected boolean closeLocalSurface() { return false; }")
    configure.replace_source(app / "src/main/res/values/canary.xml", '>Lemma Canary<',
                             '>Lemma Appearance Canary<')
    cap = app / "src/main/assets/capacitor.config.json"
    config = json.loads(cap.read_text())
    config.update(appId=PACKAGE, appName="Lemma Appearance Canary")
    cap.write_text(json.dumps(config, indent=2) + "\n")
    pins = android / "gradle/verification-metadata.xml"
    merge_pins(pins, theme / "gradle/verification-metadata.xml", runtime_family)
    merge_pins(pins, KIT / "host-runtime-verification.xml", runtime_family)


def apk(path, badging, manifest, theme):
    if path.stat().st_size > 70 * 1024 * 1024:
        raise ValueError("Appearance APK exceeds 70 MiB")
    configure.apk(path, PACKAGE)
    rows = badging.read_text().splitlines()
    for prefix in (f"package: name='{PACKAGE}'", f"launchable-activity: name='{LAUNCHER}'",
                   "sdkVersion:'30'", "targetSdkVersion:'36'"):
        if not any(row.startswith(prefix) for row in rows):
            raise ValueError(f"Missing expected appearance APK metadata: {prefix}")
    permitted = f"uses-permission: name='{PACKAGE}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION'"
    permissions = [row for row in rows if row.startswith("uses-permission")]
    if permissions != [permitted]:
        raise ValueError(f"Unexpected permissions: {permissions}")

    root = ET.parse(manifest).getroot()
    queries = root.find("queries")
    if queries is None or {(node.tag, tuple(node.attrib.items())) for node in queries} != {
        ("package", ((ANDROID + "name", "com.android.documentsui"),)),
        ("package", ((ANDROID + "name", "com.google.android.documentsui"),)),
        ("provider", ((ANDROID + "authorities", "com.android.externalstorage.documents"),)),
    }:
        raise ValueError("Unexpected document picker visibility")
    application = root.find("application")
    if (application is None or application.get(ANDROID + "allowBackup") != "false"
            or application.get(ANDROID + "usesCleartextTraffic") != "false"):
        raise ValueError("Appearance host must disallow backup and cleartext")
    activities = application.findall("activity")
    filters = application.findall(".//intent-filter")
    if (len(activities) != 1 or activities[0].get(ANDROID + "name") != LAUNCHER
            or activities[0].get(ANDROID + "exported") != "true" or len(filters) != 1
            or filters[0] not in activities[0].findall("intent-filter") or filters[0].find("data") is not None
            or [n.get(ANDROID + "name") for n in filters[0].findall("action")] != ["android.intent.action.MAIN"]
            or [n.get(ANDROID + "name") for n in filters[0].findall("category")] != ["android.intent.category.LAUNCHER"]):
        raise ValueError("Unexpected appearance launcher")
    if any(node.get(ANDROID + "exported") != "false" for node in application
           if node.tag in {"activity-alias", "receiver", "service", "provider"}):
        raise ValueError("Unexpected exported component")

    with ZipFile(path) as artifact:
        names = artifact.namelist()
        if any(name.endswith("/pad-fixture.js") for name in names):
            raise ValueError("Pad importer test fixture entered the application APK")
        packaged = sorted(name for name in names if name.startswith("lib/"))
        expected = [f"lib/{abi}/libandroidx.graphics.path.so"
                    for abi in ("arm64-v8a", "armeabi-v7a", "x86", "x86_64")]
        if packaged != expected:
            raise ValueError(f"Unexpected APK native ABI entries: {packaged}")
        for name in packaged:
            print(f"{hashlib.sha256(artifact.read(name)).hexdigest()}  {name}")
        for filename in ("instrumentsans-OFL.txt", "newsreader-OFL.txt", "stixtwotext-OFL.txt",
                         "ibmplexmono-OFL.txt", "font-provenance.json"):
            if artifact.read(f"assets/{filename}") != (theme / "licenses" / filename).read_bytes():
                raise ValueError(f"Packaged font provenance differs from A15: {filename}")
    print("Appearance APK verified: offline assets, sole launcher, scoped graphics-path ABI entries, four OFL files")


if __name__ == "__main__":
    {"source": source, "aar": aar, "host": host, "apk": apk}[sys.argv[1]](*(Path(arg) for arg in sys.argv[2:]))
