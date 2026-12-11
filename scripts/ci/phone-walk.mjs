// Phone walk (Owner, 11 Dec 2026): drive the Canary app on a disposable emulator the way the Owner uses it and keep a
// screenshot, a UI dump and a note for every step, plus logcat. A step that fails is recorded with its error and a
// screenshot, and the walk goes on. Usage with ANDROID_HOME set:
//   node scripts/ci/phone-walk.mjs <canary-debug.apk> <emulator-serial> <output-dir>
import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import {mkdirSync, writeFileSync} from 'node:fs';
import {join} from 'node:path';
import {setTimeout as delay} from 'node:timers/promises';

const [apk, serial, out] = process.argv.slice(2);
const sdk = process.env.ANDROID_HOME ?? process.env.ANDROID_SDK_ROOT;
assert(apk && serial && out && sdk, 'Usage with ANDROID_HOME set: node scripts/ci/phone-walk.mjs <apk> <serial> <out>');
mkdirSync(out, {recursive: true});

const pkg = 'io.github.mymayankyadav.lemma.canary';
const mainActivity = `${pkg}/io.github.mymayankyadav.lemma.MainActivity`;
const betaKey = 'lemma.v7.beta-testing';
const adbPath = join(sdk, 'platform-tools', 'adb');
const report = {apk, startedAt: new Date().toISOString(), launchers: [], steps: []};
let shotCount = 0;
let current = 'setup';
let emulatorGone = false;

function adb(args, {binary = false, timeout = 120_000} = {}) {
  return execFileSync(adbPath, ['-s', serial, ...args],
    {encoding: binary ? 'buffer' : 'utf8', timeout, maxBuffer: 512 * 1024 * 1024, stdio: ['ignore', 'pipe', 'pipe']});
}
const sh = (...args) => adb(['shell', ...args]).trim();
const key = code => sh('input', 'keyevent', String(code));

function decode(value) {
  return value.replace(/&quot;/g, '"').replace(/&apos;/g, "'").replace(/&lt;/g, '<').replace(/&gt;/g, '>')
    .replace(/&#10;/g, '\n').replace(/&amp;/g, '&');
}

function dump() {
  try {
    sh('uiautomator', 'dump', '/sdcard/phone-walk-ui.xml');
    return sh('cat', '/sdcard/phone-walk-ui.xml');
  } catch {
    return '';
  }
}

function nodes(xml) {
  const list = [];
  for (const match of xml.matchAll(/<node\b([^>]*?)\/?>/g)) {
    const attrs = {};
    for (const attr of match[1].matchAll(/([\w:-]+)="([^"]*)"/g)) attrs[attr[1]] = decode(attr[2]);
    const box = /\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]/.exec(attrs.bounds ?? '');
    if (box) attrs.box = box.slice(1).map(Number);
    if (attrs.box && attrs.box[2] > attrs.box[0] && attrs.box[3] > attrs.box[1]) list.push(attrs);
  }
  return list;
}

const label = node => (node.text || node['content-desc'] || '').trim();

async function shot(name, note = '') {
  const file = `${String(++shotCount).padStart(2, '0')}-${name}`;
  writeFileSync(join(out, `${file}.png`), adb(['exec-out', 'screencap', '-p'], {binary: true}));
  const xml = dump();
  if (xml) writeFileSync(join(out, `${file}.xml`), xml);
  const visible = [...new Set(nodes(xml).map(label).filter(Boolean))].slice(0, 60);
  report.steps.at(-1)?.shots.push({file: `${file}.png`, note, visible});
  return xml;
}

function tapBox([x1, y1, x2, y2]) {
  sh('input', 'tap', String(Math.round((x1 + x2) / 2)), String(Math.round((y1 + y2) / 2)));
}

