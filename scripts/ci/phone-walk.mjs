// Phone walk (Owner, 11 Dec 2026): drive the Canary app on a disposable emulator the way the Owner uses it and keep a
// screenshot, a UI dump and a note for every step, plus logcat. A step that fails is recorded with its error and a
// screenshot, and the walk goes on. Usage with ANDROID_HOME set:
//   node scripts/ci/phone-walk.mjs <canary-debug.apk> <emulator-serial> <output-dir>
// Owner, 12 Dec 2026 ("see the results match with the expected behaviour"): the checks in walk/checks.json run against
// the fixture site (walk/fixtures/serve.mjs, started by the workflow on the runner). Each check records what was
// expected and what the walk saw, and fails when they differ. WALK_PORT (default 8765) is the fixture server's port and
// WALK_LOG (default build/walk-fixtures.log) its request log, one JSON line per request.
import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import {existsSync, mkdirSync, readFileSync, readdirSync, writeFileSync} from 'node:fs';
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
const walkDir = new URL('../../walk/', import.meta.url);
const checks = new Map(JSON.parse(readFileSync(new URL('checks.json', walkDir), 'utf8')).checks.map(item => [item.id, item]));
const fixturePort = Number(process.env.WALK_PORT || 8765);
const serverLog = process.env.WALK_LOG || 'build/walk-fixtures.log';
const browserActivity = `${pkg}/io.github.mymayankyadav.lemma.browser.BrowserActivity`;
// The fixture site as the emulator reaches it; the fixture-origin check may switch it to adb reverse and localhost.
const fixture = {origin: `http://10.0.2.2:${fixturePort}`, host: `10.0.2.2:${fixturePort}`, hostname: '10.0.2.2', via: 'untested'};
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

/**
 * How many colours the middle of the screen has, from a raw screencap (sampled on a grid): a page with text has many,
 * a blank card or a black (FLAG_SECURE) window one or two.
 */
function screenColours() {
  try {
    const raw = adb(['exec-out', 'screencap'], {binary: true});
    const width = raw.readUInt32LE(0);
    const height = raw.readUInt32LE(4);
    const header = raw.length - width * height * 4;
    if (width <= 0 || height <= 0 || header < 12 || header > 64) return undefined;
    const colours = new Set();
    for (let y = Math.round(height * 0.15); y < height * 0.8; y += Math.round(height / 60)) {
      for (let x = Math.round(width * 0.1); x < width * 0.9; x += Math.round(width / 40)) {
        colours.add(raw.readUInt32LE(header + (y * width + x) * 4) & 0xffffff);
      }
    }
    return colours.size;
  } catch {
    return undefined;
  }
}

/**
 * A screenshot after a launch, relaunch or share: the first shot can land during the window transition (a blank card
 * over the dimmed dock while the UI dump already has the page). Shoot, wait 3 s and shoot again, keeping both, and note
 * when the screen still looks blank although the dump has text (an app paint problem, not a walk problem).
 */
