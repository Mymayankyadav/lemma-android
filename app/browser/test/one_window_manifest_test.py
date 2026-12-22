"""A54: a package that would let the browser fall apart into two windows, or open its window to other apps, is refused."""
from contextlib import redirect_stdout
from io import StringIO
import unittest

from manifest_test import APP_ID, BROWSER, ENTRANCE, PRIVATE_WINDOW, check_packaged_browser
import packaged_manifest_test as packaged

PERMISSION = 'android:permission="android.permission.DUMP"'
TASK = f'android:taskAffinity="{APP_ID}.canary.browser"'
FILTER = '<intent-filter><action android:name="android.intent.action.VIEW" /></intent-filter>'


def private_window(attributes):
    return (f'<activity android:name="{PRIVATE_WINDOW}" android:launchMode="singleTop" android:persistableMode="persistNever" '
            f'android:process=":lemma_private" {attributes} /></application>')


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
        self.refused('without its entrance', (TASK + ' />', TASK + f'>{FILTER}</activity>'))

    def test_entrance_with_a_task_or_a_trace_is_rejected(self):
        for old, new in (('android:taskAffinity=""', TASK), ('android:noHistory="true"', ''),
                         ('android:excludeFromRecents="true"', ''),
                         ('android:theme="@android:style/Theme.NoDisplay"', '')):
            with self.subTest(old):
                self.refused('browser entrance', (old, new))

    def test_alias_that_opens_the_window_itself_is_rejected(self):
        self.refused('wrong target', (f'android:targetActivity="{ENTRANCE}"', f'android:targetActivity="{BROWSER}"'))

    def test_private_window_must_share_the_browser_task(self):
        with redirect_stdout(StringIO()):
            check_packaged_browser(self.apk(manifest_change=lambda text: text.replace(
                '</application>', private_window(f'android:exported="false" {TASK}'))))
        for attributes in ('android:exported="false"', f'android:exported="true" {TASK}',
                           f'android:exported="false" android:excludeFromRecents="true" {TASK}'):
            with self.subTest(attributes):
                self.refused('Private window', ('</application>', private_window(attributes)))


if __name__ == '__main__':
    unittest.main()