function findLabel(xml, wanted) {
  const all = nodes(xml);
  const exact = all.filter(node => label(node) === wanted);
  const near = all.filter(node => label(node).toLowerCase().startsWith(wanted.toLowerCase()));
  // Prefer the smallest matching node: the control itself rather than a container that repeats its label.
  const area = node => (node.box[2] - node.box[0]) * (node.box[3] - node.box[1]);
  return [...exact, ...near].sort((a, b) => (label(a) === wanted ? 0 : 1) - (label(b) === wanted ? 0 : 1) || area(a) - area(b))[0];
}

// --- WebView over the DevTools protocol -------------------------------------------------------------------------

let devtoolsPort = 9333;
async function webPage() {
  const sockets = sh('cat', '/proc/net/unix').split('\n').map(line => /@(webview_devtools_remote_\d+)/.exec(line)?.[1])
    .filter(Boolean);
  const pid = sh('pidof', pkg).split(/\s+/)[0];
  const socket = sockets.find(name => name.endsWith(`_${pid}`)) ?? sockets[0];
  if (!socket) return undefined;
  adb(['forward', `tcp:${devtoolsPort}`, `localabstract:${socket}`]);
  const response = await fetch(`http://127.0.0.1:${devtoolsPort}/json/list`, {signal: AbortSignal.timeout(3_000)});
  const pages = (await response.json()).filter(page => page.type === 'page' && page.webSocketDebuggerUrl);
  return pages.find(page => page.url.startsWith('https://localhost/lemma')) ?? pages[0];
}

async function evaluate(expression, timeout = 8_000) {
  const page = await webPage();
  if (!page) throw new Error('No WebView page to inspect');
  const socket = new WebSocket(`ws://127.0.0.1:${devtoolsPort}${new URL(page.webSocketDebuggerUrl).pathname}`);
  const request = {id: 1, method: 'Runtime.evaluate', params: {expression, returnByValue: true, awaitPromise: true}};
  let timer;
  try {
    return await new Promise((resolve, reject) => {
      timer = setTimeout(() => reject(new Error('Timed out evaluating in the WebView')), timeout);
      socket.addEventListener('open', () => socket.send(JSON.stringify(request)), {once: true});
      socket.addEventListener('error', () => reject(new Error('Could not connect to the WebView debugger')), {once: true});
      socket.addEventListener('message', ({data}) => {
        const reply = JSON.parse(data);
        if (reply.id !== request.id) return;
        if (reply.result?.exceptionDetails) reject(new Error(JSON.stringify(reply.result.exceptionDetails).slice(0, 400)));
        else resolve(reply.result?.result?.value);
      });
    });
  } finally {
    clearTimeout(timer);
    socket.close();
  }
}

async function waitForApp(timeout = 90_000) {
  const deadline = Date.now() + timeout;
  let last = 'no page';
  while (Date.now() < deadline) {
    try {
      const state = await evaluate(`({url: location.href, ready: document.readyState,
        mounted: Boolean(document.getElementById('root')?.childElementCount), beta: localStorage.getItem('${betaKey}')})`);
      last = JSON.stringify(state);
      if (state?.ready === 'complete' && state.mounted) return state;
    } catch (error) {
      last = error.message;
    }
    await delay(1_000);
  }
  throw new Error(`The app did not render: ${last}`);
}

/** Tap a visible control by its text or description; fall back to clicking it inside the WebView. */
async function tap(wanted) {
  const node = findLabel(dump(), wanted);
  if (node) {
    tapBox(node.box);
    return `tapped "${label(node)}" at ${node.bounds}`;
  }
  const clicked = await evaluate(`(() => {
    const wanted = ${JSON.stringify(wanted)}.toLowerCase();
    const items = [...document.querySelectorAll('button, a, [role=button], [role=tab], [role=link], [role=menuitem]')];
    const name = el => (el.getAttribute('aria-label') || el.innerText || '').trim().toLowerCase();
    const el = items.find(el => name(el) === wanted) || items.find(el => name(el).startsWith(wanted));
    if (!el) return false;
    el.click();
    return true;
  })()`).catch(() => false);
  if (clicked) return `clicked "${wanted}" in the WebView (not found by the UI dump)`;
  throw new Error(`No "${wanted}" control on screen`);
}

