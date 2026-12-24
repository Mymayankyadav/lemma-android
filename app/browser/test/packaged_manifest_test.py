"""Compile real manifest fixtures so APK checks cannot pass on source XML alone."""
from contextlib import redirect_stdout
from io import StringIO
from os import environ
from pathlib import Path
from shutil import copytree
from subprocess import run
from tempfile import TemporaryDirectory
import unittest

from manifest_test import APP_ID, MAIN, PRIVATE_WINDOW, SOURCE, WORKSPACE_ENTRANCE, check_packaged_browser


PRIVATE = (f'<activity android:name="{PRIVATE_WINDOW}" android:launchMode="singleTop" android:persistableMode="persistNever" '
           'android:process=":lemma_private" android:exported="false" />')
LAUNCHER = (f'<activity android:name="{MAIN}" android:launchMode="singleTop" android:exported="true">'
            '<intent-filter><action android:name="android.intent.action.MAIN" />'
            '<category android:name="android.intent.category.LAUNCHER" /></intent-filter></activity>')
DOOR = (f'<activity android:name="{WORKSPACE_ENTRANCE}" android:taskAffinity="" android:exported="true" '
        'android:theme="@android:style/Theme.NoDisplay" android:persistableMode="persistNever" '
        'android:noHistory="true" android:excludeFromRecents="true" />')


class PackagedBrowserManifestTest(unittest.TestCase):
    def setUp(self):
        self.temporary = TemporaryDirectory(prefix='a7-packaged-manifest-')
        self.addCleanup(self.temporary.cleanup)
        self.directory = Path(self.temporary.name)
        self.sdk = Path(environ.get('ANDROID_HOME') or environ['ANDROID_SDK_ROOT'])
        self.aapt = self.sdk / 'build-tools/36.0.0/aapt2'

    def apk(self, *, canary=True, enabled=True, manifest_change=lambda text: text, minimum='26'):
        package = APP_ID + ('.canary' if canary else '')
        copytree(SOURCE / 'res', self.directory / 'res', dirs_exist_ok=True)
        if int(minimum) < 26:
            (self.directory / 'res/mipmap-anydpi').rename(self.directory / 'res/mipmap-anydpi-v26')
        flags = self.directory / 'res/values/browser.xml'
        flags.write_text(flags.read_text().replace(
            '<bool name="lemma_browser_enabled">false</bool>',
            f'<bool name="lemma_browser_enabled">{str(enabled).lower()}</bool>'))
        manifest = (SOURCE / 'AndroidManifest.xml').read_text()
        manifest = manifest.replace('<manifest ', f'<manifest package="{package}" ')
        manifest = manifest.replace('${applicationId}', package)
        windows = LAUNCHER + DOOR + (PRIVATE if canary else '')
        manifest = manifest.replace('</application>', windows + '</application>')
        (self.directory / 'AndroidManifest.xml').write_text(manifest_change(manifest))
        resources = self.directory / 'resources.zip'
        apk = self.directory / 'fixture.apk'
        run([self.aapt, 'compile', '--dir', self.directory / 'res', '-o', resources], check=True)
        run([self.aapt, 'link', '-I', self.sdk / 'platforms/android-36/android.jar',
             '--manifest', self.directory / 'AndroidManifest.xml', '--min-sdk-version', minimum,
             '-o', apk, resources], check=True)
        return apk

    def test_canary_resource_really_enables_both_packaged_components(self):
        with redirect_stdout(StringIO()):
            check_packaged_browser(self.apk())

    def test_community_resource_keeps_both_packaged_components_off(self):
        with redirect_stdout(StringIO()):
            check_packaged_browser(self.apk(canary=False, enabled=False))

    def test_disabled_canary_is_rejected(self):
        with self.assertRaisesRegex(SystemExit, 'browser enablement'):
            check_packaged_browser(self.apk(enabled=False))

    def test_enabled_community_is_rejected(self):
        with self.assertRaisesRegex(SystemExit, 'browser enablement'):
            check_packaged_browser(self.apk(canary=False))

    def test_missing_alias_is_rejected(self):
        with self.assertRaisesRegex(SystemExit, 'missing packaged browser components'):
            check_packaged_browser(self.apk(manifest_change=lambda text:
                text[:text.index('        <activity-alias')] + '</application></manifest>'))

    def test_independently_enabled_alias_is_rejected(self):
        with self.assertRaisesRegex(SystemExit, 'gate both browser components'):
            check_packaged_browser(self.apk(manifest_change=lambda text:
                text.replace('android:enabled="@bool/lemma_browser_enabled"', 'android:enabled="true"', 1)))

    def test_missing_https_filter_is_rejected(self):
        with self.assertRaisesRegex(SystemExit, 'HTTP and HTTPS'):
            check_packaged_browser(self.apk(manifest_change=lambda text:
                text.replace('<data android:scheme="https" />', '')))

    def test_host_constrained_filter_is_rejected(self):
        with self.assertRaisesRegex(SystemExit, 'unconstrained'):
            check_packaged_browser(self.apk(manifest_change=lambda text:
                text.replace('<data android:scheme="https" />',
                             '<data android:scheme="https" android:host="example.invalid" />')))

    def test_separate_browser_task_affinity_is_rejected(self):
        with self.assertRaisesRegex(SystemExit, 'browser window overrides'):
            check_packaged_browser(self.apk(manifest_change=lambda text:
                text.replace('android:resizeableActivity="true"',
                             f'android:resizeableActivity="true" android:taskAffinity="{APP_ID}.canary.browser"')))

    def test_persisted_browser_launch_intent_is_rejected(self):
        with self.assertRaisesRegex(SystemExit, 'allows the browser task launch URL to persist'):
            check_packaged_browser(self.apk(manifest_change=lambda text:
                text.replace('android:persistableMode="persistNever"', '', 1)))

    def test_pre_kit_minimum_sdk_is_rejected(self):
        with self.assertRaisesRegex(SystemExit, 'minimum SDK 26'):
            check_packaged_browser(self.apk(minimum='24'))


if __name__ == '__main__':
    unittest.main()
