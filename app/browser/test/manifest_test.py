from pathlib import Path
import unittest
from xml.etree import ElementTree


ANDROID = '{http://schemas.android.com/apk/res/android}'
BROWSER = 'io.github.mymayankyadav.lemma.browser.BrowserActivity'
SOURCE = Path(__file__).resolve().parents[1] / 'src/main'


def attributes(element, child, attribute='name'):
    return {entry.attrib[ANDROID + attribute] for entry in element.findall(child)}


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
    unittest.main()
