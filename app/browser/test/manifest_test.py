from argparse import ArgumentParser
from dataclasses import dataclass, field
from os import environ
from pathlib import Path
import re
from subprocess import check_output
import unittest
from xml.etree import ElementTree


ANDROID = '{http://schemas.android.com/apk/res/android}'
BROWSER = 'io.github.mymayankyadav.lemma.browser.BrowserActivity'
# A54: links, the alias and the shortcut come in here. The window itself is one task with the Kit's Private window (B60).
ENTRANCE = 'io.github.mymayankyadav.lemma.browser.BrowserEntrance'
PRIVATE_WINDOW = 'org.lemma.browser.shell.PrivateWindowActivity'
SOURCE = Path(__file__).resolve().parents[1] / 'src/main'
APP_ID = 'io.github.mymayankyadav.lemma'
MAIN = APP_ID + '.MainActivity'
WORKSPACE_ENTRANCE = APP_ID + '.LemmaEntrance'
# A24: the permission set on the task's base (ab4a68e). Mini browsing adds none.
BASE_APP_PERMISSIONS = {
    'android.permission.INTERNET',
    'android.permission.POST_NOTIFICATIONS',
    'android.permission.POST_PROMOTED_NOTIFICATIONS',
    'android.permission.SCHEDULE_EXACT_ALARM',
    'android.permission.RECEIVE_BOOT_COMPLETED',
    'android.permission.VIBRATE',
    'android.permission.ACCESS_NOTIFICATION_POLICY',
    'android.permission.READ_CALENDAR',
    'android.permission.WRITE_CALENDAR',
    'android.permission.RECEIVE_SMS',
    'android.permission.READ_SMS',
    'android.permission.USE_BIOMETRIC',
}
# The only permission the browser host's own manifest may declare; it must already be one of the app's.
BROWSER_HOST_PERMISSIONS = {'android.permission.USE_BIOMETRIC'}
assert BROWSER_HOST_PERMISSIONS <= BASE_APP_PERMISSIONS
# A46 (Owner, 21 Dec 2026): the Canary app may take one foreground location reading, approximate or precise.
CANARY_APP_PERMISSIONS = {
    'android.permission.ACCESS_COARSE_LOCATION',
    'android.permission.ACCESS_FINE_LOCATION',
}


def attributes(element, child, attribute='name'):
    return {entry.attrib[ANDROID + attribute] for entry in element.findall(child)}


@dataclass
class ManifestNode:
    name: str
    attributes: dict = field(default_factory=dict)
    children: list = field(default_factory=list)

    def named(self, name):
        return [child for child in self.children if child.name == name]


def compiled_manifest(text):
    root = ManifestNode('root')
    stack = [(-1, root)]
    for raw_line in text.splitlines():
        line = raw_line.lstrip()
        indent = len(raw_line) - len(line)
        if line.startswith('E: '):
            while stack[-1][0] >= indent:
                stack.pop()
            node = ManifestNode(line.split()[1])
            stack[-1][1].children.append(node)
            stack.append((indent, node))
        elif line.startswith('A: '):
            attribute = re.match(r'A: (?:http://schemas.android.com/apk/res/android:)?(\w+)'
                                 r'(?:\(0x[\da-f]+\))?=(?:"([^"]*)"|([^ ]+))', line)
            if attribute:
                name, string, value = attribute.groups()
                stack[-1][1].attributes[name] = string if string is not None else value
    manifests = root.named('manifest')
    if len(manifests) != 1:
        raise ValueError('Expected one compiled manifest')
    return manifests[0]


def compiled_resources(text):
    resources = {}
    entry = None
    for line in text.splitlines():
        resource = re.match(r'\s*resource (0x[\da-f]+) (\S+)', line)
        if resource:
            identity, name = resource.groups()
            entry = {'name': name, 'values': []}
            resources['@' + identity] = entry
        elif entry is not None:
            value = re.match(r'\s*\([^)]*\) (.+)', line)
            if value:
                entry['values'].append(value.group(1))
    return resources