async function settledShot(entry, name, note) {
  const first = screenColours();
  await shot(name, `${note} (first shot)`);
  await delay(3_000);
  const second = screenColours();
  const xml = await shot(`${name}-settled`, `${note} (3 s later)`);
  const texts = nodes(xml).map(label).filter(Boolean).length;
  const blank = count => count !== undefined && count <= 3;
  entry?.notes.push(`${name}: ${first ?? '?'} colours in the first shot, ${second ?? '?'} 3 s later; ${texts} labelled nodes`);
  if (blank(second) && texts > 5) {
    entry?.notes.push(`${name}: the screen still looks blank 3 s later while the UI dump has the page (app paint problem?)`);
  }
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

/**
 * Focus the browser's own address field, found by view id: the address EditText (browser_address) if it is already on
 * screen, else the omnibox (browser_omnibox_pill, browser_omnibox, the v12 domain), whose tap opens the address overlay.
 * A page's own inputs are EditTexts too (Gecko's virtual nodes, without a view id), e.g. Google's search box on a
 * results page, so an EditText without the browser's id is never the address bar.
 */
async function focusAddress() {
  const byId = all => findId(all, 'browser_address');
  let all = nodes(dump());
  let field = byId(all);
  let note = '';
  if (!field) {
    const omnibox = findId(all, 'browser_omnibox_pill|browser_omnibox|browser_v12_domain|browser_v12_title');
    if (!omnibox) throw new Error(`No address field on screen; ${uiSummary(all.length ? dump() : '')}`);
    tapBox(omnibox.box);
    note = `tapped ${omnibox['resource-id']} at ${omnibox.bounds}; `;
    for (let i = 0; i < 5 && !field; i += 1) {
      await delay(800);
      all = nodes(dump());
      field = byId(all);
    }
    if (!field) return `${note}no browser_address field appeared; typing into the focused view`;
  }
  tapBox(field.box);
  return `${note}focused ${field.class} "${label(field).slice(0, 60)}" ${field['resource-id'] ?? ''} at ${field.bounds}`;
}

/** Quote one argument for the device shell (adb shell joins its arguments into one command line). */
const quote = value => `'${String(value).replace(/'/g, `'\\''`)}'`;

async function typeAndGo(text) {
  // `input text` cannot type spaces; the walk only types single words and addresses. Clear what the field holds first.
  try { sh('input', 'keycombination', '113', '29'); } catch { /* older input tools: the field is usually selected */ }
  key(67);
  sh('input', 'text', quote(text));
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
    if (!/text="Welcome"|content-desc="Welcome"/.test(xml)) {
      // The sheet leaves the UI dump before it has finished sliding away; let it go before the next screenshot.
      if (attempt > 0) await delay(3_000);
      return;
    }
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

// --- Checks against expected results (walk/checks.json) -----------------------------------------------------------

/** Run one check from walk/checks.json as a step: the action returns {pass, actual}; a mismatch fails the step. */
async function checkStep(id, action) {
  const check = checks.get(id);
  await step(id, async entry => {
    if (!check) throw new Error(`No check "${id}" in walk/checks.json`);
    entry.check = id;
    entry.tasks = check.tasks;
    entry.expected = check.expected;
    entry.actual = '';
    const result = await action(entry, fill(check.check));
    entry.actual = result.actual;
    if (!result.pass) {
      entry.ok = false;
      entry.error = `expected: ${check.expected} actual: ${result.actual}`;
      console.log(`   mismatch: ${result.actual}`);
    }
  });
  const entry = report.steps.at(-1);
  if (entry?.check === undefined && check) {
    // The step threw before the check started (or the emulator was gone): still name what was expected.
    Object.assign(entry, {check: id, tasks: check.tasks, expected: check.expected, actual: entry.error ?? ''});
  } else if (entry && !entry.ok && !entry.actual) {
    entry.actual = entry.error ?? '';
  }
}

/** Substitute {origin}, {host} and {hostname} in a check's strings. */
function fill(value) {
  if (typeof value === 'string') {
    return value.replaceAll('{origin}', fixture.origin).replaceAll('{hostname}', fixture.hostname)
      .replaceAll('{host}', fixture.host);
  }
  if (Array.isArray(value)) return value.map(fill);
  if (value && typeof value === 'object') return Object.fromEntries(Object.entries(value).map(([k, v]) => [k, fill(v)]));
  return value;
}

const hasId = (all, wanted) => wanted.split('|').some(id => all.some(node => (node['resource-id'] ?? '').endsWith(`:id/${id}`)));
const findId = (all, wanted) => wanted.split('|').map(id => all.find(node => (node['resource-id'] ?? '').endsWith(`:id/${id}`)))
  .find(Boolean);

/** Compare a UI dump with a check's `ui` block; returns the problems (empty when everything matches). */
function uiProblems(xml, ui = {}) {
  const all = nodes(xml);
  const labels = all.map(label).filter(Boolean);
  const lower = labels.map(text => text.toLowerCase());
  const seen = needle => lower.some(text => text.includes(needle.toLowerCase()));
  const problems = [];
  if (!xml) return ['no UI dump'];
  for (const needle of ui.all ?? []) if (!seen(needle)) problems.push(`missing "${needle}"`);
  if (ui.any?.length && !ui.any.some(seen)) problems.push(`none of ${ui.any.map(text => `"${text}"`).join(', ')}`);
  for (const needle of ui.none ?? []) if (seen(needle)) problems.push(`unexpected "${needle}"`);
  for (const needle of ui.exact ?? []) if (!labels.includes(needle)) problems.push(`no control labelled exactly "${needle}"`);
  if (ui.named?.length) {
    // Label in name: a control whose accessible name contains the visible label as a word ("Go back" for Back,
    // "11 tabs" for Tabs), optionally only inside one view (the v12 band).
    const within = ui.within ? findId(all, ui.within) : undefined;
    const pool = all.filter(node => !within || (node.box[0] >= within.box[0] && node.box[2] <= within.box[2] &&
      node.box[1] >= within.box[1] && node.box[3] <= within.box[3]));
    const word = text => new RegExp(`(^|\\W)${text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}(\\W|$)`, 'i');
    if (ui.within && !within) problems.push(`no view id ${ui.within} to look in`);
    else for (const name of ui.named) if (!pool.some(node => word(name).test(label(node)))) problems.push(`no control named "${name}"${ui.within ? ` in ${ui.within}` : ''}`);
  }
  for (const id of ui.ids ?? []) if (!hasId(all, id)) problems.push(`no view id ${id}`);
  for (const id of ui.noIds ?? []) if (hasId(all, id)) problems.push(`unexpected view id ${id}`);
  return problems;
}

/** What a dump shows, briefly: markers, error titles and the app's own browser view ids. */
function uiSummary(xml) {
  const all = nodes(xml);
  const labels = [...new Set(all.map(label).filter(Boolean))];
  const markers = labels.filter(text => /WALK-[A-Z0-9-]+|Couldn’t|No connection|Edit web address|Loading page|Download/.test(text));
  const ids = [...new Set(all.map(node => /:id\/((?:browser|mini)_[\w]+)$/.exec(node['resource-id'] ?? '')?.[1]).filter(Boolean))];
  const address = findId(all, 'browser_v12_domain|browser_omnibox|browser_address');
  return `saw ${markers.slice(0, 8).map(text => `"${text.slice(0, 80)}"`).join(', ') || 'no markers'}` +
    (address ? `; address "${(address.text || address['content-desc'] || '').slice(0, 80)}"` : '') +
    (ids.length ? `; ids ${ids.slice(0, 14).join(', ')}` : '');
}

/** A loading state: the browser's progress line (shown only while loading), a progress bar, or Stop / Loading page. */
function loadingShown(xml) {
  return nodes(xml).some(node => (node.package === pkg && /ProgressBar/.test(node.class ?? '')) ||
    /:id\/(browser_load_progress|mini_loading)$/.test(node['resource-id'] ?? '') ||
    /^(Loading page|Stop loading|Stop|Loading…)$/.test(label(node)));
}

/**
 * The page area between the browser's top and bottom chrome (GeckoView keeps nodes for text scrolled off screen, so
 * "visible" means a node's centre lies inside this area).
 */
function contentArea(xml) {
  const all = nodes(xml);
  const [, screenHeight] = /(\d+)x(\d+)/.exec(sh('wm', 'size'))?.slice(1).map(Number) ?? [1080, 2400];
  const bottomIds = ['browser_omnibox', 'browser_omnibox_pill', 'browser_address', 'browser_v12_band'];
  const tops = bottomIds.map(id => findId(all, id)).filter(node => node && node.box[1] > screenHeight / 2)
    .map(node => node.box[1]);
  const topIds = ['browser_v12_focus_bar', 'browser_toolbar', 'browser_omnibox'];
  const bottoms = topIds.map(id => findId(all, id)).filter(node => node && node.box[3] < screenHeight / 2)
    .map(node => node.box[3]);
  return {top: bottoms.length ? Math.max(...bottoms) : 300, bottom: tops.length ? Math.min(...tops) : screenHeight - 400};
}

/** `gone`: no node with this text inside the page area; `shown`: some node with this text inside it. */
function scrollProblems(xml, wanted = {}, area) {
  const inside = node => {
    const middle = (node.box[1] + node.box[3]) / 2;
    return middle >= area.top && middle <= area.bottom;
  };
  const all = nodes(xml);
  const problems = [];
  if (!xml) return ['no UI dump'];
  for (const text of wanted.gone ?? []) {
    const still = all.find(node => label(node).includes(text) && inside(node));
    if (still) problems.push(`"${text}" is still on screen at ${still.bounds}`);
  }
  for (const text of wanted.shown ?? []) {
    if (!all.some(node => label(node).includes(text) && inside(node))) problems.push(`no "${text}" on screen`);
  }
  return problems;
}

/** Fixture server log lines from a byte offset (see walk/fixtures/serve.mjs). */
function serverOffset() {
  try { return readFileSync(serverLog).length; } catch { return 0; }
}
function serverEntries(since) {
  if (!existsSync(serverLog)) return undefined;
  return readFileSync(serverLog).subarray(since).toString('utf8').split('\n').filter(Boolean).map(line => {
    try { return JSON.parse(line); } catch { return undefined; }
  }).filter(entry => entry && !entry.ready);
}
function requestMatches(entry, wanted) {
  if (wanted.anyOf) return wanted.anyOf.some(option => requestMatches(entry, option));
  return (!wanted.method || entry.method === wanted.method) && (wanted.path === undefined || entry.path === wanted.path) &&
    (wanted.status === undefined || entry.status === wanted.status) &&
    (wanted.complete === undefined || entry.complete === wanted.complete) &&
    (!wanted.fields || wanted.fields.every(name => entry.fields?.includes(name)));
}
const describeRequest = wanted => wanted.anyOf ? wanted.anyOf.map(describeRequest).join(' or ') :
  `${wanted.method ?? 'GET'} ${wanted.path ?? '*'}${wanted.status ? ` ${wanted.status}` : ''}`;
const formatRequest = entry => `${entry.method} ${entry.path}${entry.query ?? ''} ${entry.status}` +
  (entry.clientError ? ` (${entry.clientError})` : '') + (entry.fields ? ` fields ${entry.fields.join(',')}` : '') +
  (entry.bytes ? ` ${entry.bytes} B` : '') + (entry.complete === false ? ' incomplete' : '');
function serverProblems(since, wanted = []) {
  if (!wanted.length) return [];
  const entries = serverEntries(since);
  if (!entries) return [`no fixture server log at ${serverLog}`];
  return wanted.filter(item => !entries.some(entry => requestMatches(entry, item)))
    .map(item => `the server did not see ${describeRequest(item)}`);
}
function serverSummary(since) {
  const entries = serverEntries(since) ?? [];
  return entries.length ? `server: ${entries.slice(-6).map(formatRequest).join(', ')}` : 'server: no requests';
}

/** Poll the UI dump (and the server log) until a check's conditions hold or the time runs out. */
async function until({ui, server, since, timeout = 20_000, every = 2_000}) {
  const deadline = Date.now() + timeout;
  let xml = '';
  let problems = [];
  do {
    xml = dump();
    problems = [...uiProblems(xml, ui), ...serverProblems(since, server)];
    if (!problems.length) break;
    await delay(every);
  } while (Date.now() < deadline);
  return {pass: !problems.length, problems, xml};
}

function resumedActivity() {
  return sh('dumpsys', 'activity', 'activities').split('\n')
    .filter(line => /topResumedActivity|mResumedActivity|ResumedActivity:/.test(line)).join(' ');
}

function openInBrowser(url) {
  sh('am', 'start', '-a', 'android.intent.action.VIEW', '-d', quote(url), '-n', browserActivity);
}

/** Bring the browser to the front on a fixture page unless it already is. */
async function ensureBrowser() {
  if (resumedActivity().includes('BrowserActivity')) return;
  openInBrowser(`${fixture.origin}/index.html?walk=browser`);
  await waitForResumed('BrowserActivity', 60_000);
  await delay(5_000);
}

/** Run a check's result: shots, expected and actual. */
async function finish(entry, name, result, extra = []) {
  await shot(name, result.pass ? 'as expected' : result.problems.join('; '));
  const actual = [result.pass ? 'as expected' : result.problems.join('; '), uiSummary(result.xml), ...extra]
    .filter(Boolean).join('; ');
  return {pass: result.pass, actual};
}

/** Open a page as a check says (a link to the browser, or typed in its address bar) and compare. */
async function pageCheck(entry, check, name) {
  const since = serverOffset();
  if (check.open === 'type') {
    await ensureBrowser();
    entry.notes.push(await focusAddress());
    await delay(1_500);
    await typeAndGo(check.text);
  } else {
    openInBrowser(check.url);
    entry.notes.push(`opened ${check.url} in the browser`);
  }
  const extra = [];
  if (check.during) {
    await delay(check.during.afterMs ?? 2_000);
    const xml = await shot(`${name}-during`, 'while the page is loading');
    const problems = uiProblems(xml, check.during.ui);
    if (check.during.loading && !loadingShown(xml)) problems.push('no loading state while the server waited');
    if (problems.length) {
      const result = {pass: false, problems: problems.map(text => `while loading: ${text}`), xml};
      const after = await until({ui: check.ui, server: check.server, since, timeout: check.timeout});
      return finish(entry, name, {...result, problems: [...result.problems, ...after.problems]}, [serverSummary(since)]);
    }
    extra.push('a loading state showed while the server waited');
  }
  let result = await until({ui: check.ui, server: check.server, since, timeout: check.timeout});
  if (result.pass && check.scroll) {
    const bar = 'browser_omnibox|browser_omnibox_pill|browser_address|browser_v12_band';
    const before = findId(nodes(result.xml), bar);
    const area = contentArea(result.xml);
    const markerBefore = nodes(result.xml).find(node => label(node).includes(check.afterScroll.gone?.[0] ?? '\u0000'));
    // Scroll the way a person would, trying the next way only when the page has not moved: slow touch swipes inside the
    // page (not from the bottom omnibox), then a drag made of separate touch events with pauses (GeckoView's panning can
    // ignore `input swipe` on the emulator; run 48991300749 saw no movement), then the keyboard (tap the page, Page Down).
    // The summary names which way moved the page, so a page that only scrolls by keyboard is visible as a finding.
    const marker = check.afterScroll.gone?.[0] ?? '\u0000';
    const markerBox = xml => nodes(xml).find(node => label(node).includes(marker))?.bounds ?? 'gone';
    const x = '540';
    const from = area.bottom - 150;
    const to = Math.max(area.top + 150, from - 1000);
    const ways = [
      ['touch swipes', async () => {
        for (let i = 0; i < check.scroll; i += 1) {
          sh('input', 'touchscreen', 'swipe', x, String(from), x, String(to), '1000');
          await delay(1_200);
        }
      }],
      ['touch drags', async () => {
        for (let i = 0; i < check.scroll; i += 1) {
          sh('input', 'touchscreen', 'motionevent', 'DOWN', x, String(from));
          for (let y = from - 50; y >= to; y -= 50) {
            sh('input', 'touchscreen', 'motionevent', 'MOVE', x, String(y));
          }
          await delay(400);
          sh('input', 'touchscreen', 'motionevent', 'UP', x, String(to));
          await delay(1_200);
        }
      }],
      ['Page Down', async () => {
        // A paragraph's own text, not a link: the long page has no links before its end.
        sh('input', 'tap', x, String(Math.round((area.top + area.bottom) / 2)));
        await delay(800);
        for (let i = 0; i < check.scroll; i += 1) {
          key(93);
          await delay(900);
        }
      }],
    ];
    const tried = [];
    let xml = result.xml;
    for (const [way, run] of ways) {
      const start = markerBox(dump());
      try {
        await run();
      } catch (error) {
        tried.push(`${way} failed: ${error.message.split('\n')[0].slice(0, 120)}`);
        continue;
      }
      await delay(1_500);
      xml = dump();
      const moved = markerBox(xml) !== start;
      tried.push(`${way}: marker ${start} → ${markerBox(xml)}${moved ? '' : ' (did not move)'}`);
      if (moved) break;
    }
    await shot(`${name}-scrolled`, tried.join('; '));
    const problems = scrollProblems(xml, check.afterScroll, contentArea(xml));
    const markerAfter = nodes(xml).find(node => label(node).includes(check.afterScroll.gone?.[0] ?? '\u0000'));
    const folded = findId(nodes(xml), bar);
    extra.push(`page area [${area.top}, ${area.bottom}]; ${tried.join('; ')}`,
      `marker ${markerBefore?.bounds ?? 'not found'} before, ${markerAfter?.bounds ?? 'not in the dump'} after`,
      `address bar ${before?.bounds ?? 'not found'} before scrolling, ${folded?.bounds ?? 'not shown'} after`);
    result = {pass: !problems.length, xml, problems: problems.map(text => `after scrolling: ${text}`)};
  }
  if (result.pass && check.actions) {
    await shot(`${name}-before-actions`, 'before typing in the page');
    const actionSince = serverOffset();
    for (const action of check.actions) {
      if (action.tapInput !== undefined) {
        // The page's own fields: Gecko's virtual nodes carry the HTML id (username, password) as their view id, so
        // leave out only the browser's own fields. Wait for them: the page's accessibility tree can come late.
        let inputs = [];
        for (let i = 0; i < 8 && inputs.length <= action.tapInput; i += 1) {
          if (i) await delay(1_250);
          inputs = nodes(dump()).filter(node => node.class === 'android.widget.EditText' &&
            !/:id\/(browser|mini)_\w+$/.test(node['resource-id'] ?? ''));
        }
        const input = inputs[action.tapInput];
        if (!input) throw new Error(`No input ${action.tapInput} on the page (${inputs.length} EditTexts after 10 s)`);
        entry.notes.push(`input ${action.tapInput}: ${input['resource-id'] || 'no id'} at ${input.bounds}`);
        tapBox(input.box);
        await delay(1_200);
      } else if (action.type) {
        sh('input', 'text', quote(action.type));
        await delay(800);
      } else if (action.key) {
        key(action.key);
        if (action.key === 61) {
          // Tab: say which field took the focus, so the walk shows the password went into the password field.
          await delay(600);
          const focused = nodes(dump()).find(node => node.focused === 'true' && node.class === 'android.widget.EditText');
          entry.notes.push(`after Tab the focus is on ${focused ? `${focused['resource-id'] || 'a field without an id'} at ${focused.bounds}` : 'no text field'}`);
        }
      } else if (action.wait) {
        await delay(action.wait);
      } else if (action.tapIfPresent) {
        // Enter in the password field submits the form; tap the button only if the form is still there.
        const button = findLabel(dump(), action.tapIfPresent);
        if (button && !serverEntries(actionSince)?.some(item => item.path === '/echo')) tapBox(button.box);
      }
    }
    const after = await until({ui: check.afterActions.ui, server: check.afterActions.server, since: actionSince});
    result = {...after, problems: after.problems.map(text => `after signing in: ${text}`)};
  }
  return finish(entry, name, result, [...extra, serverSummary(since)]);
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
  // The datasets the share checks send (walk/datasets), kept on the device for the walk.
  sh('mkdir', '-p', '/data/local/tmp/walk');
  const datasets = new URL('datasets/', walkDir).pathname;
  for (const name of readdirSync(datasets)) adb(['push', join(datasets, name), `/data/local/tmp/walk/${name}`], {timeout: 60_000});
  return `installed ${apk}; screen ${sh('wm', 'size')} at ${sh('wm', 'density')}; fixture server log ${serverLog}` +
    (existsSync(serverLog) ? '' : ' (missing: the fixture checks will fail)');
});

await checkStep('ab47-one-launcher', async (entry, check) => {
  const activities = sh('cmd', 'package', 'query-activities', '--brief', '-a', 'android.intent.action.MAIN',
    '-c', 'android.intent.category.LAUNCHER').split('\n').map(line => line.trim()).filter(line => line.startsWith(`${pkg}/`));
  report.launchers = activities;
  entry.notes.push(`${activities.length} launcher entries from one install: ${activities.join(', ')}`);
  const shortcutDump = sh('dumpsys', 'shortcut');
  const section = shortcutDump.split(/\n\s*Package: /).find(part => part.startsWith(`${pkg} `) || part.startsWith(`${pkg}\n`)) ?? '';
  const ids = [...new Set([...section.matchAll(/ShortcutInfo \{id=([\w.-]+)/g)].map(match => match[1]))];
  key(3);
  await delay(1_500);
  sh('input', 'swipe', '540', '1900', '540', '300', '700');
  await delay(2_000);
  const drawer = await shot('launcher-all-apps', 'the launcher\'s app list after installing the Canary');
  const icons = nodes(drawer).filter(node => label(node) === 'Lemma Canary');
  let popup = [];
  if (icons[0]) {
    const [x1, y1, x2, y2] = icons[0].box;
    const x = String(Math.round((x1 + x2) / 2));
    const y = String(Math.round((y1 + y2) / 2));
    sh('input', 'swipe', x, y, x, y, '1500');
    await delay(2_000);
    const menu = await shot('launcher-shortcuts', 'long-press on Lemma Canary: its shortcut menu');
    popup = check.labels.filter(text => nodes(menu).some(node => label(node) === text));
    key(4);
  }
  key(3);
  const problems = [];
  if (activities.length !== check.launchers) problems.push(`${activities.length} launcher entries, not ${check.launchers}`);
  for (const id of check.shortcuts) if (!ids.includes(id)) problems.push(`no shortcut ${id}`);
  if (icons.length !== 1) problems.push(`${icons.length} "Lemma Canary" icons in All apps`);
  if (icons[0] && popup.length !== check.labels.length) problems.push(`the long-press menu shows ${popup.join(', ') || 'none'} of ${check.labels.join(', ')}`);
  return {pass: !problems.length, actual: `${problems.join('; ') || 'as expected'}; ${activities.length} launcher entries; ` +
    `shortcuts ${ids.join(', ') || 'none'}; long-press menu ${popup.join(', ') || 'not read'}`};
});

await step('first-launch', async entry => {
  await launchMain(entry);
  await settledShot(entry, 'first-launch', 'first launch after the Welcome sheet, Beta testing as installed');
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
  await settledShot(entry, 'example-today', 'Today in the example workspace, Beta testing on');
});

await step('lemma-bar', async entry => {
  // The Owner's path to the empty sheet: type an address in Today's Lemma bar and go. A real site: real network.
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

// Which address reaches the fixture server from the browser: the emulator's host alias first, then adb reverse.
await checkStep('fixture-origin', async (entry, check) => {
  const tried = [];
  for (const via of ['emulator-host', 'adb-reverse']) {
    if (via === 'adb-reverse') {
      try {
        adb(['reverse', `tcp:${fixturePort}`, `tcp:${fixturePort}`]);
      } catch (error) {
        tried.push(`adb reverse failed: ${error.message.split('\n')[0]}`);
        break;
      }
      Object.assign(fixture, {origin: `http://localhost:${fixturePort}`, host: `localhost:${fixturePort}`, hostname: 'localhost'});
    }
    const since = serverOffset();
    const url = `${fixture.origin}${check.path}?via=${via}`;
    openInBrowser(url);
    const result = await until({ui: check.ui, server: [{path: check.path, status: 200}], since, timeout: 30_000});
    await shot(`fixture-origin-${via}`, `${url}: ${result.pass ? 'loaded' : result.problems.join('; ')}`);
    const tls = (serverEntries(since) ?? []).filter(item => item.method === 'TLS?').length;
    tried.push(`${url}: ${result.pass ? 'loaded' : result.problems.join(', ')}${tls ? ` (${tls} TLS handshakes first)` : ''}; ` +
      serverSummary(since));
    if (result.pass) {
      fixture.via = via;
      report.fixture = {...fixture};
      return {pass: true, actual: `the fixture site loads over plain http at ${fixture.origin} (${via}); ${tried.join(' | ')}`};
    }
  }
  Object.assign(fixture, {origin: `http://10.0.2.2:${fixturePort}`, host: `10.0.2.2:${fixturePort}`, hostname: '10.0.2.2',
    via: 'none'});
  report.fixture = {...fixture};
  try { adb(['reverse', '--remove-all']); } catch { /* keep walking */ }
  return {pass: false, actual: `neither address reached the fixture server: ${tried.join(' | ')}`};
});

