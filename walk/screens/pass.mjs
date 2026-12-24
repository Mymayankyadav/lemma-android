// Phone walk screens (VP00 round 2, Owner 12 Dec 2026: "Make the walk cover every screen and menu"): the screens part
// of scripts/ci/phone-walk.mjs. For each screen of walk/screens.json in this job (its part and device) and each mode:
// open it, run its steps, check it shows what it should, capture a screenshot and a UI dump named by its id, read its
// layout findings, capture what its menus, sheets and tabs open that the catalogue does not name (crawl, discover), and
// leave it. A screen the walk cannot reach is listed with the reason and a screenshot of where the walk stopped, and the
// walk goes on. `w` is the walk's own toolkit (adb, the UI dump, the WebView over DevTools, its steps), passed in by
// phone-walk.mjs; nothing here starts a device.
import {mkdirSync, readFileSync, writeFileSync} from 'node:fs';
import {join} from 'node:path';
import {setTimeout as delay} from 'node:timers/promises';
import {actionKind, openKind, row, staticRow} from './catalogue.mjs';
import {DENY, crawlScreen, crawlTabs, pickCandidates, slug} from './crawl.mjs';
import {nativeFindings, parseDump, systemBars} from './findings.mjs';
import {flatness} from './png.mjs';
import {walkLine} from './line.mjs';

const helperSource = readFileSync(new URL('./web-helpers.js', import.meta.url), 'utf8');
/** An expression run in the app's page with the walk's helpers (window.__walk), injected when the page lacks them. */
export const withHelpers = expression =>
  `(() => { if (!(window.__walk && window.__walk.version === 1)) {\n${helperSource}\n}\nreturn (${expression}); })()`;
const q = JSON.stringify;
const short = error => String(error?.message ?? error).split('\n')[0].slice(0, 300);
/** Rows of a menu the walk never presses on its own: on top of the crawl's list, the browser's quick delete, and the
 *  setting that would open the walk's own links in Private from then on. */
export const NEVER = /last 15 minutes|quick delete|close all|close tab|delete|clear|forget|sign out|stop|open new tabs in private/i;
/** The kit opens at most 24 tabs and a link (VIEW) opens a new one: the walk closes them all after this many. */
const TABS_BEFORE_CLEANUP = 12;
const healthPermissions = ['READ_STEPS', 'READ_SLEEP', 'READ_EXERCISE', 'READ_HEALTH_DATA_HISTORY'];
/** The app's methods on the LemmaNative plugin (session, focus timer, notifications); the rest are LemmaLife's. A step
 *  may also name the plugin: "LemmaNative.notificationStatus". */
const nativeMethods = new Set(['setSession', 'clearSession', 'timerUpdate', 'timerClear', 'timerPendingActions',
  'requestNotifications', 'notificationStatus', 'openNotificationSettings']);
export const pluginOf = method => method.includes('.') ? method.split('.', 2) : [nativeMethods.has(method) ? 'LemmaNative' : 'LemmaLife', method];
/** A label as a key: lower case, without a trailing ellipsis ("Translate…" is "translate"). */
export const labelKey = text => String(text).toLowerCase().replace(/(\u2026|\.\.\.)$/, '').trim();
const tiles = ['FocusTileService', 'CaptureTileService'];

class Unreached extends Error {
  constructor(kind, message) {
    super(message);
    this.kind = kind;
  }
}

/** A local test session for the app's native screens (LemmaLife.setSession): unsigned, nothing is sent with it.
 *  From Control's UI audit (lemma-android claude/android-ui-audit). */
export function fakeSessionArgs(now = Math.floor(Date.now() / 1000)) {
  const encode = value => Buffer.from(JSON.stringify(value)).toString('base64url');
  const owner = '00000000-0000-4000-8000-0000000a0d17';
  const token = `${encode({alg: 'none', typ: 'JWT'})}.${encode({sub: owner, role: 'authenticated', aud: 'authenticated',
    iss: 'https://yemqnhnztlbyxmjxidis.supabase.co/auth/v1', session_id: 'phone-walk-session', is_anonymous: false,
    exp: now + 7200})}.walk`;
  return {url: 'https://yemqnhnztlbyxmjxidis.supabase.co', key: 'phone-walk-key', accessToken: token,
    expiresAt: (now + 7200) * 1000, ownerId: owner, device: 'phone-walk'};
}

/** A running (or paused) focus timer for LemmaLife.timerUpdate, as the focus page sends it. */
export function timerState(status, now = Date.now()) {
  return {entryId: 'phone-walk-entry', status, intention: 'Phone walk focus', context: 'Real Analysis', mode: 'pomodoro',
    entryStartedAt: now, focusedMs: 0, asOf: now, phaseEndsAt: now + 25 * 60_000, phaseMs: 25 * 60_000, cycle: 1, cycles: 4,
    focusMinutes: 25, breakMinutes: 5, version: 1};
}

/** One action of a screen, in words, for the "how reached" of screens.json. */
export function describeAction(action) {
  const kind = actionKind(action);
  const value = action[kind];
  const where = action.in && action.in !== 'auto' ? ` in the ${action.in === 'layer' ? 'open sheet or menu' : 'page'}` : '';
  const text = {
    click: () => `press the control named /${value}/${where}`,
    follow: () => `follow the ${action.nth > 1 ? `${action.nth}th ` : ''}link to /${value}/${action.from ? ` (from ${action.from.join(' or ')})` : ''}`,
    type: () => `type "${value}"`,
    press: () => `press the first ${value}`,
    show: () => `scroll /${value}/ into view`,
    scroll: () => `scroll ${value === 'down' ? 'down a screen' : `to the ${value}`}`,
    query: () => `set ?${value}`,
    reload: () => 'reload the page',
    route: () => `go to ${value.replace('{here}', 'the current route + ')}`,
    wait: () => `wait ${value} ms`,
    key: () => `press key ${value}${value === 4 ? ' (Back)' : value === 66 ? ' (Enter)' : value === 111 ? ' (Escape)' : value === 93 ? ' (Page Down)' : ''}`,
    tap: () => `tap "${value}"`,
    tapId: () => `tap the view ${value}`,
    tapNamed: () => `tap the control named "${value}"`,
    longPress: () => `press and hold "${value}"`,
    text: () => `type "${value}"`,
    address: () => value === true ? 'open the address sheet' : `open the address sheet and type "${value}"`,
    swipe: () => `swipe ${value.join(', ')}`,
    menu: () => value ? `Menu › ${value}` : 'open the Menu',
    agent: () => value === 'watch' ? 'Menu › Watch with Claude' : 'Menu › Let Claude drive',
    session: () => value === 'fake' ? 'set a local test session (LemmaNative.setSession)' : 'clear the session (LemmaNative.clearSession)',
    call: () => `${pluginOf(value).join('.')}${action.nowait ? ' (not waiting for its answer)' : ''}`,
    timer: () => value === 'clear' ? 'clear the focus timer' : `a ${value} focus timer (LemmaNative.timerUpdate)`,
    grant: () => `grant ${value} access`,
    revoke: () => `take ${value} access back`,
    tiles: () => `${value} the Lemma Quick Settings tiles`,
    shade: () => value === 'close' ? 'close the shade' : `pull down ${value === 'notifications' ? 'the notifications' : 'Quick Settings'}`,
  }[kind];
  return (text ? text() : JSON.stringify(action)) + (action.optional ? ' (if there)' : '');
}

