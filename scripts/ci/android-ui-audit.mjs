// Android UI audit capture (Owner, 12 Dec 2026: "a complete UI audit of the Android app: every screen, menu, sheet and
// drawer, with Beta testing on"). Drives the Canary debug build on a disposable emulator, in day and night, and keeps a
// PNG and a uiautomator dump for every screen, plus audit/index.json and audit/index.md. Usage with ANDROID_HOME set:
//   node scripts/ci/android-ui-audit.mjs <canary-debug.apk> <emulator-serial> <output-dir>
// It builds on scripts/ci/phone-walk.mjs (whose helpers are copied here, because that file runs a walk when imported).
// The web screens come from walk/audit/screens.json; walk/audit/crawl.mjs presses the menus and sheets a screen offers
// (inside the WebView, over the DevTools protocol, with walk/audit/web-helpers.js).
//   AUDIT_BUDGET_MIN (default 150)  total minutes for the modes run (the workflow runs day and night as two passes of 88); what is not done by then is listed as unreached
//   AUDIT_ONLY                      a comma-separated list of areas to run (web, native, browser, mini), for tests
//   AUDIT_ROUTES / AUDIT_MODES      a regular expression for the web screen names / day,night, for tests
//   WALK_PORT / WALK_LOG            the fixture server, as for the walk
import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import {existsSync, mkdirSync, readFileSync, readdirSync, writeFileSync} from 'node:fs';
import {join} from 'node:path';
import {setTimeout as delay} from 'node:timers/promises';
import {closeAll, crawlPage, discardProbe, probeOne, slug} from '../../walk/audit/crawl.mjs';
import {flatness} from '../../walk/audit/png.mjs';

const [apk, serial, out] = process.argv.slice(2);
const sdk = process.env.ANDROID_HOME ?? process.env.ANDROID_SDK_ROOT;
assert(apk && serial && out && sdk, 'Usage with ANDROID_HOME set: node scripts/ci/android-ui-audit.mjs <apk> <serial> <out>');
const dir = join(out, 'audit');
mkdirSync(dir, {recursive: true});

const pkg = 'io.github.mymayankyadav.lemma.canary';
const mainActivity = `${pkg}/io.github.mymayankyadav.lemma.MainActivity`;
const browserActivity = `${pkg}/io.github.mymayankyadav.lemma.browser.BrowserActivity`;
const phoneDataActivity = `${pkg}/io.github.mymayankyadav.lemma.lifedata.CanaryPhoneDataActivity`;
const betaKey = 'lemma.v7.beta-testing';
const adbPath = join(sdk, 'platform-tools', 'adb');
const walkDir = new URL('../../walk/', import.meta.url);
const helpers = readFileSync(new URL('audit/web-helpers.js', walkDir), 'utf8');
const routes = JSON.parse(readFileSync(new URL('audit/screens.json', walkDir), 'utf8')).routes;
const fixturePort = Number(process.env.WALK_PORT || 8765);
const fixture = `http://10.0.2.2:${fixturePort}`;
const routeFilter = process.env.AUDIT_ROUTES ? new RegExp(process.env.AUDIT_ROUTES) : null;
const modes = (process.env.AUDIT_MODES || 'day,night').split(',');
const only = process.env.AUDIT_ONLY ? new Set(process.env.AUDIT_ONLY.split(',')) : null;
const startedAt = Date.now();
const budgetMs = Number(process.env.AUDIT_BUDGET_MIN || 150) * 60_000;
const size = '1080x2400 @ 420 dpi (phone)';

const captures = [];
let sequence = 0;
if (process.env.AUDIT_CONTINUE && existsSync(join(dir, 'index.json'))) {
  // A second pass (night, on a fresh emulator) adds to the first pass's index.
  const earlier = JSON.parse(readFileSync(join(dir, 'index.json'), 'utf8'));
  captures.push(...earlier.captures);
  sequence = Math.max(0, ...captures.map(item => Number(item.file.slice(0, 3)) || 0));
}
let mode = 'day';
let emulatorGone = false;
let devtoolsPort = 9333;
let areaDeadline = Infinity;
const logLines = [];

const log = message => { logLines.push(message); console.log(message); };

// --- adb ----------------------------------------------------------------------------------------------------------

function adb(args, {binary = false, timeout = 120_000} = {}) {
  return execFileSync(adbPath, ['-s', serial, ...args],
    {encoding: binary ? 'buffer' : 'utf8', timeout, maxBuffer: 512 * 1024 * 1024, stdio: ['ignore', 'pipe', 'pipe']});
}
const sh = (...args) => adb(['shell', ...args]).trim();
const key = code => sh('input', 'keyevent', String(code));
const quote = value => `'${String(value).replace(/'/g, `'\\''`)}'`;

function decode(value) {
  return value.replace(/&quot;/g, '"').replace(/&apos;/g, "'").replace(/&lt;/g, '<').replace(/&gt;/g, '>')
    .replace(/&#10;/g, '\n').replace(/&amp;/g, '&');
}

function dump() {
  try {
    const direct = adb(['exec-out', 'uiautomator', 'dump', '/dev/stdout'], {timeout: 40_000});
    const xml = direct.slice(direct.indexOf('<?xml'), direct.lastIndexOf('</hierarchy>') + 12);
    if (xml.includes('<hierarchy')) return xml;
  } catch { /* fall back to the file */ }
  try {
    sh('uiautomator', 'dump', '/sdcard/ui-audit.xml');
    return sh('cat', '/sdcard/ui-audit.xml');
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
const idOf = node => (node['resource-id'] ?? '').replace(/^.*:id\//, '');
const area = node => (node.box[2] - node.box[0]) * (node.box[3] - node.box[1]);

function tapBox([x1, y1, x2, y2]) {
  sh('input', 'tap', String(Math.round((x1 + x2) / 2)), String(Math.round((y1 + y2) / 2)));
}

function findLabel(xml, wanted) {
  const all = nodes(xml);
  const test = typeof wanted === 'string' ? text => text === wanted : text => wanted.test(text);
  const near = typeof wanted === 'string' ? text => text.toLowerCase().startsWith(wanted.toLowerCase()) : () => false;
  const exact = all.filter(node => test(label(node)));
  const starts = all.filter(node => near(label(node)));
  return [...exact, ...starts].sort((a, b) => (test(label(a)) ? 0 : 1) - (test(label(b)) ? 0 : 1) || area(a) - area(b))[0];
}

const findId = (all, wanted) => wanted.split('|').map(id => all.find(node => (node['resource-id'] ?? '').endsWith(`:id/${id}`)))
  .find(Boolean);

function resumedActivity() {
  return sh('dumpsys', 'activity', 'activities').split('\n')
    .filter(line => /topResumedActivity|mResumedActivity|ResumedActivity:/.test(line)).join(' ');
}

async function waitForResumed(part, timeout = 120_000) {
  const started = Date.now();
  while (Date.now() - started < timeout) {
    if (resumedActivity().includes(part)) return Math.round((Date.now() - started) / 1000);
    await delay(1_500);
  }
  throw new Error(`${part} was not in front after ${timeout / 1000} s`);
}

// --- WebView over the DevTools protocol ----------------------------------------------------------------------------

let cachedPage;
async function webPage(fresh = false) {
  if (cachedPage && !fresh && Date.now() - cachedPage.at < 30_000) return cachedPage.page;
  const sockets = sh('cat', '/proc/net/unix').split('\n').map(line => /@(webview_devtools_remote_\d+)/.exec(line)?.[1])
    .filter(Boolean);
  const pid = sh('pidof', pkg).split(/\s+/)[0];
  const socket = sockets.find(name => name.endsWith(`_${pid}`)) ?? sockets[0];
  if (!socket) return undefined;
  adb(['forward', `tcp:${devtoolsPort}`, `localabstract:${socket}`]);
  const response = await fetch(`http://127.0.0.1:${devtoolsPort}/json/list`, {signal: AbortSignal.timeout(3_000)});
  const pages = (await response.json()).filter(page => page.type === 'page' && page.webSocketDebuggerUrl);
  const page = pages.find(item => item.url.startsWith('https://localhost/lemma')) ?? pages[0];
  cachedPage = page ? {page, at: Date.now()} : undefined;
  return page;
}