await checkStep('ab50-pane-above-gesture-bar', async (entry, check) => {
  openInBrowser(check.url);
  await delay(8_000);
  const xml = await shot('browser-session-pane', 'the browser\'s session pane and the gesture bar');
  const all = nodes(xml);
  const pane = all.filter(node => node.package === pkg &&
    (check.pane.some(text => label(node).startsWith(text)) || /^Notifications are/.test(label(node))));
  const navNode = all.find(node => node['resource-id'] === 'android:id/navigationBarBackground');
  let navTop = navNode?.box[1];
  if (navTop === undefined) {
    const frames = [...sh('dumpsys', 'window').matchAll(/type=navigationBars frame=\[(\d+),(\d+)\]\[(\d+),(\d+)\]/g)]
      .map(match => Number(match[2]));
    navTop = frames.length ? Math.min(...frames) : undefined;
  }
  if (!pane.length) return {pass: false, actual: `no session pane on screen (${check.pane.join(', ')}); ${uiSummary(xml)}`};
  if (navTop === undefined) return {pass: false, actual: 'could not find the navigation bar\'s bounds'};
  const bottom = Math.max(...pane.map(node => node.box[3]));
  return {pass: bottom <= navTop,
    actual: `the pane's lowest control ends at y=${bottom}; the navigation bar starts at y=${navTop} ` +
      `(${pane.map(node => `"${label(node).slice(0, 30)}" ${node.bounds}`).join(', ')})`};
});