def check_packaged_browser(apk: Path, expected_enabled=None):
    sdk = environ.get('ANDROID_HOME') or environ.get('ANDROID_SDK_ROOT')
    if not sdk:
        raise SystemExit('Set ANDROID_HOME to the Android SDK')
    aapt2 = Path(sdk) / 'build-tools/36.0.0/aapt2'
    manifest = compiled_manifest(check_output(
        [aapt2, 'dump', 'xmltree', apk, '--file', 'AndroidManifest.xml'], text=True))
    resources = compiled_resources(check_output([aapt2, 'dump', 'resources', apk], text=True))
    application_id = manifest.attributes.get('package')
    if not application_id:
        raise SystemExit(f'Unable to read the manifest package from {apk}')
    if expected_enabled is None:
        if application_id == APP_ID + '.canary':
            expected_enabled = True
        elif application_id == APP_ID:
            expected_enabled = False

    applications = manifest.named('application')
    if len(applications) != 1:
        raise SystemExit(f'{apk.name} has no single application')
    application = applications[0]

    alias_name = application_id + '.LemmaBrowserLauncher'
    def named_activity(name):
        return next((item for item in application.named('activity') if item.attributes.get('name') == name), None)

    activity, entrance, private = map(named_activity, (BROWSER, ENTRANCE, PRIVATE_WINDOW))
    alias = next((item for item in application.named('activity-alias') if item.attributes.get('name') == alias_name), None)
    missing = [name for name, entry in [(BROWSER, activity), (ENTRANCE, entrance), (alias_name, alias)] if entry is None]
    if missing:
        raise SystemExit(f'{apk.name} is missing packaged browser components {", ".join(missing)}')
    if alias.attributes.get('targetActivity') != ENTRANCE:
        raise SystemExit(f'{apk.name} has a browser launcher alias with the wrong target')
    if any(activity.attributes.get(name) != value for name, value in {
        'supportsPictureInPicture': 'true',
        'resizeableActivity': 'true', 'launchMode': '1', 'documentLaunchMode': '3',
    }.items()):
        raise SystemExit(f'{apk.name} did not package the browser task and picture-in-picture declaration')
    if activity.attributes.get('persistableMode') != '1':
        raise SystemExit(f'{apk.name} allows the browser task launch URL to persist')
    if activity.attributes.get('permission') != 'android.permission.DUMP':
        raise SystemExit(f'{apk.name} lets other apps start the browser window by name')
    if activity.named('intent-filter'):
        raise SystemExit(f'{apk.name} lets a link reach the browser window without its entrance')
    # 0x01030055 is @android:style/Theme.NoDisplay.
    if any(entrance.attributes.get(name) != value for name, value in {
        'taskAffinity': '', 'noHistory': 'true', 'excludeFromRecents': 'true', 'persistableMode': '1', 'theme': '@0x01030055',
    }.items()) or entrance.attributes.get('permission') is not None:
        raise SystemExit(f'{apk.name} did not package the browser entrance without a screen, a task or a trace in Recents')
    # The Kit supplies this window. It joins the browser only from the same task, and hiding it would hide the browser.
    if private is not None and (any(private.attributes.get(name) != value for name, value in {
        'exported': 'false', 'launchMode': '1', 'persistableMode': '1',
        'process': ':lemma_private',
    }.items()) or private.attributes.get('excludeFromRecents') == 'true' or private.named('intent-filter')):
        raise SystemExit(f'{apk.name} did not package the Private window in the browser task')

    main, door = map(named_activity, (MAIN, WORKSPACE_ENTRANCE))
    if application.attributes.get('taskAffinity', application_id) != application_id:
        raise SystemExit(f'{apk.name} does not have the application task')
    for name, item in [('browser', activity), ('Private', private)]:
        if item is not None and {'taskAffinity', 'label', 'icon', 'roundIcon'}.intersection(item.attributes):
            raise SystemExit(f'{apk.name} {name} window overrides the app task, label or icon')
    if application_id == APP_ID + '.canary' and private is None:
        raise SystemExit(f'{apk.name} is missing the Private window')
    if main is None or main.attributes.get('launchMode') != '1' or 'taskAffinity' in main.attributes or (
            main.attributes.get('exported') != 'true' or main.attributes.get('excludeFromRecents') == 'true'):
        raise SystemExit(f'{apk.name} MainActivity must be singleTop in the app task')
    if door is None or any(door.attributes.get(name) != value for name, value in {
        'taskAffinity': '', 'noHistory': 'true', 'excludeFromRecents': 'true', 'persistableMode': '1',
        'theme': '@0x01030055', 'exported': 'true', 'permission': None,
    }.items()):
        raise SystemExit(f'{apk.name} has an unsafe LemmaEntrance')

    enabled = []
    for component in (activity, entrance, alias):
        if component.attributes.get('exported') != 'true':
            raise SystemExit(f'{apk.name} has a non-exported browser component')
        flag = resources.get(component.attributes.get('enabled'), {})
        if flag.get('name') != 'bool/lemma_browser_enabled' or not flag.get('values'):
            raise SystemExit(f'{apk.name} does not gate both browser components with the browser resource')
        values = set(flag['values'])
        if len(values) != 1 or not values <= {'true', 'false'}:
            raise SystemExit(f'{apk.name} has inconsistent browser enablement across resource configurations')
        enabled.append(values.pop() == 'true')
        if component is activity:
            continue
        if resources.get(component.attributes.get('label'), {}).get('values') != ['"Lemma Browser"']:
            raise SystemExit(f'{apk.name} does not label the browser as Lemma Browser')
        icon = resources.get(component.attributes.get('icon'), {})
        if icon.get('name') != 'mipmap/lemma_browser_launcher' or not icon.get('values'):
            raise SystemExit(f'{apk.name} is missing its browser launcher icon')
    if len(set(enabled)) != 1 or (expected_enabled is not None and enabled[0] != expected_enabled):
        raise SystemExit(f'{apk.name} browser enablement is {enabled}; expected {expected_enabled}')

    def values(node, tag, attribute='name'):
        return {child.attributes.get(attribute) for child in node.named(tag)}

    main_filters = main.named('intent-filter')
    if len(main_filters) != 1 or not (
        values(main_filters[0], 'action') == {'android.intent.action.MAIN'}
        and values(main_filters[0], 'category') == {'android.intent.category.LAUNCHER'}
        and not main_filters[0].named('data')
    ):
        raise SystemExit(f'{apk.name} MainActivity needs the launcher filter only')

    browser_filters = entrance.named('intent-filter')
    if len(browser_filters) != 1 or not (
        values(browser_filters[0], 'action') == {'android.intent.action.VIEW'}
        and values(browser_filters[0], 'category') == {'android.intent.category.DEFAULT', 'android.intent.category.BROWSABLE'}
        and values(browser_filters[0], 'data', 'scheme') == {'http', 'https'}
        and all(set(data.attributes) == {'scheme'} for data in browser_filters[0].named('data'))
    ):
        raise SystemExit(f'{apk.name} did not package unconstrained HTTP and HTTPS browser intents')
    launcher_filters = alias.named('intent-filter')
    if len(launcher_filters) != 1 or not (
        values(launcher_filters[0], 'action') == {'android.intent.action.MAIN'}
        and not values(launcher_filters[0], 'category')
        and not launcher_filters[0].named('data')
    ):
        raise SystemExit(f'{apk.name} must package the browser alias as an explicit MAIN entry without a launcher icon (#47)')
    minimum = manifest.named('uses-sdk')
    if len(minimum) != 1 or minimum[0].attributes.get('minSdkVersion') != '26':
        raise SystemExit(f'{apk.name} must have the pinned Kit minimum SDK 26')
    print(f'Packaged browser manifest passed for {apk.name} (enabled={str(enabled[0]).lower()})', flush=True)