async function cdpOn(page, method, params, timeout) {
  const socket = new WebSocket(`ws://127.0.0.1:${devtoolsPort}${new URL(page.webSocketDebuggerUrl).pathname}`);
  const request = {id: 1, method, params};
  let timer;
  try {
    return await new Promise((resolve, reject) => {
      timer = setTimeout(() => reject(new Error('Timed out evaluating in the WebView')), timeout);
      socket.addEventListener('open', () => socket.send(JSON.stringify(request)), {once: true});
      socket.addEventListener('error', () => reject(Object.assign(new Error('Could not connect to the WebView debugger'), {connect: true})), {once: true});
      socket.addEventListener('message', ({data}) => {
        const reply = JSON.parse(data);
        if (reply.id !== request.id) return;
        if (reply.result?.exceptionDetails) reject(new Error(JSON.stringify(reply.result.exceptionDetails).slice(0, 400)));
        else resolve(method === 'Runtime.evaluate' ? reply.result?.result?.value : reply.result);
      });
    });
  } finally {
    clearTimeout(timer);
    socket.close();
  }
}

async function evaluate(expression, timeout = 8_000) {
  return cdp('Runtime.evaluate', {expression, returnByValue: true, awaitPromise: true, userGesture: true}, timeout);
}

async function cdp(method, params, timeout = 8_000) {
  let page = await webPage();
  if (!page) throw new Error('No WebView page to inspect');
  try {
    return await cdpOn(page, method, params, timeout);
  } catch (error) {
    if (!error.connect) throw error;
    cachedPage = undefined;
    page = await webPage(true);
    if (!page) throw new Error('No WebView page to inspect');
    return cdpOn(page, method, params, timeout);
  }
}

/** Run an expression with walk/audit/web-helpers.js installed (it is installed again after every page load). */
function web(expression, timeout) {
  return evaluate(`${helpers}\n;(async () => (${expression}))()`, timeout);
}

/**
 * Call a LemmaLife plugin method without waiting inside the evaluation: a method that opens another activity sends the
 * WebView to the background, where its promise would not settle until Lemma is back in front. The reply is polled.
 */