for (const id of ['page-index', 'page-article', 'page-slow', 'page-redirect', 'page-drip', 'page-images',
  'page-long-scroll', 'page-form', 'status-404', 'status-500', 'missing-link', 'unreachable', 'dns-invalid',
  'real-site', 'bb77-word-searches', 'bb77-host-port-opens']) {
  await checkStep(id, (entry, check) => pageCheck(entry, check, id));
}

await checkStep('download', async (entry, check) => {
  const since = serverOffset();
  try { sh('rm', '-f', `/sdcard/Download/${check.file}`); } catch { /* none yet */ }
  openInBrowser(check.url);
  const offer = await until({ui: check.ui, server: check.server, since, timeout: 20_000});
  await shot('download-offer', offer.pass ? 'the download offer' : offer.problems.join('; '));
  const notes = [];
  const save = findLabel(offer.xml, 'Save');
  if (/Download file\?/.test(offer.xml) && save) {
    tapBox(save.box);
    notes.push('tapped Save');
  }
  const deadline = Date.now() + 30_000;
  let file = '';
  let xml = '';
  while (Date.now() < deadline) {
    try { file = sh('ls', '-l', `/sdcard/Download/${check.file}`); } catch { file = ''; }
    xml = dump();
    if (file || /Saved in Downloads\.|Download saved\./.test(xml)) break;
    await delay(2_000);
  }
  await shot('download-after', 'after saving the download');
  const done = (serverEntries(since) ?? []).filter(item => item.path === '/download' && item.status === 200 && item.complete);
  const problems = [...offer.problems];
  if (!file && !/Saved in Downloads\.|Download saved\.|Downloading/.test(xml)) problems.push('no file in Downloads and no saved notice');
  if (!done.length) problems.push('the server never finished sending the file');
  return {pass: !problems.length, actual: [problems.join('; ') || 'as expected', ...notes,
    file ? `Downloads: ${file.trim()}` : 'not in /sdcard/Download', serverSummary(since)].join('; ')};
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
  await settledShot(entry, 'relaunch', 'reopening the app from the launcher');
});