class BrowserManifestTest(unittest.TestCase):
    def setUp(self):
        self.manifest = ElementTree.parse(SOURCE / 'AndroidManifest.xml')
        self.application = self.manifest.find('application')
        self.activity = self.application.find(f'activity[@{ANDROID}name="{BROWSER}"]')
        self.entrance = self.application.find(f'activity[@{ANDROID}name="{ENTRANCE}"]')
        self.launcher = self.application.find('activity-alias')

    def test_mini_browser_keeps_the_exact_existing_permission_list(self):
        checkout = Path(__file__).resolve().parents[3]
        manifests = sorted((checkout / 'android/app/src').glob('*/AndroidManifest.xml'))
        manifests += sorted((checkout / 'app/browser/src').glob('*/AndroidManifest.xml'))
        production = [file for file in manifests if 'test' not in file.parent.name.lower()]
        self.assertTrue(production)
        for file in production:
            with self.subTest(manifest=str(file.relative_to(checkout))):
                root = ElementTree.parse(file).getroot()
                permissions = [entry.attrib[ANDROID + 'name'] for entry in root
                               if entry.tag.startswith('uses-permission')]
                if file == checkout / 'app/browser/src/main/AndroidManifest.xml':
                    # The browser host's own BiometricPrompt signing needs USE_BIOMETRIC declared where its lint reads
                    # it (Control, 15 Dec 2026, lemma-control #1433 QUESTION7744196281). The app already declares it,
                    # so the merged app keeps the exact same permission list; nothing else may appear here.
                    self.assertLessEqual(set(permissions), BROWSER_HOST_PERMISSIONS)
                else:
                    app = checkout / 'android/app/src'
                    expected = (BASE_APP_PERMISSIONS if file == app / 'main/AndroidManifest.xml'
                                else CANARY_APP_PERMISSIONS if file == app / 'canary/AndroidManifest.xml' else set())
                    self.assertEqual(expected, set(permissions))
                self.assertEqual(len(permissions), len(set(permissions)), 'Duplicate permission declaration')
                self.assertNotIn('android.permission.SYSTEM_ALERT_WINDOW', permissions)

    def test_mini_browser_adds_no_accessibility_service(self):
        checkout = Path(__file__).resolve().parents[3]
        for source in (checkout / 'android/app/src', checkout / 'app/browser/src'):
            for file in source.glob('*/AndroidManifest.xml'):
                if 'test' in file.parent.name.lower():
                    continue
                with self.subTest(manifest=str(file.relative_to(checkout))):
                    root = ElementTree.parse(file).getroot()
                    for service in root.findall('.//service'):
                        self.assertNotEqual('android.permission.BIND_ACCESSIBILITY_SERVICE',
                                            service.get(ANDROID + 'permission'))
                        self.assertNotIn('android.accessibilityservice.AccessibilityService',
                                         {item.get(ANDROID + 'name') for item in service.findall('.//action')})

    def test_mini_browser_is_enabled_only_by_the_canary_resource(self):
        checkout = Path(__file__).resolve().parents[3]
        defaults = ElementTree.parse(SOURCE / 'res/values/mini_browser.xml')
        self.assertEqual('false', defaults.findtext('bool[@name="lemma_mini_browser_enabled"]'))
        overrides = {}
        for source in (checkout / 'android/app/src', checkout / 'app/browser/src'):
            for file in source.glob('*/res/values*/*.xml'):
                value = ElementTree.parse(file).findtext('bool[@name="lemma_mini_browser_enabled"]')
                if value is not None and file != SOURCE / 'res/values/mini_browser.xml':
                    overrides[str(file.relative_to(checkout))] = value
        self.assertEqual({'android/app/src/canary/res/values/mini_browser.xml': 'true'}, overrides)

    def test_workspace_picture_in_picture_is_canary_only(self):
        app = Path(__file__).resolve().parents[3] / 'android/app/src'
        declarations = {}
        for file in app.glob('*/AndroidManifest.xml'):
            if 'test' in file.parent.name.lower():
                continue
            for activity in ElementTree.parse(file).findall('.//activity'):
                if activity.get(ANDROID + 'name') in ('.MainActivity', 'io.github.mymayankyadav.lemma.MainActivity'):
                    value = activity.get(ANDROID + 'supportsPictureInPicture')
                    if value is not None:
                        declarations[file.parent.name] = value
        self.assertEqual({'canary': 'true'}, declarations)

    def test_workspace_is_single_top_and_launcher_only(self):
        source = Path(__file__).resolve().parents[3] / 'android/app/src/main/AndroidManifest.xml'
        app = ElementTree.parse(source).find('application')
        main = app.find(f'activity[@{ANDROID}name=".MainActivity"]')
        self.assertIsNone(app.get(ANDROID + 'taskAffinity'))
        self.assertIsNone(main.get(ANDROID + 'taskAffinity'))
        self.assertEqual('singleTop', main.get(ANDROID + 'launchMode'))
        launcher, = main.findall('intent-filter')
        self.assertEqual({'android.intent.action.MAIN'}, attributes(launcher, 'action'))
        self.assertEqual({'android.intent.category.LAUNCHER'}, attributes(launcher, 'category'))
        self.assertEqual([], launcher.findall('data'))
        door = app.find(f'activity[@{ANDROID}name=".LemmaEntrance"]')
        for key, value in {'taskAffinity': '', 'noHistory': 'true', 'excludeFromRecents': 'true',
                           'persistableMode': 'persistNever', 'theme': '@android:style/Theme.NoDisplay',
                           'exported': 'true', 'permission': None}.items():
            self.assertEqual(value, door.get(ANDROID + key), key)
        self.assertEqual(['VIEW', 'VIEW', 'SEND', 'SEND', 'SEND_MULTIPLE'],
                         [node.get(ANDROID + 'name').split('.')[-1] for node in door.findall('intent-filter/action')])

    def test_browser_shares_lemmas_task_and_keeps_pip(self):
        for attribute, value in {
            'taskAffinity': None, 'icon': None, 'label': None,
            'launchMode': 'singleTop',
            'documentLaunchMode': 'never',
            'resizeableActivity': 'true',
            'supportsPictureInPicture': 'true',
        }.items():
            self.assertEqual(value, self.activity.get(ANDROID + attribute))
        feature = self.manifest.find(f'uses-feature[@{ANDROID}name="android.software.picture_in_picture"]')
        self.assertEqual('false', feature.get(ANDROID + 'required'))

    def test_browser_task_does_not_persist_the_launch_url(self):
        for component in (self.activity, self.entrance):
            self.assertEqual('persistNever', component.get(ANDROID + 'persistableMode'))

    def test_only_android_adb_and_lemma_start_the_window_by_name(self):
        self.assertEqual('android.permission.DUMP', self.activity.get(ANDROID + 'permission'))
        self.assertEqual([], self.activity.findall('intent-filter'))

    def test_entrance_has_no_screen_no_task_and_no_place_in_recents(self):
        for attribute, value in {
            'theme': '@android:style/Theme.NoDisplay',
            'taskAffinity': '',
            'noHistory': 'true',
            'excludeFromRecents': 'true',
            'launchMode': None,
            'permission': None,
        }.items():
            self.assertEqual(value, self.entrance.get(ANDROID + attribute), attribute)

    def test_private_window_joins_the_browser_task(self):
        canary = ElementTree.parse(SOURCE.parent / 'canary/AndroidManifest.xml')
        window = canary.find(f'application/activity[@{ANDROID}name="{PRIVATE_WINDOW}"]')
        for attribute in ('taskAffinity', 'enabled', 'icon', 'label'):
            self.assertEqual(self.activity.get(ANDROID + attribute), window.get(ANDROID + attribute), attribute)
        for attribute in ('excludeFromRecents', 'exported', 'launchMode', 'process'):
            self.assertIsNone(window.get(ANDROID + attribute), attribute + ' belongs to the Kit')

    def test_default_browser_handles_both_schemes_for_all_hosts(self):
        self.assertEqual('true', self.activity.get(ANDROID + 'exported'))
        self.assertEqual('true', self.entrance.get(ANDROID + 'exported'))
        filters = self.entrance.findall('intent-filter')
        self.assertEqual(1, len(filters))
        self.assertEqual({'android.intent.action.VIEW'}, attributes(filters[0], 'action'))
        self.assertEqual({'android.intent.category.BROWSABLE', 'android.intent.category.DEFAULT'},
                         attributes(filters[0], 'category'))
        self.assertEqual({'http', 'https'}, attributes(filters[0], 'data', 'scheme'))
        self.assertTrue(all(set(data.attrib) == {ANDROID + 'scheme'} for data in filters[0].findall('data')))

    def test_launcher_alias_and_browser_are_disabled_together(self):
        self.assertEqual('${applicationId}.LemmaBrowserLauncher', self.launcher.get(ANDROID + 'name'))
        self.assertEqual(ENTRANCE, self.launcher.get(ANDROID + 'targetActivity'))
        self.assertEqual('true', self.launcher.get(ANDROID + 'exported'))
        filters = self.launcher.findall('intent-filter')
        self.assertEqual(1, len(filters))
        self.assertEqual({'android.intent.action.MAIN'}, attributes(filters[0], 'action'))
        # Owner, 11 Dec 2026 (#47): one Lemma icon; the alias is an explicit entry, never a second launcher icon.
        self.assertEqual(set(), attributes(filters[0], 'category'))
        self.assertEqual([], filters[0].findall('data'))
        self.assertEqual('@mipmap/lemma_browser_launcher', self.entrance.get(ANDROID + 'icon'))
        self.assertEqual('@string/lemma_browser_name', self.entrance.get(ANDROID + 'label'))
        self.assertEqual('@mipmap/lemma_browser_launcher', self.launcher.get(ANDROID + 'icon'))
        self.assertEqual('@string/lemma_browser_name', self.launcher.get(ANDROID + 'label'))
        for component in (self.activity, self.entrance, self.launcher):
            self.assertEqual('@bool/lemma_browser_enabled', component.get(ANDROID + 'enabled'))
        resources = ElementTree.parse(SOURCE / 'res/values/browser.xml')
        self.assertEqual('false', resources.findtext('bool[@name="lemma_browser_enabled"]'))
        self.assertEqual('Lemma Browser', resources.findtext('string[@name="lemma_browser_name"]'))

    def test_app_enables_the_browser_only_in_canary(self):
        app = Path(__file__).resolve().parents[3] / 'android/app/src'
        overrides = {}
        for file in app.glob('*/res/values*/*.xml'):
            value = ElementTree.parse(file).findtext('bool[@name="lemma_browser_enabled"]')
            if value is not None:
                overrides.setdefault(file.relative_to(app).parts[0], set()).add(value)
        self.assertEqual({'canary': {'true'}}, overrides)


if __name__ == '__main__':
    parser = ArgumentParser()
    parser.add_argument('--apk', type=Path, help='Verify that a browser build packages the activity and launcher')
    enabled = parser.add_mutually_exclusive_group()
    enabled.add_argument('--expect-enabled', dest='expected_enabled', action='store_const', const=True,
                         help='Require enabled browser components (automatic for the canary app)')
    enabled.add_argument('--expect-disabled', dest='expected_enabled', action='store_const', const=False,
                         help='Require disabled browser components (automatic for the Community app)')
    args, test_args = parser.parse_known_args()
    if args.apk is not None:
        check_packaged_browser(args.apk, args.expected_enabled)
    unittest.main(argv=[__file__, *test_args])