/** How the walk reaches a screen, in words. */
export function describeHow(item) {
  const o = item.open ?? {};
  const kind = openKind(o);
  const start = {
    nav: () => `tap ${o.nav} in the navigation (else go to ${o.route})`,
    route: () => `go to ${o.route}${o.demo ? ` with ?demo=${o.demo}` : ''}`,
    view: () => `open ${o.view} in the browser with a link`,
    browser: () => `LemmaLife.browserOpen ${o.browser || '(the last tab)'}`,
    bridge: () => `${o.session === 'clear' ? 'clear the session, then ' : ''}LemmaLife.${o.bridge}${o.session === 'fake' ? ' with a local test session' : ''}`,
    peek: () => `${o.over ? `go to ${o.over}${o.follow ? ` and follow the link to /${o.follow}/` : ''}, then ` : ''}` +
      `LemmaLife.browserPeek ${o.peek} (${o.mode ?? 'float'})`,
    activity: () => `start ${o.activity}${o.action ? ` (${o.action})` : ''}`,
    share: () => `share ${o.share} (${o.as}) to ${o.to === 'ask' ? 'Ask Claude' : 'Lemma'}`,
    launcher: () => o.launcher === 'menu' ? 'press and hold Lemma Canary in the launcher\'s app list' : 'open the launcher\'s app list',
    fresh: () => `clear the app's data and launch it${o.fresh === 'sign-in' ? ', past the Welcome sheet' : ''}`,
  }[kind];
  return [start ? start() : '', ...(item.steps ?? []).map(describeAction)].filter(Boolean).join('; then ');
}

/** Labels a catalogue entry already reaches one step after `item`'s steps (so discovery does not capture it twice). */
export function coveredAfter(doc, item) {
  const prefix = JSON.stringify(item.steps ?? []);
  const covered = new Set();
  for (const other of doc.screens) {
    const steps = other.steps ?? [];
    if (other === item || steps.length !== (item.steps ?? []).length + 1) continue;
    if (JSON.stringify(steps.slice(0, -1)) !== prefix) continue;
    const last = steps.at(-1);
    const label = last.tap ?? last.tapNamed ?? last.menu;
    if (typeof label === 'string' && label) covered.add(labelKey(label));
  }
  if (item.discover === 'menu') {
    for (const other of doc.screens) {
      for (const step of other.steps ?? []) if (typeof step.menu === 'string' && step.menu) covered.add(labelKey(step.menu));
    }
  }
  return covered;
}

/** The app controls (regular expressions) other entries press right after `item`'s steps, from the same route: the
 *  crawl leaves them to those entries instead of capturing them twice. */
export function clicksAfter(doc, item) {
  const steps = item.steps ?? [];
  const prefix = JSON.stringify(steps);
  const patterns = [];
  for (const other of doc.screens) {
    if (other === item || other.unreached !== undefined || other.open?.route !== item.open?.route) continue;
    const next = (other.steps ?? [])[steps.length];
    if (next?.click === undefined || JSON.stringify((other.steps ?? []).slice(0, steps.length)) !== prefix) continue;
    try {
      const pattern = new RegExp(next.click, 'i');
      if (!patterns.some(other => other.source === pattern.source)) patterns.push(pattern);
    } catch { /* checked by catalogueProblems */ }
  }
  return patterns;
}

const nodeLabel = node => (node.text || node['content-desc'] || '').trim();

/** A control's key, its label and box: what was on screen before a menu or sheet opened over it. */
export const controlKey = node => `${nodeLabel(node)}|${node.box.join(',')}`;

/**
 * The node of a menu or sheet that opened over the screen named `wanted` (exactly, else at its start), from a dump's
 * nodes: not one of the controls on screen before it opened (`before`, keys from controlKey), so a control under the
 * menu (the toolbar's "Site information") is never the row; an exact name first, a row's text before a button's
 * description, then the smallest.
 */
export function freshRow(list, wanted, before = new Set()) {
  const lower = wanted.toLowerCase();
  const area = node => (node.box[2] - node.box[0]) * (node.box[3] - node.box[1]);
  const rank = node => (nodeLabel(node) === wanted ? 0 : 2) + ((node.text || '').trim() ? 0 : 1);
  return list.filter(node => !before.has(controlKey(node)) && nodeLabel(node).toLowerCase().startsWith(lower))
    .sort((a, b) => rank(a) - rank(b) || area(a) - area(b))[0];
}

/** The labelled, clickable controls of a UI dump outside any page (WebView or Gecko contents), with their boxes. */
export function controlsOf(xml) {
  return parseDump(xml).filter(node => !node.web && node.clickable === 'true' && node.enabled !== 'false')
    .map(node => ({label: (node.text || node['content-desc'] || '').trim(), box: node.box, id: node['resource-id'] ?? ''}))
    .filter(item => item.label);
}

/** Whether a screen's steps go into private browsing (the walk goes back to Personal tabs after it). */
export const touchesPrivate = item => (item.steps ?? []).some(step => /private/i.test(String(step.menu ?? step.tapId ?? step.tap ?? '')));

/** The entries in the order the walk opens them: those that clear the app's data last, so the app is set up once. */
export const walkOrder = entries => [...entries.filter(entry => openKind(entry.open) !== 'fresh'),
  ...entries.filter(entry => openKind(entry.open) === 'fresh')];