/** Share a dataset to Lemma (Add to Lemma Canary) or to Ask Claude, as another app would. */
async function share(check) {
  const component = check.target === 'ask' ? `${pkg}/io.github.mymayankyadav.lemma.AskClaudeShareActivity` : mainActivity;
  const source = `/data/local/tmp/walk/${check.payload}`;
  if (check.as === 'text') {
    sh(`am start -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT "$(cat ${source})" -n ${component}`);
    return `shared the text of ${check.payload}`;
  }
  // A file: copy it into the app's cache, which its own FileProvider serves (cache-path "cache"), and share that URI.
  sh(`cat ${source} | run-as ${pkg} sh -c 'mkdir -p cache/walk && cat > cache/walk/${check.payload}'`);
  const uri = `content://${pkg}.fileprovider/cache/walk/${check.payload}`;
  sh('am', 'start', '-a', 'android.intent.action.SEND', '-t', check.as, '--eu', 'android.intent.extra.STREAM', uri,
    '--grant-read-uri-permission', '-n', component);
  return `shared ${uri} as ${check.as}`;
}

/**
 * Leave a share the way the Owner would: Back, and Discard on the "Discard changes?" sheet a shared draft leaves, so the
 * next share starts from a clean Lemma (a left-over sheet hid share-link-to-lemma in run 48985494184).
 */
