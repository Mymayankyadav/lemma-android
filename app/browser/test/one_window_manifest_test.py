"""A54: a package that would let the browser fall apart into two windows, or open its window to other apps, is refused."""
from contextlib import redirect_stdout
from io import StringIO
import unittest

from manifest_test import APP_ID, BROWSER, ENTRANCE, PRIVATE_WINDOW, check_packaged_browser
import packaged_manifest_test as packaged

PERMISSION = 'android:permission="android.permission.DUMP"'
SEPARATE = f'android:taskAffinity="{APP_ID}.canary.browser"'
FILTER = '<intent-filter><action android:name="android.intent.action.VIEW" /></intent-filter>'


class OneWindowManifestTest(unittest.TestCase):
    setUp = packaged.PackagedBrowserManifestTest.setUp
    apk = packaged.PackagedBrowserManifestTest.apk

    def refused(self, message, *replacements):
        def change(text):
            for old, new in replacements:
                self.assertIn(old, text)
                text = text.replace(old, new)
            return text
        with self.assertRaisesRegex(SystemExit, message):
            check_packaged_browser(self.apk(manifest_change=change))

    def test_window_without_its_permission_is_rejected(self):
        self.refused('start the browser window by name', (PERMISSION, ''))
        self.refused('start the browser window by name', (PERMISSION, 'android:permission="android.permission.INTERNET"'))

    def test_window_that_would_close_private_tabs_is_rejected(self):
        self.refused('browser task', ('android:launchMode="singleTop"', 'android:launchMode="singleTask"'))

    def test_window_with_a_link_filter_is_rejected(self):
        self.refused('without its entrance', ('android:supportsPictureInPicture="true" />',
                                                f'android:supportsPictureInPicture="true">{FILTER}</activity>'))

    def test_entrance_with_a_task_or_a_trace_is_rejected(self):
        for old, new in (('android:taskAffinity=""', SEPARATE), ('android:noHistory="true"', ''),
                         ('android:excludeFromRecents="true"', ''),
                         ('android:theme="@android:style/Theme.NoDisplay"', '')):
            with self.subTest(old):
                self.refused('browser entrance', (old, new))

    def test_alias_that_opens_the_window_itself_is_rejected(self):
        self.refused('wrong target', (f'android:targetActivity="{ENTRANCE}"', f'android:targetActivity="{BROWSER}"'))

    def test_private_window_must_share_the_browser_task(self):
        with redirect_stdout(StringIO()):
            check_packaged_browser(self.apk())
        original = packaged.PRIVATE
        for attributes in (f'android:exported="false" {SEPARATE}', 'android:exported="true"',
                           'android:exported="false" android:excludeFromRecents="true"'):
            with self.subTest(attributes):
                self.refused('Private window', (original, original.replace('android:exported="false"', attributes)))
        self.refused('Private window', (original, ''))

    def test_both_windows_inherit_the_app_name_and_icon(self):
        for name in (BROWSER, PRIVATE_WINDOW):
            marker = f'android:name="{name}"'
            for attribute in ('android:label="Other"', 'android:icon="@mipmap/lemma_browser_launcher"'):
                with self.subTest(name=name, attribute=attribute):
                    self.refused('window overrides', (marker, marker + ' ' + attribute))

    def test_only_the_launcher_can_enter_main_directly(self):
        launcher = packaged.LAUNCHER
        self.refused('MainActivity must be singleTop', (launcher, launcher.replace('singleTop', 'singleTask')))
        self.refused('launcher filter only', (launcher, launcher.replace('</activity>', FILTER + '</activity>')))
        self.refused('MainActivity must be singleTop', (launcher, launcher.replace('<activity ', f'<activity {SEPARATE} ')))
        self.refused('unsafe LemmaEntrance', (packaged.DOOR, packaged.DOOR.replace('android:noHistory="true"', '')))


if __name__ == '__main__':
    unittest.main()