/** Focus the browser's address field: an EditText, else a control that names the address or search. */
function focusAddress() {
  const all = nodes(dump());
  const field = all.find(node => node.class === 'android.widget.EditText' && node.package === pkg) ??
    all.find(node => /search or type|address|url|omnibox/i.test(`${label(node)} ${node['resource-id'] ?? ''}`));
  if (!field) throw new Error('No address field on screen');
  tapBox(field.box);
  return `focused ${field.class} "${label(field)}" ${field['resource-id'] ?? ''} at ${field.bounds}`;
}

async function typeAndGo(text) {
  // `input text` cannot type spaces; the walk only types single words and addresses.
  sh('input', 'text', text);
  await delay(1_500);
  await shot(`typed-${text.replace(/[^a-z0-9]+/gi, '-')}`, `typed "${text}"`);
  key(66);
}

/** Wait until an activity whose name contains `part` is resumed; a fresh install took over 3 minutes on the emulator. */
async function waitForResumed(part, timeout = 300_000) {
  const started = Date.now();
  while (Date.now() - started < timeout) {
    const resumed = sh('dumpsys', 'activity', 'activities').split('\n')
      .filter(line => /topResumedActivity|mResumedActivity|ResumedActivity:/.test(line)).join(' ');
    if (resumed.includes(part)) return Math.round((Date.now() - started) / 1000);
    await delay(2_000);
  }
  throw new Error(`${part} was not in front after ${timeout / 1000} s`);
}

/** Continue past the native Welcome sheet a fresh install shows, as the Owner would. */
async function passWelcome(entry) {
  for (let attempt = 0; attempt < 5; attempt += 1) {
    const xml = dump();
    if (!xml) { await delay(2_000); continue; }
    if (!/text="Welcome"|content-desc="Welcome"/.test(xml)) return;
    const button = findLabel(xml, attempt < 2 ? 'Continue' : 'Close');
    if (!button) { await delay(2_000); continue; }
    if (attempt === 0) await shot('welcome', 'the Welcome sheet');
    tapBox(button.box);
    entry?.notes.push(`tapped ${label(button)} on the Welcome sheet`);
    await delay(3_000);
  }
  entry?.notes.push('the Welcome sheet did not close');
}

/** The sign-in page's "Try the example workspace" (?demo=1): demo data kept for this WebView session. */
async function enterExample(entry) {
  const state = await evaluate('location.search');
  if (state === '?demo=1') return;
  await evaluate("setTimeout(() => { location.href = 'https://localhost/lemma/?demo=1#/'; }, 50); true");
  await delay(3_000);
  await waitForApp(120_000);
  await delay(4_000);
  await passWelcome(entry);
  entry?.notes.push('entered the example workspace');
}

async function launchMain(entry) {
  sh('am', 'start', '-n', mainActivity);
  const seconds = await waitForResumed('lemma.MainActivity');
  entry?.notes.push(`Lemma was in front after ${seconds} s`);
  await waitForApp(180_000);
  await delay(4_000);
  await passWelcome(entry);
  if (exampleWorkspace) await enterExample(entry);
}
let exampleWorkspace = false;

async function step(name, action) {
  current = name;
  const entry = {step: name, ok: true, notes: [], shots: []};
  report.steps.push(entry);
  console.log(`== ${name}`);
  if (!emulatorGone) {
    try { adb(['get-state'], {timeout: 15_000}); } catch { emulatorGone = true; }
  }
  if (emulatorGone) {
    entry.ok = false;
    entry.error = 'skipped: the emulator is gone (see emulator.log and host.txt)';
    console.log(`   ${entry.error}`);
    return;
  }
  try {
    const note = await action(entry);
    if (note) entry.notes.push(note);
  } catch (error) {
    entry.ok = false;
    entry.error = String(error?.message ?? error);
    console.log(`   failed: ${entry.error}`);
    try { await shot(`${name}-failed`, entry.error); } catch { /* keep walking */ }
  }
}