async function leaveShare(entry) {
  for (let i = 0; i < 3; i += 1) {
    const xml = dump();
    if (/Discard changes\?/.test(xml)) {
      const discard = nodes(xml).find(node => /^Discard( changes)?$/.test(label(node)));
      if (discard) {
        tapBox(discard.box);
        entry.notes.push(`tapped ${label(discard)} on Discard changes?`);
        await delay(2_000);
        continue;
      }
    }
    if (i > 0) return;
    key(4);
    await delay(2_000);
  }
}

for (const id of ['share-text-to-lemma', 'share-link-to-lemma', 'share-text-to-ask', 'share-image-to-ask',
  'share-jpeg-to-ask', 'share-notes-to-lemma', 'share-pdf-to-lemma', 'share-statement-to-lemma']) {
  await checkStep(id, async (entry, check) => {
    if (!resumedActivity().includes('lemma.MainActivity')) await launchMain(entry);
    if (/Discard changes\?/.test(dump())) await leaveShare(entry);
    entry.notes.push(await share(check));
    if (check.as !== 'text') {
      try {
        entry.notes.push(`in the app's cache: ${sh('run-as', pkg, 'ls', '-l', `cache/walk/${check.payload}`).replace(/\s+/g, ' ')}`);
      } catch (error) {
        entry.notes.push(`the shared file is not in the app's cache: ${error.message.split('\n')[0]}`);
      }
    }
    let resumed = '';
    try { await waitForResumed(check.resumed, 20_000); } catch (error) { resumed = error.message; }
    if (check.tapIfPresent) {
      await delay(3_000);
      const button = findLabel(dump(), check.tapIfPresent);
      entry.notes.push(button ? `tapped ${label(button)}` : `no "${check.tapIfPresent}" to tap`);
      if (button) { tapBox(button.box); await delay(1_500); }
    }
    const result = await until({ui: check.ui, timeout: check.timeout ?? 15_000});
    if (resumed) result.problems.unshift(resumed);
    const outcome = await finish(entry, id, {...result, pass: result.pass && !resumed});
    await settledShot(entry, `${id}-later`, 'the same screen 3 s later');
    if (check.target === 'ask') {
      try {
        const lines = adb(['logcat', '-d', '-v', 'brief', '-t', '400']).split('\n')
          .filter(line => /AskClaude|AskShare|FileProvider|SecurityException|Unreadable shared image/.test(line)).slice(-6);
        if (lines.length) entry.notes.push(`logcat: ${lines.join(' / ').slice(0, 600)}`);
      } catch { /* logs are in logcat.txt */ }
    }
    await leaveShare(entry);
    return outcome;
  });
}

