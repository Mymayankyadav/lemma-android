from argparse import ArgumentParser
from os import environ
from pathlib import Path
import re
from subprocess import check_output
import unittest
from xml.etree import ElementTree


ANDROID = '{http://schemas.android.com/apk/res/android}'
BROWSER = 'io.github.mymayankyadav.lemma.browser.BrowserActivity'
SOURCE = Path(__file__).resolve().parents[1] / 'src/main'


def attributes(element, child, attribute='name'):
    return {entry.attrib[ANDROID + attribute] for entry in element.findall(child)}


def check_packaged_browser(apk: Path):
    sdk = environ.get('ANDROID_HOME') or environ.get('ANDROID_SDK_ROOT')
    if not sdk:
        raise SystemExit('Set ANDROID_HOME to the Android SDK')
    aapt2 = Path(sdk) / 'build-tools/36.0.0/aapt2'
    manifest = check_output([aapt2, 'dump', 'xmltree', apk, '--file', 'AndroidManifest.xml'], text=True)
    package = re.search(r'^\s*A: package="([^"]+)"', manifest, re.MULTILINE)
    if package is None:
        raise SystemExit(f'Unable to read the manifest package from {apk}')
    application_id = package.group(1)

    components = {'activity': [], 'activity-alias': []}
    entry = None
    for raw_line in manifest.splitlines():
        line = raw_line.strip()
        if line.startswith('E: '):
            tag = line.split()[1]
            entry = {} if tag in components else None
            if entry is not None:
                components[tag].append(entry)
        elif entry is not None:
            attribute = re.match(r'A: http://schemas.android.com/apk/res/android:(\w+)\(0x[\da-f]+\)='
                                 r'(?:"([^"]*)"|([^ ]+))', line)
            if attribute:
                name, string, value = attribute.groups()
                entry[name] = string if string is not None else value

    alias_name = application_id + '.LemmaBrowserLauncher'
    activity = next((item for item in components['activity'] if item.get('name') == BROWSER), None)
    alias = next((item for item in components['activity-alias'] if item.get('name') == alias_name), None)
    missing = [name for name, entry in [(BROWSER, activity), (alias_name, alias)] if entry is None]
    if missing:
        raise SystemExit(f'{apk.name} is missing packaged browser components {", ".join(missing)}')
    if alias.get('targetActivity') != BROWSER:
        raise SystemExit(f'{apk.name} has a browser launcher alias with the wrong target')
    if activity.get('taskAffinity') != application_id + '.browser' or activity.get('supportsPictureInPicture') != 'true':
        raise SystemExit(f'{apk.name} did not package the browser task and picture-in-picture declaration')
    print(f'Packaged browser manifest passed for {apk.name}', flush=True)


class BrowserManifestTest(unittest.TestCase):
    def setUp(self):
        self.manifest = ElementTree.parse(SOURCE / 'AndroidManifest.xml')
        self.application = self.manifest.find('application')
        self.activity = self.application.find(f'activity[@{ANDROID}name="{BROWSER}"]')
        self.launcher = self.application.find('activity-alias')

    def test_browser_retains_its_own_resizable_pip_task(self):
        for attribute, value in {
            'taskAffinity': '${applicationId}.browser',
            'launchMode': 'singleTask',
            'documentLaunchMode': 'never',
            'resizeableActivity': 'true',
            'supportsPictureInPicture': 'true',
        }.items():
            self.assertEqual(value, self.activity.get(ANDROID + attribute))
        feature = self.manifest.find(f'uses-feature[@{ANDROID}name="android.software.picture_in_picture"]')
        self.assertEqual('false', feature.get(ANDROID + 'required'))

    def test_default_browser_handles_both_schemes_for_all_hosts(self):
        self.assertEqual('true', self.activity.get(ANDROID + 'exported'))
        filters = self.activity.findall('intent-filter')
        self.assertEqual(1, len(filters))
        self.assertEqual({'android.intent.action.VIEW'}, attributes(filters[0], 'action'))
        self.assertEqual({'android.intent.category.BROWSABLE', 'android.intent.category.DEFAULT'},
                         attributes(filters[0], 'category'))
        self.assertEqual({'http', 'https'}, attributes(filters[0], 'data', 'scheme'))
        self.assertTrue(all(set(data.attrib) == {ANDROID + 'scheme'} for data in filters[0].findall('data')))

    def test_launcher_alias_and_browser_are_disabled_together(self):
        self.assertEqual('${applicationId}.LemmaBrowserLauncher', self.launcher.get(ANDROID + 'name'))
        self.assertEqual(BROWSER, self.launcher.get(ANDROID + 'targetActivity'))
        self.assertEqual('true', self.launcher.get(ANDROID + 'exported'))
        filters = self.launcher.findall('intent-filter')
        self.assertEqual(1, len(filters))
        self.assertEqual({'android.intent.action.MAIN'}, attributes(filters[0], 'action'))
        self.assertEqual({'android.intent.category.LAUNCHER'}, attributes(filters[0], 'category'))
        self.assertEqual([], filters[0].findall('data'))
        self.assertEqual('@mipmap/lemma_browser_launcher', self.launcher.get(ANDROID + 'icon'))
        self.assertEqual('@string/lemma_browser_name', self.launcher.get(ANDROID + 'label'))
        for component in (self.activity, self.launcher):
            self.assertEqual('@bool/lemma_browser_enabled', component.get(ANDROID + 'enabled'))
        resources = ElementTree.parse(SOURCE / 'res/values/browser.xml')
        self.assertEqual('false', resources.findtext('bool[@name="lemma_browser_enabled"]'))
        self.assertEqual('Lemma Browser', resources.findtext('string[@name="lemma_browser_name"]'))


if __name__ == '__main__':
    parser = ArgumentParser()
    parser.add_argument('--apk', type=Path, help='Verify that a browser build packages the activity and launcher')
    args, test_args = parser.parse_known_args()
    if args.apk is not None:
        check_packaged_browser(args.apk)
    unittest.main(argv=[__file__, *test_args])