// --- The walk ------------------------------------------------------------------------------------------------------

const emulator = ['ro.kernel.qemu', 'ro.boot.qemu'].some(prop => sh('getprop', prop) === '1');
assert(emulator, 'Select a disposable Android emulator');

await step('setup', async () => {
  for (const setting of ['window_animation_scale', 'transition_animation_scale', 'animator_duration_scale']) {
    sh('settings', 'put', 'global', setting, '0');
  }
  sh('cmd', 'uimode', 'night', 'no');
  adb(['logcat', '-G', '16M']);
  adb(['install', '-r', '-g', apk], {timeout: 900_000});
  return `installed ${apk}; screen ${sh('wm', 'size')} at ${sh('wm', 'density')}`;
});

await step('launcher-icons', async entry => {
  const activities = sh('cmd', 'package', 'query-activities', '--brief', '-a', 'android.intent.action.MAIN',
    '-c', 'android.intent.category.LAUNCHER').split('\n').map(line => line.trim()).filter(line => line.startsWith(`${pkg}/`));
  report.launchers = activities;
  entry.notes.push(`${activities.length} launcher entries from one install: ${activities.join(', ')}`);
  key(3);
  await delay(1_500);
  sh('input', 'swipe', '540', '1900', '540', '300', '700');
  await delay(2_000);
  await shot('launcher-all-apps', 'the launcher\'s app list after installing the Canary');
  key(3);
});

await step('first-launch', async entry => {
  await launchMain(entry);
  await shot('first-launch', 'first launch after the Welcome sheet, Beta testing as installed');
});

await step('beta-testing-on', async () => {
  await evaluate(`localStorage.setItem('${betaKey}', '1'); setTimeout(() => location.reload(), 50); true`);
  await delay(2_000);
  const state = await waitForApp();
  await delay(4_000);
  await shot('today-beta-on', `Beta testing on (${state.beta}), Today`);
  return `page ${state.url}`;
});

await step('example-workspace', async entry => {
  exampleWorkspace = true;
  await enterExample(entry);
  await shot('example-today', 'Today in the example workspace, Beta testing on');
});

await step('lemma-bar', async entry => {
  // The Owner's path to the empty sheet: type an address in Today's Lemma bar and go.
  const all = nodes(dump());
  const bar = all.find(node => node.class === 'android.widget.EditText') ??
    all.find(node => /search|lemma bar|ask or search/i.test(label(node)));
  if (!bar) throw new Error('No Lemma bar on Today');
  tapBox(bar.box);
  entry.notes.push(`tapped the Lemma bar "${label(bar)}" at ${bar.bounds}`);
  await delay(2_500);
  await shot('lemma-bar-open', 'the Lemma bar after a tap');
  await typeAndGo('goggle.com');
  await delay(15_000);
  await shot('lemma-bar-typo', 'after going to goggle.com from the Lemma bar');
  key(4);
  await delay(2_500);
  await shot('lemma-bar-back-1', 'after Back');
  key(4);
  await delay(2_500);
  await shot('lemma-bar-back-2', 'after Back x2: Today should be usable');
});

for (const tab of ['Study', 'Money', 'More', 'Today']) {
  await step(`dock-${tab.toLowerCase()}`, async entry => {
    entry.notes.push(await tap(tab));
    await delay(3_500);
    await shot(`dock-${tab.toLowerCase()}`, `after tapping ${tab} in the dock`);
  });
}

await step('browser-from-dock', async entry => {
  entry.notes.push(await tap('Browser'));
  await delay(7_000);
  await shot('browser-open', 'after tapping Browser in the dock');
});