/** Open the in-app mini browser exactly as the Lemma bar does (LemmaLife.browserPeek), signed in or not. */
async function peek(url, mode) {
  return evaluate(`window.Capacitor.nativePromise('LemmaLife', 'browserPeek',
    {url: ${JSON.stringify(url)}, from: 'search', mode: ${JSON.stringify(mode)}})
    .then(reply => JSON.stringify(reply)).catch(error => 'error: ' + error.message)`, 90_000);
}

// lemma-android #46: Back on the floating mini browser minimises it; the app stays in front.
await checkStep('ab46-back-minimises', async (entry, check) => {
  sh('am', 'force-stop', pkg);
  await launchMain(entry);
  const since = serverOffset();
  entry.notes.push(`browserPeek ${check.mode} ${check.url}: ${await peek(check.url, check.mode)}`);
  const open = await until({ui: check.ui, server: check.server, since, timeout: 25_000});
  await shot('mini-float-article', open.pass ? 'the floating mini browser on the article' : open.problems.join('; '));
  key(4);
  await delay(2_500);
  const xml = await shot('mini-float-back', 'after Back: the mini browser should be a bubble and Lemma in front');
  const problems = open.problems.map(text => `before Back: ${text}`);
  const front = resumedActivity();
  if (!front.includes(check.back.resumed)) problems.push(`after Back, not in front: ${check.back.resumed} (${front.trim().slice(0, 160)})`);
  problems.push(...uiProblems(xml, check.back).map(text => `after Back: ${text}`));
  key(4);
  await delay(2_000);
  await shot('mini-float-back-2', 'after Back x2');
  return {pass: !problems.length, actual: `${problems.join('; ') || 'as expected'}; ${uiSummary(xml)}; ${serverSummary(since)}`};
});