/**
 * Run the screens of one mode. `entries` are this job's catalogue entries (walk/screens/catalogue.mjs select()),
 * `doc` the whole catalogue; `onRow(rows)` runs after each screen (the walk writes its screens.json as it goes).
 * Returns the rows for screens.json (the entries', then the discovered screens'). `w.app` is the state the modes share:
 * {cleared, pid, views} (the app's data was cleared, the app's process id when it was set up, links opened in the
 * browser since its tabs were last closed).
 */
export async function runScreens(w, {doc, entries, device, mode, out, onRow = () => {}}) {
  const rows = [];
  const state = {demo: '1', seen: new Set(), bars: {}, dpi: 0, reloaded: false};
  const app = w.app;
  const knownRoutes = new Set(doc.screens.flatMap(entry => [entry.open?.route, entry.covers].filter(Boolean)));
  const web = (expression, timeout = 10_000) => w.evaluate(withHelpers(expression), timeout);
  const dims = xml => {
    const root = parseDump(xml).find(node => node.box[2] > 0);
    return root ? {width: root.box[2], height: root.box[3], dpi: state.dpi} : {dpi: state.dpi};
  };
  try {
    state.bars = systemBars(w.sh('dumpsys', 'window'));
  } catch { /* read again below when needed */ }
  state.dpi = w.screen().dpi;

  // --- capture -------------------------------------------------------------------------------------------------
  const screencap = () => w.adb(['exec-out', 'screencap', '-p'], {binary: true});
  const flat = png => {
    try { return flatness(png); } catch { return undefined; }
  };
  const mainInFront = () => w.resumedActivity().includes('lemma.MainActivity');

  /** Screenshot and UI dump of what is on screen now, with its layout findings. */
  async function capture(name, item) {
    const dir = join(out, 'screens', mode);
    mkdirSync(dir, {recursive: true});
    let png = screencap();
    let flatShot = flat(png);
    // A first shot can land in a window transition, or on a WebView that has not painted: nudge it and shoot again.
    for (let attempt = 0; flatShot?.blank && !item.secure && attempt < 2; attempt += 1) {
      if (item.area === 'web' && mainInFront()) await web('__walk.nudge()').catch(() => undefined);
      await delay(attempt ? 3_000 : 1_500);
      png = screencap();
      flatShot = flat(png);
    }
    const xml = w.dump();
    writeFileSync(join(dir, `${name}.png`), png);
    if (xml) writeFileSync(join(dir, `${name}.xml`), xml);
    let findings = [];
    if (item.area === 'web' && mainInFront()) {
      findings = await web('__walk.measure()', 20_000).catch(error => [{rule: 'not-measured', count: 1, examples: [short(error)]}]);
      findings.push(...nativeFindings(xml, {blank: item.secure ? undefined : flatShot}).filter(finding => finding.rule === 'blank'));
    } else {
      findings = nativeFindings(xml, {screen: dims(xml), bars: state.bars, blank: item.secure ? undefined : flatShot, pkg: w.pkg});
    }
    return {png: `screens/${mode}/${name}.png`, xml: xml ? `screens/${mode}/${name}.xml` : null,
      shot: item.secure ? 'secure' : flatShot?.blank ? 'blank' : flatShot ? 'ok' : 'unread', findings};
  }

  // --- the app's page ----------------------------------------------------------------------------------------------
  async function webReady(timeout = 60_000) {
    const until = Date.now() + timeout;
    let last = '';
    while (Date.now() < until) {
      try {
        if (await web('__walk.ready()', 5_000)) return;
      } catch (error) {
        last = short(error);
      }
      await delay(1_000);
    }
    throw new Error(`the app's page did not render${last ? ` (${last})` : ''}`);
  }

  /** Close whatever sheet, menu or dialog is open over the page: Escape, then its own Close, then a reload. */
  async function closeLayers() {
    for (let attempt = 0; attempt < 4; attempt += 1) {
      const open = await web('__walk.layers()').catch(() => 0);
      if (!open) return '';
      if (attempt < 2) w.key(111);
      else await web('__walk.closeTop()').catch(() => null);
      await delay(900);
    }
    if (!(await web('__walk.layers()').catch(() => 0))) return '';
    await w.evaluate('setTimeout(() => location.reload(), 50); true');
    await delay(2_500);
    await w.waitForApp(120_000);
    return 'reloaded the page to close a layer that stayed open';
  }

  /** Let a route settle: the page loaded and nothing on it still loading (at most 8 s). */
  async function settleWeb(minimum = 1_500) {
    await delay(minimum);
    for (let i = 0; i < 8; i += 1) {
      const now = await web('__walk.state()').catch(() => undefined);
      if (now && !now.loading) return now;
      await delay(1_000);
    }
    return web('__walk.state()').catch(() => undefined);
  }

  /** Load the example workspace's other profile (?demo=0 signs out of it, first-use is its first-run sample). */
  async function setDemo(value, route) {
    await w.evaluate(`setTimeout(() => { location.href = ${q(`https://localhost/lemma/?demo=${value}#${route}`)}; }, 50); true`);
    await delay(3_000);
    await w.waitForApp(120_000);
    await delay(2_500);
    const stored = await w.evaluate("sessionStorage.getItem('lemma.demo')").catch(() => undefined);
    state.demo = stored === null ? '0' : stored ?? state.demo;
    if (value === '0' ? stored !== null : stored !== value) {
      throw new Unreached('needs', `the app's web build does not take ?demo=${value} (the example stays "${stored}"); ` +
        (value === 'first-use' ? 'core keeps the first-use example to dev and test builds (VITE_ALLOW_FLAG_OVERRIDES)' : 'see the screenshot'));
    }
    return `loaded the example workspace with ?demo=${value}`;
  }

  async function openWeb(o) {
    const notes = [];
    if (!mainInFront()) notes.push(await w.ensureMain());
    await webReady();
    notes.push(await closeLayers());
    const wanted = o.demo ?? '1';
    if (wanted !== state.demo) {
      notes.push(await setDemo(wanted, o.route));
      if (o.nav === undefined) return notes.filter(Boolean).join('; ');
    }
    const here = await web('__walk.state().route').catch(() => '');
    const look = o.nav ? await w.appLook().catch(() => undefined) : undefined;
    if (o.nav && look?.items.some(item => item.label === o.nav) && ['bar', 'rail'].includes(look.nav)) {
      notes.push(await w.tapNav(o.nav));
    } else if (here === o.route && !o.route.includes('?')) {
      await web("__walk.scroll('top')").catch(() => undefined);
      notes.push(`already at ${o.route}`);
    } else {
      // A route's query can open a sheet (/?quick=1) that closeLayers just closed: leave the route and come back.
      if (here === o.route) await w.goRoute(o.route.split('?')[0]);
      await w.goRoute(o.route);
      notes.push(`${o.nav ? `no ${o.nav} in the navigation, so ` : ''}went to ${o.route}`);
    }
    await settleWeb();
    return notes.filter(Boolean).join('; ');
  }

  // --- the browser -------------------------------------------------------------------------------------------------
  /** Close every tab (the tab switcher's menu › Close all tabs), so a link can open its page in a new one. */
  async function closeAllTabs() {
    const tabsButton = w.findId(w.nodes(w.dump()), 'browser_tabs');
    if (!tabsButton) return 'no tabs button to close the tabs with';
    w.tapBox(tabsButton.box);
    await delay(1_800);
    const overflow = w.findId(w.nodes(w.dump()), 'tab_switcher_overflow');
    if (!overflow) {
      w.key(4);
      return 'the tab switcher has no menu';
    }
    w.tapBox(overflow.box);
    await delay(1_200);
    const close = w.findLabel(w.dump(), 'Close all tabs');
    if (!close) {
      w.key(4);
      w.key(4);
      return 'no "Close all tabs" in the tab switcher\'s menu';
    }
    w.tapBox(close.box);
    await delay(1_500);
    w.key(4);
    await delay(1_000);
    app.views = 0;
    return 'closed all tabs';
  }

  /** Back to Personal tabs (a link does not open while private tabs are shown). */
  async function leavePrivate() {
    const tabsButton = w.findId(w.nodes(w.dump()), 'browser_tabs');
    if (!tabsButton) return '';
    w.tapBox(tabsButton.box);
    await delay(1_500);
    const personal = w.findId(w.nodes(w.dump()), 'tab_switcher_personal');
    if (personal) {
      w.tapBox(personal.box);
      await delay(1_200);
    }
    w.key(4);
    await delay(1_200);
    return personal ? 'back to Personal tabs' : '';
  }

  /**
   * Open a page in the browser with a link, in a fresh browser window (the browser's task cleared: no menu, sheet,
   * panel or companion left from the screen before; its tabs stay). A link opens nothing while private tabs are shown
   * or once 24 tabs are open, so the walk closes the tabs now and then, and once more when the page does not show.
   */
  async function openView(url, item) {
    const notes = [];
    if (app.views >= TABS_BEFORE_CLEANUP && w.resumedActivity().includes('BrowserActivity')) notes.push(await closeAllTabs());
    w.openInBrowser(url, {clear: true});
    app.views += 1;
    await w.waitForResumed('BrowserActivity', 30_000);
    await delay(2_500);
    notes.push(`opened ${url} with a link`);
    if (item.ready) {
      let ready = await w.until({ui: uiOnly(w.fill(item.ready)), timeout: item.timeout ?? 20_000});
      if (!ready.pass) {
        notes.push(`it did not show (${ready.problems.join('; ')})`, await leavePrivate(), await closeAllTabs());
        w.openInBrowser(url, {clear: true});
        app.views += 1;
        await w.waitForResumed('BrowserActivity', 30_000);
        await delay(3_000);
        notes.push('opened it again');
        ready = await w.until({ui: uiOnly(w.fill(item.ready)), timeout: item.timeout ?? 20_000});
      }
      if (!ready.pass) {
        // Still not there: the browser may keep 24 tabs it could not close. Clear the app's data (its tabs too), set
        // the app up again and open the page once more, so one stuck browser does not cost every later screen.
        w.sh('pm', 'clear', w.pkg);
        app.cleared = true;
        notes.push(`it still did not show; cleared the app's data: ${await restoreApp()}`);
        w.openInBrowser(url, {clear: true});
        app.views = 1;
        await w.waitForResumed('BrowserActivity', 60_000);
        await delay(3_000);
      }
    }
    return notes.filter(Boolean).join('; ');
  }

  const findRow = (xml, wanted, before) => freshRow(w.nodes(xml), wanted, before);

  /** Open the browser's Menu and, if a row is named, the row (expanding and scrolling the Menu to find it). */
  async function openMenu(rowLabel) {
    const startXml = w.dump();
    const all = w.nodes(startXml);
    const before = new Set(all.map(controlKey));
    const button = w.findId(all, 'browser_menu') ?? all.find(node => /(^|\W)Menu(\W|$)/.test(w.label(node)) && node.clickable === 'true');
    if (!button) throw new Error('no Menu button on screen');
    w.tapBox(button.box);
    await delay(1_500);
    if (!rowLabel) return 'opened the Menu';
    const seen = new Set();
    for (let attempt = 0; attempt < 6; attempt += 1) {
      const xml = w.dump();
      const found = findRow(xml, rowLabel, before);
      if (found) {
        w.tapBox(found.box);
        await delay(2_000);
        return `Menu › ${w.label(found)}`;
      }
      for (const control of controlsOf(xml)) if (!before.has(`${control.label}|${control.box.join(',')}`)) seen.add(control.label);
      const expand = attempt === 0 ? findRow(xml, 'Expand menu', before) : undefined;
      if (expand) {
        w.tapBox(expand.box);
      } else {
        const {width, height} = dims(xml);
        w.sh('input', 'swipe', String(Math.round(width / 2)), String(Math.round(height * 0.8)), String(Math.round(width / 2)),
          String(Math.round(height * 0.45)), '400');
      }
      await delay(1_200);
    }
    throw new Error(`no "${rowLabel}" in the Menu; its rows: ${[...seen].slice(0, 40).join(', ')}`);
  }

  /** Every row of the Menu (expanded and scrolled through), for discovery: what the Menu brought on screen, not the
   *  toolbar under it. */
  async function menuRows() {
    const under = new Set(controlsOf(w.dump()).map(control => `${control.label}|${control.box.join(',')}`));
    await openMenu('');
    const rows = new Map();
    for (let attempt = 0; attempt < 6; attempt += 1) {
      const xml = w.dump();
      const before = rows.size;
      for (const control of controlsOf(xml)) {
        if (!rows.has(control.label) && !under.has(`${control.label}|${control.box.join(',')}`)) rows.set(control.label, control);
      }
      const expand = attempt === 0 ? w.findLabel(xml, 'Expand menu') : undefined;
      if (expand) w.tapBox(expand.box);
      else if (attempt > 1 && rows.size === before) break;
      else {
        const {width, height} = dims(xml);
        w.sh('input', 'swipe', String(Math.round(width / 2)), String(Math.round(height * 0.8)), String(Math.round(width / 2)),
          String(Math.round(height * 0.45)), '400');
      }
      await delay(1_200);
    }
    return [...rows.keys()];
  }

  // --- the app's native side ---------------------------------------------------------------------------------------
  /** Call one of the app's native methods from its page (pluginOf names the plugin); the page may go to the
   *  background while a native screen opens, so the answer is kept in the page and polled. */
  async function nativeCall(name, args = {}, wait = 15_000) {
    if (!mainInFront()) {
      await w.ensureMain();
      await w.waitForApp(60_000);
    }
    const [plugin, method] = pluginOf(name);
    const slot = `__walk_${method}`;
    await w.evaluate(`window.${slot} = undefined; window.Capacitor.nativePromise(${q(plugin)}, ${q(method)}, ${q(args)})
      .then(reply => { window.${slot} = 'ok ' + JSON.stringify(reply ?? null); })
      .catch(error => { window.${slot} = 'error: ' + error.message; }); true`);
    const until = Date.now() + wait;
    while (Date.now() < until) {
      await delay(700);
      try {
        const value = await w.evaluate(`window.${slot}`, 4_000);
        if (value) return `${plugin}.${method}: ${value}`;
      } catch { /* the page is in the background */ }
    }
    return `${plugin}.${method}: no answer in ${wait / 1000} s${mainInFront() ? '' : ' (another screen is in front)'}`;
  }

  /** Set the app up again as the mode started it: after a screen cleared its data (reinstalled with its permissions
   *  granted, as at the start), or after its process died (a permission taken back ends it). */
  async function restoreApp() {
    const why = app.cleared ? 'its data was cleared' : 'its process ended';
    const note = await w.restoreApp();
    state.demo = '1';
    return `set the app up again because ${why} (${note})`;
  }

  async function openNative(o, item) {
    const kind = openKind(o);
    if (kind === 'fresh') {
      w.sh('pm', 'clear', w.pkg);
      app.cleared = true;
      w.sh('am', 'start', '-n', w.mainActivity);
      await w.waitForResumed('lemma.MainActivity', 300_000);
      if (o.fresh === 'welcome') {
        const shown = await w.until({ui: {any: ['Welcome']}, timeout: 90_000, every: 3_000});
        if (!shown.pass) throw new Error(`no Welcome sheet after clearing the app's data: ${w.uiSummary(shown.xml)}`);
        return 'cleared the app\'s data and launched it';
      }
      await w.waitForApp(180_000);
      await delay(3_000);
      await w.passWelcome({notes: []});
      return 'cleared the app\'s data, launched it and continued past the Welcome sheet';
    }
    if (kind === 'launcher') {
      w.key(3);
      await delay(1_500);
      const {width, height} = dims(w.dump());
      w.sh('input', 'swipe', String(Math.round(width / 2)), String(Math.round(height * 0.85)), String(Math.round(width / 2)),
        String(Math.round(height * 0.2)), '600');
      await delay(2_000);
      if (o.launcher === 'drawer') return 'opened the launcher\'s app list';
      const icon = w.findLabel(w.dump(), 'Lemma Canary');
      if (!icon) throw new Error('no Lemma Canary in the launcher\'s app list');
      const [x, y] = [(icon.box[0] + icon.box[2]) / 2, (icon.box[1] + icon.box[3]) / 2].map(value => String(Math.round(value)));
      w.sh('input', 'swipe', x, y, x, y, '1500');
      await delay(2_000);
      return 'pressed and held Lemma Canary in the app list';
    }
    if (kind === 'share') {
      if (!mainInFront()) await w.ensureMain();
      const note = await w.share({payload: o.share, as: o.as, target: o.to});
      await w.waitForResumed(o.to === 'ask' ? 'AskClaudeShareActivity' : 'lemma.MainActivity', 20_000).catch(() => undefined);
      await delay(3_000);
      return note;
    }
    if (kind === 'activity') {
      w.sh('am', 'start', ...(o.action ? ['-a', o.action] : []), ...(o.data ? ['-d', w.quote(o.data)] : []), '-n', `${w.pkg}/${o.activity}`);
      await w.waitForResumed(o.resumed ?? o.activity.split('.').pop(), 30_000);
      return `started ${o.activity}`;
    }
    if (kind === 'bridge') {
      const notes = [];
      if (o.session === 'fake') notes.push(await nativeCall('setSession', fakeSessionArgs()));
      if (o.session === 'clear') notes.push(await nativeCall('clearSession'));
      notes.push(await nativeCall(o.bridge, o.options ?? {}, 8_000));
      if (o.resumed) {
        try {
          await w.waitForResumed(o.resumed, 15_000);
        } catch (error) {
          if (!o.activity) throw error;
          w.sh('am', 'start', '-n', `${w.pkg}/${o.activity}`);
          await w.waitForResumed(o.resumed, 15_000);
          notes.push(`it did not open, so the walk started ${o.activity}`);
        }
      }
      await delay(2_000);
      return notes.join('; ');
    }
    if (kind === 'peek') {
      const notes = [];
      if (o.over) {
        notes.push(await openWeb({route: o.over}));
        if (o.follow) {
          const path = await web(`__walk.follow(${q(o.follow)})`);
          if (!path) throw new Error(`no link to /${o.follow}/ on ${o.over}`);
          notes.push(`followed ${path}`);
          await settleWeb(2_500);
        }
      } else if (!mainInFront()) {
        notes.push(await w.ensureMain());
      }
      notes.push(`browserPeek ${o.mode ?? 'float'} ${o.peek}: ${await w.peek(o.peek, o.mode ?? 'float')}`);
      return notes.join('; ');
    }
    if (kind === 'browser') return w.openBrowserFromApp(o.browser);
    if (kind === 'view') return openView(o.view, item);
    if (kind === 'nav' || kind === 'route') return openWeb(o);
    throw new Error(`cannot open ${JSON.stringify(o)}`);
  }

  // --- steps -------------------------------------------------------------------------------------------------------
  async function performOne(action, item) {
    const kind = actionKind(action);
    const value = action[kind];
    switch (kind) {
      case 'click': {
        const scope = action.in ?? 'auto';
        const result = await web(`__walk.clickMatch(${q(scope)}, ${q(value)})`);
        if (!result) {
          const names = await web(`__walk.names(${q(scope === 'page' ? 'page' : 'auto')})`).catch(() => []);
          throw new Error(`no control named /${value}/${scope === 'layer' ? ' in an open sheet or menu' : ''}; ` +
            `the screen offers: ${names.slice(0, 30).join(', ') || 'nothing'}`);
        }
        await delay(1_500);
        return `pressed "${result.replace(/^\w+:/, '')}"`;
      }
      case 'follow': {
        for (const from of action.from ?? [null]) {
          if (from) {
            await w.goRoute(from);
            await settleWeb();
          }
          const path = await web(`__walk.follow(${q(value)}, ${action.nth ?? 1})`);
          if (path) {
            await settleWeb(2_500);
            return `followed the link to ${path}${from ? ` on ${from}` : ''}`;
          }
        }
        const links = await web('__walk.links()').catch(() => []);
        throw new Error(`no link to /${value}/${action.nth > 1 ? ` (the ${action.nth}th)` : ''}; the links: ${links.slice(0, 30).join(', ') || 'none'}`);
      }
      case 'type': {
        const field = await web(`__walk.typeFirst(${q(value)})`);
        if (!field) throw new Error('no text field to type in');
        await delay(1_200);
        return `typed "${value}" into ${field}`;
      }
      case 'press': {
        const result = await web(`__walk.press(${q(value)})`);
        if (!result) throw new Error(`nothing matches ${value}`);
        await delay(1_500);
        return `pressed ${result.replace(/^\w+:/, '')}`;
      }
      case 'show': {
        const shown = await web(`__walk.show(${q(value)})`);
        if (!shown) throw new Error(`nothing on the screen reads /${value}/`);
        await delay(1_000);
        return `scrolled ${shown} into view`;
      }
      case 'scroll': {
        const note = await web(`__walk.scroll(${q(value)})`);
        await delay(800);
        return `scrolled ${note}`;
      }
      case 'query': {
        const route = await web(`__walk.query(${q(value)})`);
        await settleWeb(2_500);
        return `went to ${route}`;
      }
      case 'reload': {
        await w.evaluate('setTimeout(() => location.reload(), 20); true');
        await delay(300);
        state.reloaded = true;
        return 'reloaded the page';
      }
      case 'route': {
        const here = await web('__walk.route()').catch(() => '/');
        const route = value.replace('{here}', here === '/' ? '' : here);
        if (!mainInFront()) await w.ensureMain();
        await w.goRoute(route);
        await settleWeb();
        return `went to ${route}`;
      }
      case 'menu':
        return openMenu(value);
      case 'agent': {
        const name = value === 'watch' ? 'Watch with Claude' : 'Let Claude drive';
        try {
          return await openMenu(name);
        } catch (error) {
          // Before A32 the Menu has no such row and the session pane's own buttons open the setup.
          w.key(4);
          await delay(1_000);
          const button = w.nodes(w.dump()).find(node => w.label(node) === name && node.clickable === 'true');
          if (!button) throw new Error(`${short(error)}; and no "${name}" button in the session pane`);
          w.tapBox(button.box);
          await delay(2_000);
          return `no "${name}" row in the Menu, so the session pane's button`;
        }
      }
      case 'session':
        return value === 'fake' ? nativeCall('setSession', fakeSessionArgs()) : nativeCall('clearSession');
      case 'call':
        return nativeCall(value, action.args ?? {}, action.nowait ? 3_000 : 15_000);
      case 'timer':
        return value === 'clear' ? nativeCall('timerClear') : nativeCall('timerUpdate', {state: timerState(value)});
      case 'grant':
      case 'revoke': {
        const allow = kind === 'grant';
        const permissions = value === 'health' ? healthPermissions.map(name => `android.permission.health.${name}`)
          : value === 'notifications' ? ['android.permission.POST_NOTIFICATIONS'] : [];
        const notes = [];
        if (value === 'usage') {
          w.sh('appops', 'set', w.pkg, 'GET_USAGE_STATS', allow ? 'allow' : 'default');
          notes.push(`usage access ${allow ? 'allowed' : 'back to default'}`);
        }
        for (const permission of permissions) {
          try {
            w.sh('pm', allow ? 'grant' : 'revoke', w.pkg, permission);
            notes.push(`${allow ? 'granted' : 'revoked'} ${permission.split('.').pop()}`);
          } catch (error) {
            notes.push(`${permission.split('.').pop()}: ${short(error)}`);
          }
        }
        await delay(1_000);
        return notes.join(', ');
      }
      case 'tiles': {
        const notes = tiles.map(tile => {
          try {
            return `${tile}: ${w.sh('cmd', 'statusbar', value === 'add' ? 'add-tile' : 'remove-tile',
              `${w.pkg}/io.github.mymayankyadav.lemma.${tile}`).slice(0, 60) || (value === 'add' ? 'added' : 'removed')}`;
          } catch (error) {
            return `${tile}: ${short(error)}`;
          }
        });
        await delay(800);
        return notes.join('; ');
      }
      case 'shade': {
        w.sh('cmd', 'statusbar', value === 'notifications' ? 'expand-notifications' : value === 'quick-settings' ? 'expand-settings' : 'collapse');
        await delay(2_000);
        return describeAction(action);
      }
      default:
        // tap, tapId, tapNamed, longPress, text, address, swipe, key and wait: the walk's own steps.
        return w.act(action);
    }
  }

  async function perform(action, item) {
    try {
      return await performOne(action, item);
    } catch (error) {
      if (action.optional) return `${describeAction(action)}: not there (${short(error)})`;
      throw error;
    }
  }

  const uiOnly = ui => {
    const {web: _web, ...rest} = ui ?? {};
    return rest;
  };

  /** What the screen should show (expect): the UI dump's text and ids, and for the app's page its layer, route and text. */
  async function check(item) {
    const problems = [];
    const expect = item.expect ?? {};
    const ui = uiOnly(expect);
    if (Object.keys(ui).length) problems.push(...(await w.until({ui: w.fill(ui), timeout: item.timeout ?? 15_000})).problems);
    if (expect.web) {
      const now = await web('__walk.state()').catch(error => ({error: short(error)}));
      if (now.error) problems.push(`the app's page could not be read: ${now.error}`);
      else {
        if (expect.web.layer === true && !now.layer) problems.push('no sheet, menu or dialog opened');
        if (expect.web.layer === false && now.layer) problems.push(`a ${now.layer} is open`);
        if (expect.web.route && !new RegExp(expect.web.route).test(now.route)) problems.push(`the route is ${now.route}, not /${expect.web.route}/`);
        if (expect.web.text && !(await w.evaluate(`new RegExp(${q(expect.web.text)}, 'i').test(document.body.innerText)`))) {
          problems.push(`no /${expect.web.text}/ on the screen`);
        }
      }
    }
    return problems;
  }

  /**
   * Leave a screen: close what it opened outside the app's page (the shade, a share, the mini browser, a system sheet
   * or another app), so the next screen starts from the app or the browser. A browser screen leaves private browsing.
   */
  async function leave(item) {
    const notes = [];
    if (item.area === 'web') {
      if (state.reloaded) {
        state.reloaded = false;
        await w.waitForApp(120_000).catch(() => undefined);
      }
      for (let i = 0; i < 2 && !mainInFront(); i += 1) {
        w.key(4);
        await delay(1_500);
      }
      return '';
    }
    if (openKind(item.open) === 'share') {
      await w.leaveShare({notes});
      return notes.join('; ');
    }
    w.sh('cmd', 'statusbar', 'collapse');
    const close = w.findId(w.nodes(w.dump()), 'mini_close');
    if (close) {
      w.tapBox(close.box);
      await delay(1_500);
      notes.push('closed the mini browser');
    }
    if (item.area === 'browser') {
      // A system sheet or another app over the browser (share, print, an app the page opened): Back, at most twice.
      for (let i = 0; i < 2; i += 1) {
        const front = w.resumedActivity();
        if (front.includes('BrowserActivity') || front.includes('lemma.MainActivity')) break;
        w.key(4);
        await delay(1_200);
        notes.push('pressed Back to leave a system screen');
      }
      if (touchesPrivate(item) && w.resumedActivity().includes('BrowserActivity')) {
        w.openInBrowser(`${w.fixture.origin}/index.html?walk=leave-private`, {clear: true});
        app.views += 1;
        await delay(2_500);
        notes.push(await leavePrivate());
      }
    } else if (!mainInFront() && !app.cleared) {
      for (let i = 0; i < 3 && !mainInFront(); i += 1) {
        w.key(4);
        await delay(1_200);
      }
    }
    return notes.filter(Boolean).join('; ');
  }

  /** Why a screen or a capture failed: its own kind, else the walk's stop (the emulator gone, out of time), else failed. */
  const failKind = error => error?.kind ?? (w.stopReason() || 'failed');

  // --- crawl and discovery -----------------------------------------------------------------------------------------
  const discoveredRow = (parent, name, fields) => row({id: name, name: `${parent.name}: ${fields.how}`, area: parent.area},
    device, mode, {discovered: parent.id, ...fields});

  /** The page's menus, sheets, pickers and tabs that walk/screens.json does not name (crawl.mjs). */
  async function crawlPage(item, notes) {
    const path = (await web('__walk.state()').catch(() => undefined))?.route;
    if (!path) return;
    const screen = {id: item.id, path};
    const covered = clicksAfter(doc, item);
    const ctx = {
      eval: expression => web(expression),
      shot: async ({screen: name, steps, note}) => {
        rows.push(discoveredRow(item, name, {status: 'reached', how: steps, note, ...(await capture(name, item))}));
      },
      unreached: async (name, steps, reason) => rows.push(discoveredRow(item, name, {status: 'unreached', kind: failKind(), how: steps, reason})),
      escape: async () => w.key(111),
      back: async () => w.key(4),
      wait: ms => delay(ms),
      log: text => notes.push(text),
      outOfTime: () => Boolean(w.stopReason()),
      nativeOverlay: async () => !mainInFront() || controlsOf(w.dump()).some(control => /^android:id\//.test(control.id)),
      goto: async route => {
        await closeLayers();
        await w.goRoute(route);
        await settleWeb();
      },
      known: route => knownRoutes.has(route),
      covered: label => covered.some(pattern => pattern.test(label)),
      seen: state.seen,
    };
    if (item.crawl) await crawlScreen(ctx, screen, {max: item.crawl});
    if (item.tabs) await crawlTabs(ctx, screen);
  }

  /** In a sheet or dialog the entry opens: its pickers and menus, each pressed from the sheet opened afresh. */
  async function crawlLayer(item, notes) {
    const covered = clicksAfter(doc, item);
    const controls = (await web('__walk.controls("layer")').catch(() => [])).filter(control => !covered.some(pattern => pattern.test(control.label)));
    for (const control of pickCandidates(controls, state.seen, {max: item.crawl})) {
      if (w.stopReason()) return;
      const name = `${item.id}--${slug(control.label)}`;
      const how = `${describeHow(item)}; then press "${control.label}" in it`;
      try {
        await openNative(w.fill(item.open), item);
        for (const action of w.fill(item.steps ?? [])) await perform(action, item);
        const pressed = await web(`__walk.click('layer', ${control.index}, ${q(control.label)})`);
        if (!pressed) throw new Error(`"${control.label}" was gone when the sheet opened again`);
        await delay(pressed === 'picker' ? 1_800 : 1_300);
        rows.push(discoveredRow(item, name, {status: 'reached', how, ...(await capture(name, item))}));
      } catch (error) {
        rows.push(discoveredRow(item, name, {status: 'unreached', kind: failKind(error), how, reason: short(error)}));
      } finally {
        if (!mainInFront()) w.key(4);
        await delay(600);
      }
    }
    notes.push(`looked inside the sheet: ${controls.length} controls`);
  }

  /**
   * A native menu or list the entry opens (the browser's Menu, a long-press menu, the selection's actions, a settings
   * page): each of its rows that the catalogue does not name, opened from the screen afresh and captured. The Menu is
   * read whole (expanded and scrolled); the others are the labelled controls its last step brought on screen.
   */
  async function discover(item, before, notes) {
    const covered = coveredAfter(doc, item);
    let labels;
    if (item.discover === 'menu') {
      w.key(4);
      await delay(1_000);
      labels = await menuRows();
      w.key(4);
      await delay(1_000);
    } else {
      const old = new Set(controlsOf(before).map(control => `${control.label}|${control.box.join(',')}`));
      labels = [...new Set(controlsOf(w.dump()).filter(control => !old.has(`${control.label}|${control.box.join(',')}`))
        .map(control => control.label))];
    }
    const todo = labels.filter(label => !covered.has(labelKey(label)) && !DENY.test(label) && !NEVER.test(label) &&
      !/^(menu|expand menu|collapse menu|more options|navigate up|back|close|done)$/i.test(label));
    notes.push(`${item.discover}: ${labels.length} rows (${labels.slice(0, 30).join(', ')}); ${todo.length} not in walk/screens.json`);
    for (const label of todo.slice(0, 14)) {
      if (w.stopReason()) return;
      const name = `${item.id}--${slug(label)}`;
      const how = `${describeHow(item)}; then tap "${label}"`;
      try {
        await leave(item);
        await openNative(w.fill(item.open), item);
        if (item.ready) await w.until({ui: uiOnly(w.fill(item.ready)), timeout: item.timeout ?? 20_000});
        if (item.discover === 'menu') {
          await openMenu(label);
        } else {
          for (const action of w.fill(item.steps ?? [])) await perform(action, item);
          const found = w.findLabel(w.dump(), label);
          if (!found) throw new Error(`no "${label}" when the screen opened again`);
          w.tapBox(found.box);
          await delay(2_000);
        }
        rows.push(discoveredRow(item, name, {status: 'reached', how, ...(await capture(name, item))}));
      } catch (error) {
        rows.push(discoveredRow(item, name, {status: 'unreached', kind: failKind(error), how, reason: short(error)}));
      }
      if (/private/i.test(label)) {
        w.openInBrowser(`${w.fixture.origin}/index.html?walk=leave-private`, {clear: true});
        app.views += 1;
        await delay(2_500);
        await leavePrivate().catch(() => '');
      }
    }
  }

  // --- one screen ----------------------------------------------------------------------------------------------------
  async function visit(item) {
    const result = row(item, device, mode, {status: 'reached', how: describeHow(item)});
    const notes = [];
    let opened = false;
    rows.push(result);
    try {
      if (openKind(item.open) !== 'fresh' && (app.cleared || w.appPid() !== app.pid)) notes.push(await restoreApp());
      notes.push(await openNative(w.fill(item.open), item));
      opened = true;
      if (item.ready) {
        const ready = await w.until({ui: uiOnly(w.fill(item.ready)), timeout: item.timeout ?? 20_000});
        if (!ready.pass) throw new Error(`before the steps: ${ready.problems.join('; ')}; ${w.uiSummary(ready.xml)}`);
      }
      const steps = w.fill(item.steps ?? []);
      let before = '';
      for (const [index, action] of steps.entries()) {
        if (item.discover && index === steps.length - 1) before = w.dump();
        notes.push(await perform(action, item));
      }
      if (item.discover && !steps.length) before = w.dump();
      await delay(item.settle ?? (item.area === 'web' ? 1_200 : 2_000));
      const problems = await check(item);
      if (problems.length) throw new Unreached('failed', `it did not show what it should: ${problems.join('; ')}`);
      if (item.area === 'web') result.route = (await web('__walk.state()').catch(() => undefined))?.route;
      Object.assign(result, await capture(item.id, item));
      try {
        if (item.area === 'web' && item.crawl && item.expect?.web?.layer) await crawlLayer(item, notes);
        else if (item.area === 'web' && (item.crawl || item.tabs)) await crawlPage(item, notes);
        if (item.discover) await discover(item, before, notes);
      } catch (error) {
        notes.push(`crawl: ${short(error)}`);
      }
      // Stopped while looking inside (the emulator gone, the job out of time): another attempt (WALK_DONE) walks the
      // screen again for what it did not look at.
      if ((item.crawl || item.tabs || item.discover) && w.stopReason()) result.explored = false;
    } catch (error) {
      Object.assign(result, {status: 'unreached', kind: failKind(error), reason: short(error)});
      try {
        Object.assign(result, await capture(item.id, item), {shows: 'where the walk stopped'});
      } catch (shotError) {
        notes.push(`no screenshot: ${short(shotError)}`);
      }
    } finally {
      for (const action of opened ? w.fill(item.after ?? []) : []) {
        try {
          notes.push(`after: ${await perform(action, item)}`);
        } catch (error) {
          notes.push(`after: ${describeAction(action)}: ${short(error)}`);
        }
      }
      try {
        notes.push(await leave(item));
      } catch (error) {
        notes.push(`leaving: ${short(error)}`);
      }
      result.notes = notes.filter(Boolean).join('; ').slice(0, 3_000);
    }
    return result;
  }

  for (const item of walkOrder(entries.filter(entry => !entry.line))) {
    if (item.unreached !== undefined) {
      rows.push(staticRow(item, device, mode));
      continue;
    }
    const stop = w.stopReason();
    if (stop) {
      rows.push(row(item, device, mode, {status: 'unreached', kind: stop, how: describeHow(item),
        reason: stop === 'device' ? 'the emulator was gone before this screen (see emulator.log and host.txt)'
          : 'the job ran out of time (WALK_DEADLINE) before this screen; a run with a filter or one mode reaches it'}));
      continue;
    }
    console.log(`== screen ${device} ${mode} ${item.id}`);
    const started = Date.now();
    const result = await visit(item);
    result.seconds = Math.round((Date.now() - started) / 1000);
    console.log(`   ${result.status}${result.reason ? `: ${result.reason}` : ''} (${result.seconds} s)`);
    onRow(rows);
  }
  // Keep the two-switch capture pass separate from the ordinary walk.
  await walkLine(w, entries.filter(item => item.line), {device, mode, out}, (item, result) => {
    rows.push(row(item, device, mode, {screen: item.line.screen, ...result}));
    onRow(rows);
  });
  return rows;
}