await step('omnibox-word', async entry => {
  entry.notes.push(focusAddress());
  await delay(2_000);
  await shot('omnibox-open', 'the address bar after a tap');
  await typeAndGo('wikipedia');
  await delay(15_000);
  await shot('omnibox-word-result', 'a plain word should search');
});

await step('omnibox-site', async entry => {
  entry.notes.push(focusAddress());
  await delay(1_500);
  await typeAndGo('en.wikipedia.org/wiki/Topology');
  await delay(15_000);
  await shot('site-loaded', 'a real site should load');
});

await step('omnibox-typo', async entry => {
  entry.notes.push(focusAddress());
  await delay(1_500);
  await typeAndGo('goggle.com');
  await delay(20_000);
  await shot('typo-site', 'a mistyped site should load or show an error, not "Loading page" forever');
});

await step('back-out-of-browser', async () => {
  for (let i = 1; i <= 3; i += 1) {
    key(4);
    await delay(2_500);
    await shot(`back-${i}`, `after Back x${i}: the browser should close and Today be usable`);
  }
});

await step('swipe-down-sheet', async () => {
  sh('input', 'swipe', '540', '350', '540', '1900', '400');
  await delay(2_500);
  await shot('swipe-down', 'after swiping the sheet down');
});

await step('relaunch', async entry => {
  key(3);
  await delay(1_500);
  await launchMain(entry);
  await shot('relaunch', 'reopening the app from the launcher');
});

await step('share-text-to-lemma', async () => {
  sh('am', 'start', '-a', 'android.intent.action.SEND', '-t', 'text/plain', '--es', 'android.intent.extra.TEXT',
    'What\\ is\\ topology?', '-p', pkg);
  await delay(5_000);
  await shot('share-text', 'text shared to Lemma from another app');
  key(4);
  await delay(2_000);
});

/** Open the in-app mini browser exactly as the Lemma bar does (LemmaLife.browserPeek), signed in or not. */
async function peek(url, mode) {
  return evaluate(`window.Capacitor.nativePromise('LemmaLife', 'browserPeek',
    {url: ${JSON.stringify(url)}, from: 'search', mode: ${JSON.stringify(mode)}})
    .then(reply => JSON.stringify(reply)).catch(error => 'error: ' + error.message)`, 90_000);
}

for (const [mode, url, label] of [
  ['float', 'https://en.wikipedia.org/wiki/Topology', 'wikipedia'],
  ['full', 'https://www.goggle.com/', 'typo'],
  ['dock', 'https://example.com/', 'example'],
]) {
  await step(`mini-browser-${mode}`, async entry => {
    sh('am', 'force-stop', pkg);
    await launchMain(entry);
    entry.notes.push(`browserPeek ${mode} ${url}: ${await peek(url, mode)}`);
    await delay(15_000);
    await shot(`mini-${mode}-${label}`, `the in-app mini browser (${mode}) opened from search with ${url}`);
    if (mode === 'full') {
      try {
        entry.notes.push(focusAddress());
        await delay(2_000);
        await shot('mini-full-omnibox', 'the mini browser\'s address bar');
        await typeAndGo('hu');
        await delay(10_000);
        await shot('mini-full-word', 'typing a plain word in the mini browser should search');
      } catch (error) {
        entry.notes.push(`address bar: ${error.message}`);
      }
    }
    for (let i = 1; i <= 2; i += 1) {
      key(4);
      await delay(2_500);
      await shot(`mini-${mode}-back-${i}`, `after Back x${i}: the mini browser should close or step back`);
    }
  });
}