for (const [mode, page, name] of [['full', 'index.html', 'index'], ['dock', 'table.html', 'table']]) {
  await step(`mini-browser-${mode}`, async entry => {
    const url = `${fixture.origin}/${page}`;
    sh('am', 'force-stop', pkg);
    await launchMain(entry);
    entry.notes.push(`browserPeek ${mode} ${url}: ${await peek(url, mode)}`);
    await delay(10_000);
    await shot(`mini-${mode}-${name}`, `the in-app mini browser (${mode}) opened from search with ${url}`);
    if (mode === 'full') {
      try {
        entry.notes.push(await focusAddress());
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
      await shot(`mini-${mode}-back-${i}`, `after Back x${i}: the mini browser should minimise or step back`);
    }
  });
}

// lemma-browser #78: a site that cannot load in the floating mini browser shows the error page; then its close button.
await checkStep('bb78-mini-unreachable', async (entry, check) => {
  sh('am', 'force-stop', pkg);
  await launchMain(entry);
  entry.notes.push(`browserPeek ${check.mode} ${check.url}: ${await peek(check.url, check.mode)}`);
  const result = await until({ui: check.ui, timeout: check.timeout});
  const outcome = await finish(entry, 'mini-float-unreachable', result);
  const close = nodes(result.xml).find(node => /:id\/mini_close$/.test(node['resource-id'] ?? ''));
  if (close) {
    tapBox(close.box);
    await delay(3_000);
    const after = await shot('mini-closed', 'after tapping the mini browser\'s close button');
    const left = nodes(after).filter(node => /:id\/mini_(close|expand)$/.test(node['resource-id'] ?? ''));
    entry.notes.push(left.length ? `close did not close the mini browser (${left.length} controls left)` : 'close closed the mini browser');
  }
  return outcome;
});

await checkStep('a29-phone-data', async (entry, check) => {
  sh('am', 'force-stop', pkg);
  await launchMain(entry);
  const reply = await evaluate(`window.Capacitor.nativePromise('LemmaLife', 'phoneDataOpen', {})
    .then(reply => JSON.stringify(reply)).catch(error => 'error: ' + error.message)`, 30_000);
  let via = `LemmaLife.phoneDataOpen: ${reply}`;
  try {
    await waitForResumed(check.resumed, 15_000);
  } catch {
    sh('am', 'start', '-n', `${pkg}/io.github.mymayankyadav.lemma.lifedata.CanaryPhoneDataActivity`);
    via += '; the screen did not open from the app, so the walk started the Phone data shortcut\'s target';
    try { await waitForResumed(check.resumed, 15_000); } catch { /* the check below records it */ }
  }
  await delay(2_000);
  const result = await until({ui: check.ui, timeout: 10_000});
  if (!resumedActivity().includes(check.resumed)) result.problems.unshift(`${check.resumed} is not in front`);
  const outcome = await finish(entry, 'phone-data', {...result, pass: !result.problems.length}, [via]);
  key(4);
  return outcome;
});

/** Turn Beta testing on or off in the app, let the host copy it for the browser kit, and open a page in the browser. */
async function chromeCheck(entry, check, name) {
  sh('am', 'force-stop', pkg);
  await launchMain(entry);
  await evaluate(`localStorage.setItem('${betaKey}', '${check.beta ? '1' : '0'}'); true`);
  // MainActivity copies the choice to the kit's preferences when it pauses (A28, V12Look.read).
  key(3);
  await delay(2_500);
  try {
    entry.notes.push(`kit chrome preferences: ${sh('run-as', pkg, 'cat', 'shared_prefs/lemma.browser.chrome.xml').replace(/\s+/g, ' ')}`);
  } catch (error) {
    entry.notes.push(`kit chrome preferences unreadable: ${error.message.split('\n')[0]}`);
  }
  openInBrowser(check.url);
  const result = await until({ui: check.ui, timeout: 25_000});
  if (check.above) {
    const all = nodes(result.xml);
    const [upper, lower] = check.above.map(ids => findId(all, ids));
    if (!upper || !lower) result.problems.push(`could not compare ${check.above.join(' above ')}`);
    else if (upper.box[1] >= lower.box[1]) result.problems.push(`the omnibox (${upper.bounds}) is not above the band (${lower.bounds})`);
    result.pass = !result.problems.length;
  }
  return finish(entry, name, result);
}

await checkStep('a28-a30-v12-chrome-off', (entry, check) => chromeCheck(entry, check, 'chrome-beta-off'));
await checkStep('a28-a30-v12-chrome-on', (entry, check) => chromeCheck(entry, check, 'chrome-beta-on'));

await step('night', async entry => {
  sh('cmd', 'uimode', 'night', 'yes');
  sh('am', 'force-stop', pkg);
  await launchMain(entry);
  await settledShot(entry, 'night-today', 'Today at night');
  entry.notes.push(await tap('Browser'));
  await delay(7_000);
  await shot('night-browser', 'Browser at night');
  entry.notes.push(await focusAddress());
  await delay(2_000);
  await shot('night-omnibox', 'the address bar at night');
  key(4);
  key(4);
  sh('cmd', 'uimode', 'night', 'no');
});

// The Lemma Browser entry: since lemma-android #47 the Browser shortcut in the Lemma Canary menu (MAIN, no icon).
await step('lemma-browser-icon', async entry => {
  const entryPoint = report.launchers.find(name => !name.endsWith('.MainActivity') && !/PhoneData/i.test(name))
    ?? browserActivity;
  entry.notes.push(entryPoint === browserActivity ? 'no browser icon: opened the Browser shortcut\'s target'
    : `opened the browser icon ${entryPoint}`);
  sh('am', 'force-stop', pkg);
  sh('am', 'start', '-a', 'android.intent.action.MAIN', '-n', entryPoint);
  entry.notes.push(`in front after ${await waitForResumed('Browser')} s`);
  await delay(7_000);
  await shot('lemma-browser-icon', `opened ${entryPoint}`);
  entry.notes.push(await focusAddress());
  await delay(1_500);
  await typeAndGo(`${fixture.origin}/table.html`);
  await delay(8_000);
  await shot('lemma-browser-table', 'the fixture table in the Lemma Browser entry');
});

current = 'logs';
try {
  writeFileSync(join(out, 'logcat.txt'), adb(['logcat', '-d', '-v', 'threadtime']));
  writeFileSync(join(out, 'crashes.txt'), adb(['logcat', '-d', '-b', 'crash']));
} catch (error) {
  console.log(`logcat failed: ${error.message}`);
}

report.finishedAt = new Date().toISOString();
report.fixture ??= {...fixture};
writeFileSync(join(out, 'walk.json'), `${JSON.stringify(report, null, 2)}\n`);
const checked = report.steps.filter(entry => entry.check);
writeFileSync(join(out, 'checks.json'), `${JSON.stringify(checked.map(entry => ({id: entry.check, tasks: entry.tasks,
  pass: entry.ok, expected: entry.expected, actual: entry.actual, shots: entry.shots.map(item => item.file)})), null, 2)}\n`);
const failed = report.steps.filter(entry => !entry.ok);
const cell = text => String(text ?? '').replace(/\|/g, '/').replace(/\n/g, ' ');
const lines = ['## Phone walk', '', `Launcher entries: ${report.launchers.length} (${report.launchers.join(', ')})`, '',
  `Fixture site: ${report.fixture.origin} (${report.fixture.via})`, '',
  '| Step | Result | Expected | Actual and notes | Screenshots |', '| --- | --- | --- | --- | --- |'];
for (const entry of report.steps) {
  const notes = [entry.check ? entry.actual : '', ...entry.notes, !entry.check && entry.error ? `Error: ${entry.error}` : '']
    .filter(Boolean).join('; ');
  const name = entry.tasks?.length ? `${entry.step} (${entry.tasks.join(', ')})` : entry.step;
  lines.push(`| ${cell(name)} | ${entry.ok ? (entry.check ? 'pass' : 'ok') : 'failed'} | ${cell(entry.expected ?? '')} | ` +
    `${cell(notes)} | ${entry.shots.map(item => item.file).join(', ')} |`);
}
lines.push('', `${checked.filter(entry => entry.ok).length} of ${checked.length} checks passed; ` +
  `${failed.length} of ${report.steps.length} steps failed. Screenshots, UI dumps, logcat and the fixture server's ` +
  'requests are in the artifact.');
writeFileSync(join(out, 'summary.md'), `${lines.join('\n')}\n`);
console.log(lines.join('\n'));
// Exit 3 when the emulator died, so the workflow can walk once more on a fresh one.
if (emulatorGone) process.exitCode = 3;
