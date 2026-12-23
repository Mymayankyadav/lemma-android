// A54: the browser is one window with a Personal and a Private side. These checks hold the installed browser to the
// steps that A54OneWindowTest runs on the host, and keep the list of what may start its window complete.
import test from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { dirname, resolve, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '../../../..');
const read = (path) => readFileSync(join(root, path), 'utf8');
const browser = 'app/browser/src/canary/java/io/github/mymayankyadav/lemma/browser';
const main = 'app/browser/src/main/java/io/github/mymayankyadav/lemma/browser';
const activity = read(`${browser}/BrowserActivity.kt`);
const body = (source, start) => {
    const from = source.indexOf(start);
    assert.notEqual(from, -1, `${start} is missing`);
    return source.slice(from, source.indexOf('\n    }\n', from));
};

test('every start of the browser window by name is in Lemma, and a new one has to be added here', () => {
    const files = execFileSync('git', ['ls-files', '-co', '--exclude-standard', 'android/app/src', 'app/browser/src/main',
        'app/browser/src/canary', 'app/browser/src/community', 'app/browser/session/src'], { cwd: root, encoding: 'utf8' })
        .split('\n').filter(file => /\.(java|kt)$/.test(file) && !/\/(test|androidTest)\//.test(file));
    const starts = files.flatMap(file => read(file).split('\n')
        .filter(line => /Intent\([^)]*BrowserActivity(::class\.java|\.class)/.test(line)).map(() => file.split('/').at(-1)));
    assert.deepEqual(starts.sort(), ['BrowserActivity.kt', 'BrowserActivity.kt', 'BrowserEntry.java', 'BrowserEntry.java',
        'BrowserRequest.java', 'BrowserSearch.kt', 'PersonalBrowserSession.kt', 'PersonalHandoffReceiver.kt']);
    // The two of BrowserActivity clear its own Intent. They start nothing.
    assert.equal(activity.match(/setIntent\([^\n]*Intent\(this, BrowserActivity::class\.java\)\.setAction\(Intent\.ACTION_MAIN\)/g).length, 2);
});

test('each workspace start goes through the entrance or reorders a window in this task', () => {
    const files = execFileSync('git', ['ls-files', '-co', '--exclude-standard', 'android/app/src', 'app/browser/src/main',
        'app/browser/src/canary', 'app/browser/src/community', 'app/browser/session/src'], { cwd: root, encoding: 'utf8' })
        .split('\n').filter(file => /\.(java|kt)$/.test(file) && !/\/(test|androidTest)\//.test(file));
    const starts = files.flatMap(file => read(file).split('\n')
        .filter(line => /\bMainActivity(?:\.class|::class\.java|")|\.setClassName\([^)]*WORKSPACE_ACTIVITY|\.setComponent\(owner\)/.test(line))
        .map(() => file.split('/').at(-1)));
    assert.deepEqual(starts.sort(), ['BrowserActivity.kt', 'BrowserMenuHooks.kt', 'LemmaCaptures.kt', 'LemmaCaptures.kt',
        'LemmaEntrance.java', 'MainActivity.java', 'MainActivity.java', 'MainActivity.java',
        'PersonalBrowserSession.kt', 'PersonalBrowserSession.kt', 'RunningHost.kt']);
    for (const file of ['BrowserActivity.kt', 'features/BrowserMenuHooks.kt', 'features/LemmaCaptures.kt',
        'mini/PersonalBrowserSession.kt', 'RunningHost.kt']) {
        const source = read(browser + '/' + file);
        assert.match(source, /(?:setClassName\([^)]*WORKSPACE_ACTIVITY|setComponent\(owner)\)[\s\S]{0,130}\.addFlags\(Intent\.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent\.FLAG_ACTIVITY_SINGLE_TOP\)/);
    }
    const host = 'android/app/src/main/java/io/github/mymayankyadav/lemma';
    for (const variant of ['main', 'canary']) {
        const shortcuts = read('android/app/src/' + variant + '/res/xml/shortcuts.xml');
        assert.doesNotMatch(shortcuts, /\.MainActivity"/);
        assert.match(shortcuts, /\.LemmaEntrance"/);
    }
    assert.match(read(host + '/Links.java'), /\.setClass\(context, LemmaEntrance\.class\)/);
    assert.match(read(host + '/MainActivity.java'), /BrowserEntry\.workspaceOpened\(bringForward\)/);
    assert.match(read(host + '/MainActivity.java'), /BrowserEntry\.workspaceClosed\(bringForward\)/);
    assert.match(read(host + '/MainActivity.java'), /owner\.forward\(checked\.setClass\(this, MainActivity\.class\)\)/);
    assert.match(activity, /ComponentName\(packageName, LemmaCaptures\.WORKSPACE_ACTIVITY\)/);
});

test('a start reaches the open window, and only the entrance answers to other apps', () => {
    for (const file of ['BrowserSearch.kt', 'PersonalHandoffReceiver.kt']) assert.match(read(`${browser}/${file}`), /BrowserEntry\.start\(/);
    assert.match(read(`${browser}/mini/PersonalBrowserSession.kt`), /BrowserWindows\.start\(activity, intent\)/);
    const entrance = read(`${main}/BrowserEntrance.java`);
    assert.match(entrance, /BrowserIntent\.parse\(/);
    assert.doesNotMatch(entrance, /getExtras|getStringExtra|putExtras\(getIntent|getClipData|\bLog\b/);
    assert.match(read('android/app/src/canary/res/xml/shortcuts.xml'), /BrowserEntrance"/);
});

test('the browser window takes, checks and reports its requests as the host test does', () => {
    const create = body(activity, 'override fun onCreate(');
    assert.match(create, /val request = BrowserWindows\.created\(thisWindow, intent, rebuilt = savedInstanceState != null\) \?: return/);
    assert.doesNotMatch(create.slice(create.indexOf('BrowserWindows.created(') + 60), /\bintent\b/,
        'after that onCreate reads the request, not the Intent that Android delivered');
    const again = body(activity, 'override fun onNewIntent(');
    assert.match(again, /val request = BrowserWindows\.startedAgain\(intent\)\n\s+val launch = parseLaunch\(request\) \?: return/);
    assert.doesNotMatch(again.slice(again.indexOf('startedAgain(intent)') + 20), /\bintent\b/);
    for (const step of [/PersonalHandoffReceiver\.take\(/, /PersonalBrowserSession\.takeFull\(request\)/,
        /BrowserSearch\.requestId\(request\)/, /BrowserEntry\.accessRequest\(request\)/]) assert.match(activity, step);
    assert.match(body(activity, 'private fun parseLaunch('), /BrowserIntent\.parse\(/);
    assert.match(body(activity, 'override fun finish('), /BrowserWindows\.closed\(thisWindow\)/);
    assert.match(body(activity, 'override fun onDestroy('), /BrowserWindows\.closed\(thisWindow\)/);
});

const kit = process.env.LEMMA_BROWSER_KIT_REPOSITORY;
// The Kit's own source at the pin, before a session patch.
const pinned = (path) => execFileSync('git', ['show', `${read('app/browser/kit.sha').trim()}:${path}`], { cwd: kit, encoding: 'utf8' });

test('the browser asks the Kit for one window and leaves both sides together', () => {
    assert.match(activity, /if \(!oneWindow\) oneWindow = true/);
    assert.match(activity, /private fun leave\(\) = \(browser \?: parkedBrowser\)\?\.leaveBrowser\(\) \?: finish\(\)/);
});

test('the pinned Kit has the one window that the browser asks for', {
    skip: !kit && 'Set LEMMA_BROWSER_KIT_REPOSITORY to the pinned public Kit checkout',
}, () => {
    assert.match(pinned('browser-shell/src/main/java/org/lemma/browser/shell/PrivateWindowActivity.kt'),
        /^.*class PrivateWindowActivity : PrivateTabsActivity\(\)/m);
    assert.match(pinned('browser-shell/ask/src/main/java/org/lemma/browser/shell/omnibox/BrowserChromePreferences.kt'), /^.*b60_one_window/m);
});