// lemma-android #46: a site that cannot load in the floating mini browser, then its close button.
await step('mini-browser-close', async entry => {
  sh('am', 'force-stop', pkg);
  await launchMain(entry);
  entry.notes.push(`browserPeek float https://www.goggle.com/: ${await peek('https://www.goggle.com/', 'float')}`);
  await delay(15_000);
  const xml = await shot('mini-float-typo', 'a site that cannot load: the mini browser should show an error, not a blank page');
  const close = nodes(xml).find(node => /:id\/mini_close$/.test(node['resource-id'] ?? ''));
  if (!close) throw new Error('No mini browser close button on screen');
  tapBox(close.box);
  await delay(3_000);
  const after = await shot('mini-closed', 'after tapping the mini browser\'s close button');
  const left = nodes(after).filter(node => /:id\/mini_(close|expand)$/.test(node['resource-id'] ?? ''));
  entry.notes.push(left.length ? `close did not close the mini browser (${left.length} controls left)` : 'close closed the mini browser');
});

await step('night', async entry => {
  sh('cmd', 'uimode', 'night', 'yes');
  sh('am', 'force-stop', pkg);
  await launchMain(entry);
  await shot('night-today', 'Today at night');
  entry.notes.push(await tap('Browser'));
  await delay(7_000);
  await shot('night-browser', 'Browser at night');
  entry.notes.push(focusAddress());
  await delay(2_000);
  await shot('night-omnibox', 'the address bar at night');
  key(4);
  key(4);
  sh('cmd', 'uimode', 'night', 'no');
});

// The Lemma Browser icon, or since lemma-android #47 the Browser shortcut in the Lemma Canary menu. Both send MAIN.
await step('lemma-browser-icon', async entry => {
  const entryPoint = report.launchers.find(name => !name.endsWith('.MainActivity') && !/PhoneData/i.test(name))
    ?? `${pkg}/io.github.mymayankyadav.lemma.browser.BrowserActivity`;
  entry.notes.push(entryPoint.endsWith('.BrowserActivity') ? 'no browser icon: opened the Browser shortcut\'s target'
    : `opened the browser icon ${entryPoint}`);
  sh('am', 'force-stop', pkg);
  sh('am', 'start', '-a', 'android.intent.action.MAIN', '-n', entryPoint);
  entry.notes.push(`in front after ${await waitForResumed('Browser')} s`);
  await delay(7_000);
  await shot('lemma-browser-icon', `opened ${entryPoint}`);
  entry.notes.push(focusAddress());
  await delay(1_500);
  await typeAndGo('example.com');
  await delay(12_000);
  await shot('lemma-browser-example', 'example.com in the Lemma Browser entry');
});

current = 'logs';
try {
  writeFileSync(join(out, 'logcat.txt'), adb(['logcat', '-d', '-v', 'threadtime']));
  writeFileSync(join(out, 'crashes.txt'), adb(['logcat', '-d', '-b', 'crash']));
} catch (error) {
  console.log(`logcat failed: ${error.message}`);
}

report.finishedAt = new Date().toISOString();
writeFileSync(join(out, 'walk.json'), `${JSON.stringify(report, null, 2)}\n`);
const failed = report.steps.filter(entry => !entry.ok);
const lines = ['## Phone walk', '', `Launcher entries: ${report.launchers.length} (${report.launchers.join(', ')})`, '',
  '| Step | Result | Notes | Screenshots |', '| --- | --- | --- | --- |'];
for (const entry of report.steps) {
  const notes = [...entry.notes, entry.error ? `Error: ${entry.error}` : ''].filter(Boolean).join('; ').replace(/\|/g, '/');
  lines.push(`| ${entry.step} | ${entry.ok ? 'ok' : 'failed'} | ${notes} | ${entry.shots.map(item => item.file).join(', ')} |`);
}
lines.push('', `${failed.length} of ${report.steps.length} steps failed. Screenshots, UI dumps and logcat are in the artifact.`);
writeFileSync(join(out, 'summary.md'), `${lines.join('\n')}\n`);
console.log(lines.join('\n'));
// Exit 3 when the emulator died, so the workflow can walk once more on a fresh one.
if (emulatorGone) process.exitCode = 3;