async function nativeCall(method, args = {}, wait = 15_000) {
  const slot = `__audit_${method}`;
  await evaluate(`window.${slot} = undefined; window.Capacitor.nativePromise('LemmaLife', ${JSON.stringify(method)}, ${JSON.stringify(args)})
    .then(reply => { window.${slot} = 'ok ' + JSON.stringify(reply ?? null); }).catch(error => { window.${slot} = 'error: ' + error.message; }); true`);
  const until = Date.now() + wait;
  while (Date.now() < until) {
    await delay(700);
    try {
      const value = await evaluate(`window.${slot}`, 4_000);
      if (value) return value;
    } catch { /* the page is in the background */ }
  }
  return 'no reply (the WebView was probably in the background)';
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

// --- Capture and index ----------------------------------------------------------------------------------------------

const fileSlug = text => String(text).replace(/[^A-Za-z0-9-]+/g, '-').replace(/-+/g, '-').replace(/^-|-$/g, '').slice(0, 90) || 'screen';
const timeLeft = () => startedAt + budgetMs - Date.now();
const outOfTime = () => Date.now() > areaDeadline || timeLeft() < 0;

function addEntry(entry) {
  captures.push({size, mode, ...entry});
  if (captures.length % 15 === 0) writeIndex();
}

/**
 * Capture the screen as `<nnn>-<area>-<screen>-<day|night>`. A screenshot taken right after a launch or a share can be
 * blank white while the UI dump already has the content, so it is taken again (with a repaint nudge) until the WebView
 * has painted; only a screen that stays flat is marked blank. `secure` is for FLAG_SECURE windows: the screenshot is
 * black by design, the dump is kept.
 */
async function capture({area: areaName, screen, steps, note = '', secure = false, tries = 5, settle = 600}) {
  const name = `${String(++sequence).padStart(3, '0')}-${areaName}-${fileSlug(screen)}-${mode}`;
  await delay(settle);
  let png;
  let xml = '';
  let flat = {share: 0, colour: '', colours: 0, blank: false};
  let via = '';
  for (let attempt = 1; attempt <= tries; attempt += 1) {
    png = adb(['exec-out', 'screencap', '-p'], {binary: true});
    try { flat = flatness(png); } catch (error) { flat = {share: 0, colour: '', colours: 0, blank: false, error: error.message}; }
    xml = dump();
    if (secure || !flat.blank || attempt === tries) break;
    // Blank so far: the WebView has not painted. Give it time, then a touch of real input, then a pause and resume.
    await delay(1_200);
    if (attempt === 1) {
      sh('input', 'swipe', '540', '1300', '540', '1285', '60');
      await web('__audit.nudge()', 4_000).catch(() => {});
    } else if (attempt === 2 && /lemma\.MainActivity/.test(resumedActivity())) {
      key(3);
      await delay(1_200);
      sh('am', 'start', '-n', mainActivity);
      await delay(2_500);
    } else if (attempt === 3 && /lemma\.MainActivity/.test(resumedActivity())) {
      // The WebView's own picture of the page (the page and its sheets, not the system bars), when the surface stays white.
      try {
        const shot = await cdp('Page.captureScreenshot', {format: 'png'}, 15_000);
        const buffer = Buffer.from(shot.data, 'base64');
        if (!flatness(buffer).blank) { png = buffer; via = 'WebView capture (DevTools Page.captureScreenshot), because the screen capture stayed blank; it has no status or navigation bar'; break; }
      } catch { /* keep trying the screen capture */ }
    }
  }
  writeFileSync(join(dir, `${name}.png`), png);
  if (xml) writeFileSync(join(dir, `${name}.xml`), xml);
  const visible = [...new Set(nodes(xml).map(label).filter(Boolean))].slice(0, 14);
  let status = 'ok';
  let reason = '';
  if (secure || (flat.colour === '#000000' && flat.share > 0.999 && visible.length)) {
    status = 'secure';
    reason = 'FLAG_SECURE window: Android draws it black in screenshots; the UI dump is kept';
  } else if (flat.blank && !via) {
    status = 'blank';
    reason = `the screenshot stayed one flat colour (${flat.colour}, ${(flat.share * 100).toFixed(1)}% of the screen) after ${tries} tries` +
      (visible.length ? `; the UI dump has ${visible.length}+ labelled items` : '; the UI dump has no labels either');
  }
  if (via) note = `${note ? `${note}; ` : ''}${via}`;
  addEntry({file: `${name}.png`, dump: xml ? `${name}.xml` : '', area: areaName, screen, steps, status, reason, note, visible});
  return {xml, status};
}

function unreached(areaName, screen, steps, reason) {
  log(`unreached ${areaName}/${screen}: ${reason}`);
  addEntry({file: '', dump: '', area: areaName, screen, steps, status: 'unreached', reason, note: '', visible: []});
}

/** A screen that failed: keep what was on screen for the diagnosis, and list it as unreached. */
async function failed(areaName, screen, steps, error) {
  const reason = String(error?.message ?? error).split('\n')[0].slice(0, 220);
  log(`failed ${areaName}/${screen}: ${reason}`);
  try {
    const shotNumber = String(++sequence).padStart(3, '0');
    const name = `${shotNumber}-${areaName}-${fileSlug(screen)}-${mode}`;
    writeFileSync(join(dir, `${name}.png`), adb(['exec-out', 'screencap', '-p'], {binary: true}));
    const xml = dump();
    if (xml) writeFileSync(join(dir, `${name}.xml`), xml);
    addEntry({file: `${name}.png`, dump: xml ? `${name}.xml` : '', area: areaName, screen, steps, status: 'unreached',
      reason: `${reason} (the file shows the screen when it failed)`, note: '', visible: []});
  } catch {
    unreached(areaName, screen, steps, reason);
  }
}

/** Run one capture task; an error is recorded and the audit goes on. */
async function attempt(areaName, screen, steps, action) {
  if (outOfTime()) { unreached(areaName, screen, steps, 'the time budget for this part ran out'); return false; }
  if (!emulatorGone) {
    try { adb(['get-state'], {timeout: 15_000}); } catch { emulatorGone = true; }
  }
  if (emulatorGone) { unreached(areaName, screen, steps, 'the emulator is gone'); return false; }
  try {
    await action();
    return true;
  } catch (error) {
    await failed(areaName, screen, steps, error);
    return false;
  }
}

function writeIndex() {
  const byStatus = {};
  for (const item of captures) byStatus[item.status] = (byStatus[item.status] ?? 0) + 1;
  writeFileSync(join(dir, 'index.json'), `${JSON.stringify({
    app: pkg, apk, startedAt: new Date(startedAt).toISOString(), finishedAt: new Date().toISOString(), size,
    betaTesting: 'on (localStorage lemma.v7.beta-testing = 1; the Welcome/sign-in captures were taken with it on)',
    counts: byStatus, captures}, null, 2)}\n`);
}

const cell = text => String(text ?? '').replace(/\|/g, '/').replace(/\n/g, ' ');

function writeMarkdown() {
  const areas = [...new Set(captures.map(item => item.area))];
  const lines = ['# Android UI audit', '', `App: ${pkg}. Phone ${size}. Beta testing on. ${captures.filter(item => item.file).length} files, ` +
    `${captures.filter(item => item.status === 'unreached').length} entries unreached.`, ''];
  for (const areaName of areas) {
    const rows = captures.filter(item => item.area === areaName);
    lines.push(`## ${areaName}`, '', '| File | Screen | Mode | Status | How it was reached | Notes |', '| --- | --- | --- | --- | --- | --- |');
    for (const item of rows) {
      lines.push(`| ${item.file || '(none)'} | ${cell(item.screen)} | ${item.mode} | ${item.status} | ${cell(item.steps)} | ` +
        `${cell([item.reason, item.note].filter(Boolean).join('; '))} |`);
    }
    lines.push('');
  }
  const missing = captures.filter(item => item.status === 'unreached');
  lines.push('## Screens that could not be reached', '');
  if (!missing.length) lines.push('None.');
  for (const item of missing) lines.push(`- ${item.area} / ${item.screen} (${item.mode}): ${item.reason}. Steps: ${item.steps}`);
  const bad = captures.filter(item => item.status === 'blank' || item.status === 'secure');
  lines.push('', '## Blank and secure screens', '');
  if (!bad.length) lines.push('None.');
  for (const item of bad) lines.push(`- ${item.file} (${item.status}): ${item.reason}`);
  writeFileSync(join(dir, 'index.md'), `${lines.join('\n')}\n`);
}

// --- Native helpers -----------------------------------------------------------------------------------------------

function openInBrowser(url) {
  sh('am', 'start', '-a', 'android.intent.action.VIEW', '-d', quote(url), '-n', browserActivity);
}

async function ensureBrowser(url = `${fixture}/article.html`) {
  if (resumedActivity().includes('BrowserActivity')) return;
  openInBrowser(url);
  await waitForResumed('BrowserActivity', 60_000);
  await delay(4_000);
}

/** Continue past the native Welcome sheet a fresh install shows, capturing it first. */
async function welcome() {
  for (let tries = 0; tries < 6; tries += 1) {
    const xml = dump();
    if (!xml) { await delay(2_000); continue; }
    if (!/text="Welcome"|content-desc="Welcome"/.test(xml)) {
      if (tries > 0) await delay(2_500);
      return;
    }
    if (tries === 0) await capture({area: 'onboarding', screen: 'welcome-sheet', steps: 'fresh data: launch Lemma Canary', settle: 1_500});
    const button = findLabel(xml, tries < 2 ? 'Continue' : 'Close');
    if (!button) { await delay(2_000); continue; }
    tapBox(button.box);
    await delay(3_000);
  }
}

async function launchMain() {
  sh('am', 'start', '-n', mainActivity);
  await waitForResumed('lemma.MainActivity');
  await waitForApp(120_000);
  await delay(3_000);
}

/** The example workspace ("?demo=1") with Beta testing on, in front, whatever happened to the app before. */
async function ensureWeb() {
  if (!resumedActivity().includes('lemma.MainActivity')) {
    sh('am', 'start', '-n', mainActivity);
    try { await waitForResumed('lemma.MainActivity', 60_000); } catch { /* the checks below say what is wrong */ }
    await delay(1_500);
  }
  let state;
  try {
    state = await evaluate(`({search: location.search, mounted: Boolean(document.getElementById('root')?.childElementCount),
      beta: localStorage.getItem('${betaKey}')})`);
  } catch {
    sh('am', 'force-stop', pkg);
    await launchMain();
    state = await evaluate(`({search: location.search, mounted: true, beta: localStorage.getItem('${betaKey}')})`);
  }
  if (state.beta !== '1') {
    await evaluate(`localStorage.setItem('${betaKey}', '1'); true`);
    state.search = '';
  }
  if (state.search !== '?demo=1' || !state.mounted) {
    await evaluate("setTimeout(() => { location.href = location.origin + '/lemma/?demo=1#/'; }, 50); true");
    await delay(3_000);
    await waitForApp(120_000);
    await delay(3_500);
    await welcome();
  }
}

async function goto(path) {
  await web(`(() => { if (location.hash !== ${JSON.stringify('#' + path)}) location.hash = ${JSON.stringify(path)}; return true; })()`);
  await delay(1_300);
}

async function gotoHard(path) {
  // A fresh load of a route: the app is rebuilt, so sheets and menus from the last screen are gone.
  await evaluate(`setTimeout(() => { location.hash = ${JSON.stringify(path)}; location.reload(); }, 50); true`);
  await delay(2_500);
  await waitForApp(60_000);
  await delay(1_500);
}

const nativeOverlay = () => /resource-id="android:id\/(button2|datePicker|timePicker)|DatePicker|TimePicker|android\.app\.AlertDialog/.test(dump());

function activitiesLabel() {
  return resumedActivity().replace(/\s+/g, ' ').trim().slice(0, 160);
}

// --- The crawl context ----------------------------------------------------------------------------------------------

const knownPaths = new Set(routes.map(route => route.path.split('?')[0]));
const discarded = new Set();
const ctx = {
  seen: new Set(),
  eval: expression => web(expression),
  outOfTime,
  log,
  wait: ms => delay(ms),
  escape: async () => { key(111); },
  back: async () => { key(4); },
  nativeOverlay: async () => nativeOverlay(),
  async goto(path) {
    try { await goto(path); } catch { await gotoHard(path); }
    if (await web('__audit.layers()').catch(() => 1)) await gotoHard(path);
  },
  async shot({screen, steps, note, path}) {
    if (path && knownPaths.has(path)) {
      log(`skipped a capture of ${screen}: ${path} is a route of its own`);
      return;
    }
    await capture({area: ctx.area, screen, steps, note});
  },
  async unreached(screen, steps, reason) { unreached(ctx.area, screen, steps, reason); },
  async afterSheet(route, base) {
    if (discarded.has(base) || discarded.size >= 4 || !/capture--(task|card|thought|time-block|quick)/.test(base)) return;
    discarded.add(base);
    const result = await discardProbe(ctx, route, base);
    log(`discard probe on ${base}: ${result}`);
  },
  area: 'web',
};

// --- Web screens -------------------------------------------------------------------------------------------------------

async function webArea() {
  ctx.area = 'web';
  ctx.seen.clear();
  discarded.clear();
  const todayExplicit = [
    ['lemma-bar-empty', 'press the Lemma bar (Search or ask Lemma)', '^Search or ask Lemma', null],
    ['lemma-bar-typed', 'press the Lemma bar, type "lemma bridges"', '^Search or ask Lemma', 'lemma bridges'],
  ];
  for (const route of routes) {
    if (['onboarding'].includes(route.group) || (routeFilter && !routeFilter.test(route.name))) continue;
    const screen = `${route.group}-${route.name}`;
    await attempt('web', screen, `open #${route.path}`, async () => {
      await ensureWeb();
      await ctx.goto(route.path);
      await delay(800);
      await capture({area: 'web', screen, steps: `open #${route.path} (example workspace, Beta testing on)`});
      if (route.path === '/') {
        for (const [name, steps, match, text] of todayExplicit) {
          const clicked = await web(`__audit.clickMatch('page', ${JSON.stringify(match)})`);
          if (!clicked) { unreached('web', name, steps, 'no such control on Today'); continue; }
          await delay(1_300);
          if (text) { await web(`__audit.typeFirst(${JSON.stringify(text)})`); await delay(1_200); }
          await capture({area: 'web', screen: `today--${name}`, steps});
          await closeAll(ctx, route);
        }
        // The Capture menu, and each of its items.
        const capturePlus = (await web('__audit.controls("page")')).find(item => item.label === 'Capture');
        if (capturePlus) await probeOne(ctx, route, capturePlus);
        else unreached('web', 'today--capture-menu', 'press Capture (+)', 'no Capture control on Today');
        // Every "…" actions menu on Today's rows, the dock's shortcut menus, and the first few other controls.
        const all = await web('__audit.controls("page")');
        for (const item of all.filter(entry => /^Actions for /.test(entry.label)).slice(0, 7)) {
          const current = (await web('__audit.controls("page")')).find(entry => entry.label === item.label) ?? item;
          await probeOne(ctx, route, current);
        }
        for (const item of all.filter(entry => entry.inDock && /shortcuts$/i.test(entry.label))) {
          const current = (await web('__audit.controls("page")')).find(entry => entry.label === item.label) ?? item;
          await probeOne(ctx, route, current);
        }
        await crawlPage(ctx, route, {max: 8});
      } else if (/^(\/calendar|\/money\/spend|\/money\/invest|\/settings|\/p\/real-analysis\/tutor|\/more)$/.test(route.path.split('?')[0]) ||
        route.name === 'calendar') {
        await crawlPage(ctx, route, {max: 5});
      } else {
        await crawlPage(ctx, route, {max: 2});
      }
    });
  }
}

/** The sign-in and welcome pages, before the example workspace, then the notification permission prompt. */
async function firstRun() {
  ctx.area = 'onboarding';
  sh('am', 'force-stop', pkg);
  sh('pm', 'clear', pkg);
  try { sh('pm', 'revoke', pkg, 'android.permission.POST_NOTIFICATIONS'); } catch { /* not granted */ }
  await attempt('onboarding', 'first-launch', 'fresh data, launch Lemma Canary', async () => {
    sh('am', 'start', '-n', mainActivity);
    await waitForResumed('lemma.MainActivity');
    await waitForApp(120_000);
    // Beta testing on before anything else is shown.
    await evaluate(`localStorage.setItem('${betaKey}', '1'); setTimeout(() => location.reload(), 50); true`);
    await delay(2_500);
    await waitForApp(90_000);
    await delay(4_000);
    await welcome();
    await capture({area: 'onboarding', screen: 'sign-in-first-screen', steps: 'after the Welcome sheet, Beta testing on', settle: 1_500});
  });
  for (const route of routes.filter(item => item.group === 'onboarding')) {
    await attempt('onboarding', route.name, `open #${route.path} without the example workspace`, async () => {
      await goto(route.path);
      await delay(1_000);
      await capture({area: 'onboarding', screen: route.name, steps: `open #${route.path} before entering the example workspace`});
      await closeAll(ctx, route);
      // The sign-in page's own sheets and menus.
      await crawlPage(ctx, {...route, name: route.name}, {max: 3});
    });
  }
  await attempt('native', 'notification-permission-prompt', 'LemmaLife.requestNotifications on a fresh install', async () => {
    const before = await nativeCall('notificationStatus', {}, 5_000);
    log(`notification status before the request: ${before}; granted in package dump: ${/POST_NOTIFICATIONS: granted=true/.test(sh('dumpsys', 'package', pkg))}`);
    await evaluate("setTimeout(() => window.Capacitor.nativePromise('LemmaLife', 'requestNotifications', {}).then(reply => { window.__audit_notify = JSON.stringify(reply); }).catch(() => {}), 50); true");
    let xml = '';
    for (let tries = 0; tries < 8; tries += 1) {
      await delay(1_500);
      xml = dump();
      if (/permissioncontroller|permission_allow_button|Allow .* to send you notifications/.test(xml)) break;
    }
    if (!/permissioncontroller|permission_allow_button|send you notifications/.test(xml)) {
      throw new Error(`the permission prompt did not appear (status before: ${before.slice(0, 120)}; reply: ${await evaluate('window.__audit_notify').catch(() => '?')})`);
    }
    await capture({area: 'native', screen: 'notification-permission-prompt', steps: 'LemmaLife.requestNotifications on a fresh install'});
    const allow = findLabel(xml, /^Allow$/) ?? findLabel(xml, /^While using/);
    if (allow) tapBox(allow.box);
    await delay(1_500);
  });
  // Whatever happened, notifications are on for the notification checks below.
  try { sh('pm', 'grant', pkg, 'android.permission.POST_NOTIFICATIONS'); } catch { /* already granted */ }
  await attempt('onboarding', 'example-workspace', 'sign-in page: Try the example workspace', async () => {
    sh('am', 'start', '-n', mainActivity);
    await delay(2_000);
    await evaluate("setTimeout(() => { location.href = location.origin + '/lemma/?demo=1#/'; }, 50); true");
    await delay(3_000);
    await waitForApp(120_000);
    await delay(4_000);
    await welcome();
    const state = await evaluate(`({beta: localStorage.getItem('${betaKey}'), search: location.search, v12: document.documentElement.dataset.v12 ?? null})`);
    log(`example workspace: ${JSON.stringify(state)}`);
    if (state.beta !== '1') {
      await evaluate(`localStorage.setItem('${betaKey}', '1'); setTimeout(() => location.reload(), 50); true`);
      await delay(2_500);
      await waitForApp(90_000);
    }
    await delay(2_000);
  });
}

// --- Native Android screens ------------------------------------------------------------------------------------------------

async function launcherMenu() {
  await attempt('native', 'launcher-long-press-menu', 'Home, open the app list, long-press the Lemma Canary icon', async () => {
    key(3);
    await delay(1_500);
    sh('input', 'swipe', '540', '1900', '540', '300', '700');
    await delay(2_000);
    const drawer = await capture({area: 'native', screen: 'launcher-all-apps', steps: 'Home, swipe up for the app list'});
    const icon = nodes(drawer.xml).find(node => label(node) === 'Lemma Canary');
    if (!icon) throw new Error('no "Lemma Canary" icon in the launcher\'s app list');
    const [x1, y1, x2, y2] = icon.box;
    const x = String(Math.round((x1 + x2) / 2)), y = String(Math.round((y1 + y2) / 2));
    sh('input', 'swipe', x, y, x, y, '1500');
    await delay(2_000);
    await capture({area: 'native', screen: 'launcher-long-press-menu', steps: 'long-press the Lemma Canary icon in the app list'});
    key(4);
    key(3);
  });
}

/** A signed-in-looking local session, so Phone data shows its sources. It is cleared again; nothing is sent anywhere. */
function fakeSessionArgs() {
  const encode = value => Buffer.from(JSON.stringify(value)).toString('base64url');
  const owner = '00000000-0000-4000-8000-0000000a0d17';
  const now = Math.floor(Date.now() / 1000);
  const token = `${encode({alg: 'none', typ: 'JWT'})}.${encode({sub: owner, role: 'authenticated', aud: 'authenticated',
    iss: 'https://yemqnhnztlbyxmjxidis.supabase.co/auth/v1', session_id: 'ui-audit-session', is_anonymous: false, exp: now + 7200})}.audit`;
  return {url: 'https://yemqnhnztlbyxmjxidis.supabase.co', key: 'ui-audit-key', accessToken: token, expiresAt: (now + 7200) * 1000,
    ownerId: owner, device: 'ui-audit'};
}

async function phoneData() {
  const setup = async signedIn => {
    sh('am', 'force-stop', pkg);
    await launchMain();
    if (signedIn) log(`fake local session: ${await nativeCall('setSession', fakeSessionArgs(), 15_000)}`);
    const reply = await nativeCall('phoneDataOpen', {}, 4_000);
    try { await waitForResumed('CanaryPhoneDataActivity', 15_000); } catch {
      sh('am', 'start', '-n', phoneDataActivity);
      await waitForResumed('CanaryPhoneDataActivity', 15_000);
      log(`phoneDataOpen (${reply}) did not open the screen; started it directly`);
    }
    await delay(2_000);
  };
  await attempt('native', 'phone-data-signed-out', 'LemmaLife.phoneDataOpen in the example workspace (no signed-in account)', async () => {
    await setup(false);
    await capture({area: 'native', screen: 'phone-data-signed-out', steps: 'LemmaLife.phoneDataOpen in the example workspace'});
  });
  await attempt('native', 'phone-data', 'LemmaLife.phoneDataOpen with a local test session', async () => {
    await setup(true);
    let xml = (await capture({area: 'native', screen: 'phone-data', steps: 'LemmaLife.phoneDataOpen with a local test session (owner set through LemmaLife.setSession)'})).xml;
    for (const [button, screen] of [['Health Connect', 'health-connect'], ['Screen time', 'screen-time'], ['IMSc mail', 'imsc-mail']]) {
      await attempt('native', `phone-data-${screen}`, `Phone data > ${button}`, async () => {
        if (!resumedActivity().includes('CanaryPhoneDataActivity')) await setup(true);
        xml = dump();
        const node = findLabel(xml, button);
        if (!node) throw new Error(`no "${button}" button (${nodes(xml).map(label).filter(Boolean).slice(0, 6).join(' | ')})`);
        tapBox(node.box);
        await delay(3_000);
        await capture({area: 'native', screen: `phone-data-${screen}`, steps: `Phone data > ${button}`, note: activitiesLabel()});
        // Privacy and permission links on the screen it opened.
        const privacy = findLabel(dump(), /privacy|permission|rationale/i);
        if (privacy && screen === 'health-connect') {
          tapBox(privacy.box);
          await delay(2_500);
          await capture({area: 'native', screen: `phone-data-${screen}-privacy`, steps: `Phone data > ${button} > ${label(privacy)}`, note: activitiesLabel()});
          key(4);
          await delay(1_200);
        }
        key(4);
        await delay(1_500);
      });
    }
    try { sh('am', 'start', '-n', mainActivity); await delay(2_500); await nativeCall('clearSession', {}, 8_000); } catch { /* gone */ }
  });
  // Leave the example workspace in place for what follows.
  sh('am', 'force-stop', pkg);
  await launchMain();
}

async function focusNotification() {
  await attempt('native', 'focus-timer-notification', 'LemmaLife.timerUpdate (a running focus timer), then pull down the notification shade', async () => {
    const now = Date.now();
    const state = {entryId: 'ui-audit-entry', status: 'running', intention: 'Audit focus', context: 'Real Analysis', mode: 'pomodoro',
      entryStartedAt: now, focusedMs: 0, asOf: now, phaseEndsAt: now + 25 * 60_000, phaseMs: 25 * 60_000, cycle: 1, cycles: 4,
      focusMinutes: 25, breakMinutes: 5, version: 1};
    await ensureWeb();
    const reply = await nativeCall('timerUpdate', {state});
    log(`timerUpdate: ${reply}`);
    await delay(2_500);
    sh('cmd', 'statusbar', 'expand-notifications');
    await delay(2_500);
    await capture({area: 'native', screen: 'focus-timer-notification-shade', steps: `timerUpdate (${reply}), then expand the notification shade`, note: reply});
    // The notification's own actions, if any are shown, are listed in the dump; nothing is pressed.
    sh('cmd', 'statusbar', 'collapse');
    await delay(1_000);
  });
  await attempt('native', 'quick-settings-tiles', 'add the Focus and Capture tiles, open Quick Settings', async () => {
    const notes = [];
    for (const tile of ['FocusTileService', 'CaptureTileService']) {
      try { notes.push(`${tile}: ${sh('cmd', 'statusbar', 'add-tile', `${pkg}/io.github.mymayankyadav.lemma.${tile}`).slice(0, 80) || 'added'}`); }
      catch (error) { notes.push(`${tile}: ${String(error.message).split('\n')[0].slice(0, 80)}`); }
    }
    await delay(1_000);
    sh('cmd', 'statusbar', 'expand-settings');
    await delay(2_500);
    const first = await capture({area: 'native', screen: 'quick-settings-panel', steps: 'expand Quick Settings', note: notes.join('; ')});
    // The full panel (a second pull) shows every tile.
    sh('input', 'swipe', '540', '700', '540', '1500', '300');
    await delay(1_500);
    await capture({area: 'native', screen: 'quick-settings-panel-expanded', steps: 'expand Quick Settings, then pull again', note: notes.join('; ')});
    const tile = findLabel(first.xml, /focus|capture/i);
    log(`quick settings: ${notes.join('; ')}; tile found: ${tile ? label(tile) : 'no'}`);
    if (!tile) unreached('native', 'quick-settings-tile', 'find the Lemma tile in Quick Settings', `no Lemma tile in the panel (${notes.join('; ')})`);
    sh('cmd', 'statusbar', 'collapse');
    try { sh('cmd', 'statusbar', 'remove-tile', `${pkg}/io.github.mymayankyadav.lemma.FocusTileService`); } catch { /* nothing to remove */ }
    try { sh('cmd', 'statusbar', 'remove-tile', `${pkg}/io.github.mymayankyadav.lemma.CaptureTileService`); } catch { /* nothing to remove */ }
  });
  try { await ensureWeb(); await nativeCall('timerClear', {}, 8_000); } catch { /* gone */ }
}

const shareCases = [
  {id: 'text', payload: 'share-text.txt', as: 'text', note: 'text'},
  {id: 'link', payload: 'share-link.txt', as: 'text', note: 'a link'},
  {id: 'image', payload: 'share-image.png', as: 'image/png', note: 'an image'},
  {id: 'pdf', payload: 'walk-handout.pdf', as: 'application/pdf', note: 'a PDF'},
  {id: 'csv', payload: 'walk-statement.csv', as: 'text/csv', note: 'a CSV'},
];

async function share(item, target) {
  const component = target === 'ask' ? `${pkg}/io.github.mymayankyadav.lemma.AskClaudeShareActivity` : mainActivity;
  const source = `/data/local/tmp/walk/${item.payload}`;
  if (item.as === 'text') {
    sh(`am start -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT "$(cat ${source})" -n ${component}`);
    return;
  }
  sh(`cat ${source} | run-as ${pkg} sh -c 'mkdir -p cache/walk && cat > cache/walk/${item.payload}'`);
  sh('am', 'start', '-a', 'android.intent.action.SEND', '-t', item.as, '--eu', 'android.intent.extra.STREAM',
    `content://${pkg}.fileprovider/cache/walk/${item.payload}`, '--grant-read-uri-permission', '-n', component);
}

async function shareTargets() {
  for (const target of ['lemma', 'ask']) {
    for (const item of shareCases) {
      const screen = `share-${item.id}-to-${target === 'ask' ? 'ask-claude' : 'add-to-lemma'}`;
      await attempt('native', screen, `share ${item.note} (${item.payload}) from another app to ${target === 'ask' ? 'Ask Claude' : 'Add to Lemma'}`, async () => {
        await ensureWeb();
        await share(item, target);
        await delay(5_000);
        const secure = target === 'ask';
        await capture({area: 'native', screen, secure, tries: secure ? 1 : 5, settle: 2_000,
          steps: `share ${item.note} (${item.payload}) from another app to ${target === 'ask' ? 'Ask Claude' : 'Add to Lemma'}`,
          note: `in front: ${activitiesLabel()}`});
        key(4);
        await delay(1_500);
        if (!resumedActivity().includes('lemma.MainActivity') && target === 'ask') { try { await launchMain(); } catch { /* next share starts it */ } }
      });
    }
  }
  sh('am', 'force-stop', pkg);
  await launchMain();
}

// --- The browser (GeckoView) ------------------------------------------------------------------------------------------

/** Tap a control of the browser by view id or by label; returns what was tapped. */
function tapChrome(xml, {ids, text}) {
  const all = nodes(xml);
  const byId = ids ? findId(all, ids) : undefined;
  const found = byId ?? (text ? findLabel(xml, text) : undefined);
  if (!found) return undefined;
  tapBox(found.box);
  return label(found) || idOf(found);
}

/** Press Back until the browser is showing a page again (at most `max` times). */
async function backToPage(max = 3) {
  for (let i = 0; i < max; i += 1) {
    const xml = dump();
    if (findId(nodes(xml), 'browser_omnibox_pill|browser_v12_band|browser_omnibox')) return;
    key(4);
    await delay(1_200);
    if (!resumedActivity().includes('BrowserActivity')) await ensureBrowser();
  }
}

const menuDeny = /delete|clear|erase|close all|quit|exit|remove|reset|forget|sign out|log out|quick delete/i;

/** Menu items that change the page or the tabs go last, so the page stays the same for the others. */
const menuLate = /new|private|mini|forward|back|bookmark$|desktop|translate|reader/i;

async function menuCrawl() {
  const article = `${fixture}/article.html`;
  const openMenu = async () => {
    const tapped = tapChrome(dump(), {ids: 'browser_menu', text: /^Menu$/});
    if (!tapped) throw new Error('no Menu control');
    await delay(1_800);
  };
  /** Find a menu item in the open menu, scrolling the sheet when the list is long. */
  const findInMenu = async text => {
    for (let scroll = 0; scroll < 4; scroll += 1) {
      const node = findLabel(dump(), text);
      if (node) return node;
      sh('input', 'swipe', '540', '1900', '540', '1100', '300');
      await delay(900);
    }
    return undefined;
  };
  let items = [];
  let expanded = false;
  await attempt('browser', 'menu', 'article page, tap Menu', async () => {
    await ensureBrowser();
    openInBrowser(article);
    await delay(5_000);
    await openMenu();
    const first = await capture({area: 'browser', screen: 'menu', steps: 'open a page, tap Menu'});
    expanded = Boolean(tapChrome(first.xml, {text: /^Expand menu$/}));
    let current = first.xml;
    if (expanded) {
      await delay(1_500);
      current = (await capture({area: 'browser', screen: 'menu-expanded', steps: 'Menu > Expand menu'})).xml;
      // The expanded list is longer than the screen: look further down for the rest.
      sh('input', 'swipe', '540', '1900', '540', '900', '400');
      await delay(1_200);
      const lower = await capture({area: 'browser', screen: 'menu-expanded-scrolled', steps: 'Menu > Expand menu, scroll the list'});
      current += lower.xml;
    }
    const chromeIds = /browser_(omnibox|v12|reload|back|forward|tabs|ask|site|action|address|error)/;
    for (const node of nodes(current)) {
      const text = label(node);
      if (!text || node.clickable !== 'true' || chromeIds.test(node['resource-id'] ?? '') || /^(Expand menu|Collapse menu|Close menu|Browser menu)$/.test(text)) continue;
      if (menuDeny.test(text) || items.includes(text)) continue;
      items.push(text);
    }
    items = [...items.filter(text => !menuLate.test(text)), ...items.filter(text => menuLate.test(text))];
    log(`menu items: ${items.join(' | ')}`);
    key(4);
    await delay(800);
  });
  for (const text of items.slice(0, 26)) {
    await attempt('browser', `menu-${text}`, `Menu > ${text}`, async () => {
      if (!resumedActivity().includes('BrowserActivity')) await ensureBrowser();
      // Always from the same article page, with the menu opened fresh.
      openInBrowser(article);
      await delay(4_000);
      await backToPage();
      await openMenu();
      if (expanded) { tapChrome(dump(), {text: /^Expand menu$/}); await delay(1_200); }
      const node = await findInMenu(text);
      if (!node) throw new Error(`"${text}" is not in the menu`);
      tapBox(node.box);
      await delay(2_500);
      await capture({area: 'browser', screen: `menu-${text}`, steps: `Menu > ${text}`, note: activitiesLabel()});
      // A library screen has its own menu.
      const more = findLabel(dump(), /^More options$/);
      if (more && /history|bookmark|download|reading/i.test(text)) {
        tapBox(more.box);
        await delay(1_500);
        await capture({area: 'browser', screen: `menu-${text}-more-options`, steps: `Menu > ${text} > More options`});
        key(4);
        await delay(800);
      }
      key(4);
      await delay(1_200);
      if (!resumedActivity().includes('BrowserActivity')) await ensureBrowser();
    });
  }
  await backToPage();
}

async function browserArea() {
  ctx.area = 'browser';
  // At rest.
  await attempt('browser', 'at-rest', 'open http://10.0.2.2:8765/article.html in Lemma\'s browser', async () => {
    sh('am', 'force-stop', pkg);
    openInBrowser(`${fixture}/article.html`);
    await waitForResumed('BrowserActivity', 90_000);
    await delay(7_000);
    await capture({area: 'browser', screen: 'at-rest', steps: `open ${fixture}/article.html`, settle: 1_500});
    // Scrolled: the chrome folds away.
    sh('input', 'swipe', '540', '1700', '540', '700', '300');
    await delay(1_500);
    await capture({area: 'browser', screen: 'scrolled', steps: 'swipe the article up'});
    sh('input', 'swipe', '540', '700', '540', '1700', '300');
    await delay(1_000);
  });
  // Address bar panel.
  await attempt('browser', 'address-bar-panel', 'tap the omnibox', async () => {
    await ensureBrowser();
    const tapped = tapChrome(dump(), {ids: 'browser_omnibox_pill|browser_omnibox|browser_v12_domain'});
    if (!tapped) throw new Error('no omnibox on screen');
    await delay(2_500);
    await capture({area: 'browser', screen: 'address-bar-panel-focused', steps: 'tap the omnibox: the address bar panel', note: `tapped ${tapped}`});
    try { sh('input', 'keycombination', '113', '29'); } catch { /* older input tool */ }
    key(67);
    await delay(1_500);
    await capture({area: 'browser', screen: 'address-bar-panel-empty', steps: 'tap the omnibox, clear the address'});
    sh('input', 'text', quote('lemma%sbridges'));
    await delay(2_000);
    await capture({area: 'browser', screen: 'address-bar-panel-typed', steps: 'tap the omnibox, clear it, type "lemma bridges"'});
    key(4);
    await delay(1_000);
    key(4);
    await delay(1_200);
    await backToPage();
  });
  await menuCrawl();
  // Tab switcher.
  const topLabel = (xml, wanted) => nodes(xml).filter(node => wanted.test(label(node))).sort((x, y) => x.box[1] - y.box[1])[0];
  const openSwitcher = async () => {
    if (topLabel(dump(), /^Tab switcher menu$/)) return;
    await ensureBrowser();
    await backToPage();
    if (!tapChrome(dump(), {ids: 'browser_tabs', text: /^(Tabs|\d+ tabs)$/})) throw new Error('no Tabs control');
    await delay(2_500);
  };
  await attempt('browser', 'tab-switcher', 'tap Tabs', async () => {
    await openSwitcher();
    await capture({area: 'browser', screen: 'tab-switcher', steps: 'tap Tabs'});
  });
  for (const [text, name] of [[/^Search tabs$/, 'tab-switcher-search'], [/^Private tabs$/, 'tab-switcher-private'], [/^Personal tabs$/, 'tab-switcher-personal']]) {
    await attempt('browser', name, `Tabs > ${text.source}`, async () => {
      await openSwitcher();
      const node = topLabel(dump(), text);
      if (!node) throw new Error(`no "${text.source}" control in the tab switcher`);
      tapBox(node.box);
      await delay(1_800);
      await capture({area: 'browser', screen: name, steps: `Tabs > ${label(node)}`});
      if (name === 'tab-switcher-search') { key(4); await delay(800); }
    });
  }
  // The switcher's own menu and each of its items.
  for (const item of ['', 'Select tabs', 'Tab groups', 'Recently closed', 'Show as list', 'Settings']) {
    await attempt('browser', `tab-switcher-menu${item ? `-${item}` : ''}`, `Tabs > Tab switcher menu${item ? ` > ${item}` : ''}`, async () => {
      await openSwitcher();
      const menu = topLabel(dump(), /^Tab switcher menu$/);
      if (!menu) throw new Error('no Tab switcher menu control');
      tapBox(menu.box);
      await delay(1_500);
      if (!item) { await capture({area: 'browser', screen: 'tab-switcher-menu', steps: 'Tabs > Tab switcher menu'}); key(4); await delay(800); return; }
      const node = findLabel(dump(), item);
      if (!node) throw new Error(`no "${item}" in the tab switcher menu`);
      tapBox(node.box);
      await delay(2_000);
      await capture({area: 'browser', screen: `tab-switcher-menu-${item}`, steps: `Tabs > Tab switcher menu > ${item}`, note: activitiesLabel()});
      key(4);
      await delay(1_000);
    });
  }
  // A tab's own menu ("Tab actions") if the cards have one: long-press the first card.
  await attempt('browser', 'tab-switcher-tab-actions', 'Tabs > long-press a tab', async () => {
    await openSwitcher();
    const card = nodes(dump()).find(node => /^Walk · Article/.test(label(node)));
    if (!card) throw new Error('no tab card to long-press');
    const [x1, y1, x2, y2] = card.box;
    const x = String(Math.round((x1 + x2) / 2)), y = String(Math.round((y1 + y2) / 2));
    sh('input', 'swipe', x, y, x, y, '1200');
    await delay(1_500);
    await capture({area: 'browser', screen: 'tab-switcher-tab-actions', steps: 'Tabs > long-press a tab card'});
    key(4);
    await delay(800);
  });
  // New tab page, then a private tab.
  await attempt('browser', 'new-tab-page', 'Tabs > New tab', async () => {
    await openSwitcher();
    const add = topLabel(dump(), /^New tab$/);
    if (!add) throw new Error('no New tab control in the tab switcher');
    tapBox(add.box);
    await delay(3_000);
    await capture({area: 'browser', screen: 'new-tab-page', steps: 'Tabs > New tab'});
    const options = findLabel(dump(), /^(Shortcut options|Add shortcut)$/);
    if (options) {
      tapBox(options.box);
      await delay(1_500);
      await capture({area: 'browser', screen: 'new-tab-page-shortcut', steps: `new tab page > ${label(options)}`});
      key(4);
      await delay(1_000);
    }
  });
  await attempt('browser', 'private-tab', 'Tabs > Private tabs > New tab', async () => {
    await openSwitcher();
    const chip = topLabel(dump(), /^Private tabs$/);
    if (!chip) throw new Error('no Private tabs control');
    tapBox(chip.box);
    await delay(1_800);
    await capture({area: 'browser', screen: 'private-tabs-empty-list', steps: 'Tabs > Private tabs'});
    const add = topLabel(dump(), /^New (private )?tab$/);
    if (!add) throw new Error('no New tab control in the private tab list');
    tapBox(add.box);
    await delay(3_000);
    await capture({area: 'browser', screen: 'private-tab-new', steps: 'Tabs > Private tabs > New tab'});
  });
  await backToPage(4);
  // Site information.
  await attempt('browser', 'site-information', 'open a page, tap the site chip', async () => {
    openInBrowser(`${fixture}/article.html`);
    await delay(5_000);
    const tapped = tapChrome(dump(), {ids: 'browser_site_chip|browser_v12_site_status', text: /^Site information$/});
    if (!tapped) throw new Error('no site information control');
    await delay(2_000);
    await capture({area: 'browser', screen: 'site-information', steps: 'open a page, tap Site information', note: `tapped ${tapped}`});
    const details = findLabel(dump(), /^Details$/);
    if (details) { tapBox(details.box); await delay(1_200); await capture({area: 'browser', screen: 'site-information-details', steps: 'Site information > Details'}); }
    key(4);
    await delay(1_000);
  });
  // Pages with a state of their own.
  for (const [screen, url, wait, steps] of [
    ['error-unreachable', 'http://10.0.2.2:9/', 25_000, 'open http://10.0.2.2:9/ (nothing listens)'],
    ['error-dns-failure', 'https://walk.invalid/', 25_000, 'open https://walk.invalid/ (never resolves)'],
  ]) {
    await attempt('browser', screen, steps, async () => {
      openInBrowser(url);
      const until = Date.now() + wait;
      while (Date.now() < until && !/browser_error_page/.test(dump())) await delay(2_000);
      await capture({area: 'browser', screen, steps});
      const details = findLabel(dump(), /^Details$/);
      if (details) { tapBox(details.box); await delay(1_200); await capture({area: 'browser', screen: `${screen}-details`, steps: `${steps}, tap Details`}); }
    });
  }
  await attempt('browser', 'slow-load', 'open http://10.0.2.2:8765/slow?ms=8000, look after 2 s', async () => {
    openInBrowser(`${fixture}/slow?ms=8000`);
    await delay(2_500);
    await capture({area: 'browser', screen: 'slow-load', steps: 'open /slow?ms=8000, look after 2.5 s (the page is still loading)', settle: 100, tries: 1});
    await delay(8_000);
    await capture({area: 'browser', screen: 'slow-load-done', steps: 'the same page after it arrived'});
  });
  await attempt('browser', 'download-prompt', 'open http://10.0.2.2:8765/download?mb=2', async () => {
    openInBrowser(`${fixture}/download?mb=2`);
    let xml = '';
    for (let tries = 0; tries < 10; tries += 1) { await delay(1_500); xml = dump(); if (/Download file\?/.test(xml)) break; }
    await capture({area: 'browser', screen: 'download-prompt', steps: 'open /download?mb=2', note: /Download file\?/.test(xml) ? '' : 'no "Download file?" prompt in the dump'});
    const save = findLabel(dump(), 'Save');
    if (save) { tapBox(save.box); await delay(3_000); await capture({area: 'browser', screen: 'download-started', steps: 'Download file? > Save'}); }
  });
  // Watch with Claude / Let Claude drive: the setup only.
  for (const [text, screen] of [['Watch with Claude', 'watch-with-claude-setup'], ['Let Claude drive', 'let-claude-drive-setup']]) {
    await attempt('browser', screen, `open a page, tap ${text} (setup only)`, async () => {
      openInBrowser(`${fixture}/article.html`);
      await delay(5_000);
      const node = findLabel(dump(), text);
      if (!node) throw new Error(`no "${text}" button on the page's session pane`);
      tapBox(node.box);
      await delay(2_500);
      await capture({area: 'browser', screen, steps: `open a page, tap ${text}; nothing is started`, note: activitiesLabel()});
      key(4);
      await delay(1_200);
      await backToPage();
    });
  }
  await attempt('browser', 'picture-in-picture', 'tap Picture in picture on a page', async () => {
    openInBrowser(`${fixture}/article.html`);
    await delay(5_000);
    await backToPage();
    const node = findLabel(dump(), 'Picture in picture');
    if (!node) throw new Error('no "Picture in picture" button');
    tapBox(node.box);
    await delay(3_500);
    // In picture-in-picture the browser's own chrome is gone and the app behind it shows.
    const small = !findLabel(dump(), /^(Menu|Tabs|Close the browser)$/);
    await capture({area: 'browser', screen: 'picture-in-picture', steps: 'tap Picture in picture on the article page',
      note: small ? 'the browser is a small picture-in-picture window over the app behind it' : 'the browser chrome is still shown: picture-in-picture may not have started'});
    if (!small) unreached('browser', 'picture-in-picture-window', 'tap Picture in picture on the article page', 'the browser stayed full screen');
    // Back to the full browser: tap the small window.
    sh('am', 'start', '-n', browserActivity);
    await delay(2_000);
  });
  // Find in page (when it is not in the menu).
  await attempt('browser', 'find-in-page', 'open a page, Menu > Find in page', async () => {
    openInBrowser(`${fixture}/article.html`);
    await delay(5_000);
    if (!tapChrome(dump(), {ids: 'browser_menu', text: /^Menu$/})) throw new Error('no Menu control');
    await delay(1_800);
    tapChrome(dump(), {text: /^Expand menu$/});
    await delay(1_200);
    const find = findLabel(dump(), /^Find in page/i);
    if (!find) throw new Error('no "Find in page" item in the menu');
    tapBox(find.box);
    await delay(1_800);
    await capture({area: 'browser', screen: 'find-in-page', steps: 'Menu > Find in page'});
    sh('input', 'text', quote('lantern'));
    await delay(1_800);
    await capture({area: 'browser', screen: 'find-in-page-typed', steps: 'Menu > Find in page, type "lantern"'});
    const options = findLabel(dump(), /^Find options$/);
    if (options) { tapBox(options.box); await delay(1_200); await capture({area: 'browser', screen: 'find-in-page-options', steps: 'Find in page > Find options'}); }
    key(4);
    await delay(800);
    key(4);
    await delay(800);
  });
}

// --- The mini browser -------------------------------------------------------------------------------------------------

async function peek(url, peekMode) {
  return nativeCall('browserPeek', {url, from: 'search', mode: peekMode}, 60_000);
}

async function miniArea() {
  ctx.area = 'mini';
  const miniMenuId = 'mini_menu|mini_more|mini_overflow|browser_menu';
  const findMiniMenu = xml => findId(nodes(xml), miniMenuId) ?? nodes(xml).find(node => /^(Menu|More options|More)$/i.test(label(node)) && node.package === pkg);
  /** A fresh mini browser in `peekMode`, with its menu opened; returns the dump of the open menu. */
  const openMini = async (peekMode, page) => {
    sh('am', 'force-stop', pkg);
    await launchMain();
    const reply = await peek(`${fixture}/${page}`, peekMode);
    await delay(8_000);
    return {reply, xml: dump()};
  };
  for (const [peekMode, screen, page] of [['float', 'floating', 'article.html'], ['dock', 'docked', 'table.html'], ['full', 'full', 'index.html']]) {
    let items = [];
    await attempt('mini', screen, `LemmaLife.browserPeek mode ${peekMode} on ${page}`, async () => {
      const {reply} = await openMini(peekMode, page);
      const shown = await capture({area: 'mini', screen: `mini-${screen}`, steps: `LemmaLife.browserPeek ${peekMode} ${fixture}/${page}`, note: reply, settle: 1_500});
      const ids = [...new Set(nodes(shown.xml).map(idOf).filter(id => /^(mini|browser)_/.test(id)))];
      log(`mini ${peekMode} ids: ${ids.join(', ')}`);
      const menu = findMiniMenu(shown.xml);
      if (!menu) { unreached('mini', `mini-${screen}-menu`, `mini browser (${peekMode}) > its menu`, `no menu control found (ids: ${ids.join(', ') || 'none'})`); return; }
      tapBox(menu.box);
      await delay(1_800);
      const opened = await capture({area: 'mini', screen: `mini-${screen}-menu`, steps: `mini browser (${peekMode}) > its menu`, note: `tapped ${idOf(menu) || label(menu)}`});
      if (peekMode !== 'full') {
        for (const node of nodes(opened.xml)) {
          const text = label(node);
          if (text && node.clickable === 'true' && node.package === pkg && !items.includes(text) && !menuDeny.test(text)) items.push(text);
        }
      }
      key(4);
      await delay(800);
      if (peekMode === 'float') {
        // Back minimises the floating window to its bubble (lemma-android #46).
        key(4);
        await delay(2_500);
        await capture({area: 'mini', screen: 'mini-bubble', steps: 'floating mini browser > Back: it becomes a bubble', settle: 1_000});
      }
    });
    log(`mini ${peekMode} menu items: ${items.join(' | ')}`);
    // Each item from a fresh mini browser: some of them move or leave the window.
    for (const text of items.slice(0, 7)) {
      await attempt('mini', `mini-${screen}-menu-${text}`, `mini browser (${peekMode}) > menu > ${text}`, async () => {
        const {xml} = await openMini(peekMode, page);
        const menu = findMiniMenu(xml);
        if (!menu) throw new Error('no menu control');
        tapBox(menu.box);
        await delay(1_500);
        let node = findLabel(dump(), text);
        if (!node) { sh('input', 'swipe', '540', '1500', '540', '900', '300'); await delay(700); node = findLabel(dump(), text); }
        if (!node) throw new Error(`"${text}" is not in the menu`);
        tapBox(node.box);
        await delay(2_000);
        await capture({area: 'mini', screen: `mini-${screen}-menu-${text}`, steps: `mini browser (${peekMode}) > menu > ${text}`, note: activitiesLabel()});
      });
    }
  }
  await attempt('mini', 'mini-from-lemma-bar', 'type a web address in the Lemma bar and go', async () => {
    sh('am', 'force-stop', pkg);
    await launchMain();
    await ensureWeb();
    await ctx.goto('/');
    await web(`__audit.clickMatch('page', '^Search or ask Lemma')`);
    await delay(1_500);
    await web(`__audit.typeFirst(${JSON.stringify(`${fixture}/article.html`)})`);
    await delay(1_200);
    await capture({area: 'mini', screen: 'lemma-bar-with-address', steps: 'Lemma bar, type the fixture article address'});
    key(66);
    await delay(8_000);
    await capture({area: 'mini', screen: 'lemma-bar-address-opened', steps: 'Lemma bar, type the fixture article address, Enter'});
  });
}

// --- Run ------------------------------------------------------------------------------------------------------------------

const emulator = ['ro.kernel.qemu', 'ro.boot.qemu'].some(prop => sh('getprop', prop) === '1');
assert(emulator, 'Select a disposable Android emulator');

for (const setting of ['window_animation_scale', 'transition_animation_scale', 'animator_duration_scale']) {
  sh('settings', 'put', 'global', setting, '0');
}
adb(['logcat', '-G', '16M']);
adb(['install', '-r', apk], {timeout: 900_000});
sh('mkdir', '-p', '/data/local/tmp/walk');
const datasets = new URL('datasets/', walkDir).pathname;
for (const name of readdirSync(datasets)) adb(['push', join(datasets, name), `/data/local/tmp/walk/${name}`], {timeout: 60_000});
log(`installed ${apk}; screen ${sh('wm', 'size')} at ${sh('wm', 'density')}`);

const wanted = name => !only || only.has(name);

async function runMode(which, endsAt) {
  mode = which;
  sh('cmd', 'uimode', 'night', which === 'night' ? 'yes' : 'no');
  log(`== ${which} (until ${new Date(endsAt).toISOString()})`);
  const modeStart = Date.now();
  const slice = fraction => Math.min(endsAt, modeStart + (endsAt - modeStart) * fraction);
  areaDeadline = slice(0.1);
  await firstRun();
  if (wanted('web')) { areaDeadline = slice(0.52); await webArea(); }
  if (wanted('native')) {
    areaDeadline = slice(0.68);
    await ensureWeb();
    await launcherMenu();
    await focusNotification();
    await phoneData();
    await shareTargets();
  }
  if (wanted('browser')) { areaDeadline = slice(0.9); await browserArea(); }
  if (wanted('mini')) { areaDeadline = endsAt; await miniArea(); }
}

try {
  const half = budgetMs / modes.length;
  for (const [index, which] of modes.entries()) await runMode(which, startedAt + half * (index + 1));
} catch (error) {
  log(`the audit stopped early: ${error.stack ?? error}`);
  unreached('audit', 'rest-of-audit', 'run', `the audit stopped early: ${String(error.message).slice(0, 200)}`);
} finally {
  try { sh('cmd', 'uimode', 'night', 'no'); } catch { /* the emulator is gone */ }
  try {
    writeFileSync(join(out, `logcat-${modes.join('-')}.txt`), adb(['logcat', '-d', '-v', 'threadtime']));
    writeFileSync(join(out, `crashes-${modes.join('-')}.txt`), adb(['logcat', '-d', '-b', 'crash']));
  } catch (error) {
    log(`logcat failed: ${String(error.message).split('\n')[0]}`);
  }
  writeIndex();
  writeMarkdown();
  writeFileSync(join(dir, `audit-log-${modes.join('-')}.txt`), `${logLines.join('\n')}\n`);
  const byMode = {};
  for (const item of captures.filter(entry => entry.file)) byMode[`${item.area}/${item.mode}`] = (byMode[`${item.area}/${item.mode}`] ?? 0) + 1;
  console.log(JSON.stringify(byMode));
  if (emulatorGone) process.exitCode = 3;
}
