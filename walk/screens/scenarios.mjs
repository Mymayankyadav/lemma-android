// Phone walk scenarios (Owner, 13 Dec 2026: "You have design a simulation to see if the workflow actually works and not
// full of bugs"; lemma-control specs A34 and B45): the scenarios part of scripts/ci/phone-walk.mjs. Where the screens
// part captures every screen once, a scenario runs a user flow from start to finish in the real app on the fixture
// site: each step does what the Owner does, asserts what is on screen (UI dump text and ids, the screenshot, the
// intents the app starts) and records a named check with the expected and the actual result, a screenshot and a UI dump.
// A step that breaks fails its check and the scenario goes on with the steps that do not depend on it.
//
//   ask     Ask in the browser: the Companion opens in v12 (not an empty sheet), the new tab's unavailable state, Add
//           context (Selection, Element, Image, Whole page, Another tab, Drawing), a question, Send to Claude, and the
//           hand-off to Claude with the question and the page address in the link. "Could not send your question." must
//           never appear.
//   drive   Let Claude drive: from the Menu, the setup drawer, a task name, the keyboard hidden (Back, a tap outside),
//           rotation, Start on an https page (the state it reaches, named) and Stop.
//   return  Coming back to the browser from another app: the page is drawn (not one flat colour) and the tab switcher's
//           thumbnails are not blank.
//
// There is no Claude app on the emulator and the app cannot be pointed at a fake Claude without a code change in app/**,
// so the simulation stops at the transport boundary: the hand-off is the VIEW intent the app starts (read from the
// activity manager's events log), whichever app (or none) answers it. `w` is the walk's toolkit (adb, the UI dump, taps,
// steps), passed in by scripts/ci/phone-walk.mjs; nothing here starts a device on its own.
import {setTimeout as delay} from 'node:timers/promises';
import {flatness, readPng, regionFlatness} from './png.mjs';

export const scenarios = [
  {id: 'ask', name: 'Ask: Add context, Send to Claude and the hand-off'},
  {id: 'drive', name: 'Let Claude drive: the setup drawer, the keyboard, rotation, Start and Stop'},
  {id: 'return', name: 'Coming back to the browser: the page and the tab thumbnails are drawn'},
];

/** What the Owner reported on 13 Dec 2026 and the B45 note lists: text that must never be on screen in these flows. */
export const OWNER_BUGS = [
  {text: 'Could not send your question.', why: 'Send to Claude ended in an error instead of the hand-off'},
  {text: 'Could not prepare this attachment.', why: 'Add context ended in the old catch-all error'},
  {text: 'The attached chat is unavailable.', why: 'the Companion opened on a page showing the dead-end attach state'},
];

/** A scenario's ids, from a job's filter (ids or prefixes ending in *, comma separated); every scenario when empty. */
export function selectScenarios(filter = '') {
  const wanted = String(filter).split(',').map(item => item.trim()).filter(Boolean);
  const matches = id => !wanted.length || wanted.some(item => item.endsWith('*') ? id.startsWith(item.slice(0, -1)) : id === item);
  return scenarios.filter(item => matches(item.id));
}

/** What is wrong with the scenario list itself (empty when usable). */
export function scenarioProblems(list = scenarios) {
  const problems = [];
  const seen = new Set();
  for (const item of list) {
    if (!/^[a-z][a-z0-9-]*$/.test(item?.id ?? '')) problems.push(`scenarios: bad id ${item?.id}`);
    if (seen.has(item?.id)) problems.push(`scenarios: repeated id ${item.id}`);
    seen.add(item?.id);
    if (typeof item?.name !== 'string' || item.name.length < 10) problems.push(`scenarios ${item?.id}: needs a name`);
  }
  return problems;
}

// --- Pure helpers (tested without a device) --------------------------------------------------------------------------

export const labelOf = node => (node.text || node['content-desc'] || '').trim();
export const idOf = node => /:id\/(\w+)$/.exec(node['resource-id'] ?? '')?.[1] ?? '';
export const byId = (all, id) => all.filter(node => idOf(node) === id);
const area = node => (node.box[2] - node.box[0]) * (node.box[3] - node.box[1]);
const within = (inner, outer) => inner.box[0] >= outer.box[0] && inner.box[1] >= outer.box[1] &&
  inner.box[2] <= outer.box[2] && inner.box[3] <= outer.box[3];

/** The https://claude.ai/new?q= links in an activity manager log or dump, with the query decoded. The Companion's
 *  hand-off is that link (CompanionChatLink), started as a VIEW intent first for the Claude app, then for any app. */
export function claudeLinks(text) {
  const found = new Map();
  for (const match of String(text).matchAll(/https:\/\/claude\.ai\/new\?q=[^\s,\]"'<>}]*/g)) {
    let query = '';
    try { query = decodeURIComponent(match[0].slice(match[0].indexOf('q=') + 2)); } catch { query = match[0]; }
    found.set(match[0], {url: match[0], query});
  }
  return [...found.values()];
}

/** What is wrong with a hand-off link for `question` asked about the page at `pageUrl` (empty when it is right). */
export function linkProblems(link, {question, pageUrl}) {
  if (!link) return ['no VIEW intent to https://claude.ai/new?q= was started'];
  const problems = [];
  if (!link.query.includes(question)) problems.push(`the link's question is "${link.query.slice(0, 120)}", not "${question}"`);
  if (!link.query.includes(pageUrl)) problems.push(`the link does not carry the page address ${pageUrl}`);
  return problems;
}

/** Whether the soft keyboard is up, from `dumpsys input_method` and `dumpsys window` (which fields exist differs between
 *  Android releases, so every known signal counts). */
export function imeShown(inputMethod = '', windows = '') {
  const visibility = /mImeWindowVis=0x([0-9a-f]+)/i.exec(inputMethod);
  if (visibility && (parseInt(visibility[1], 16) & 2)) return true;
  if (/(mInputShown|isInputViewShown|mIsInputViewShown|mImeShown)=true/.test(inputMethod)) return true;
  // The keyboard's own window, drawn: `Window{... InputMethod}` with a visible surface.
  const block = /Window\{[^}]*InputMethod\}:?([\s\S]*?)(?=\n\s*Window #|\n\s*Window\{|$)/.exec(windows);
  return Boolean(block && /mViewVisibility=0x0/.test(block[1]) && /(isVisible|isReadyForDisplay\(\))=true/.test(block[1]));
}

/** The lines of the dumpsys output the keyboard decision came from, for a failure message. */
export function imeEvidence(inputMethod = '', windows = '') {
  const keep = line => /mImeWindowVis|mInputShown|isInputViewShown|mShowRequested|InputMethod\}/.test(line);
  return [...inputMethod.split('\n'), ...windows.split('\n')].filter(keep).map(line => line.trim()).slice(0, 6).join(' | ');
}

/** The owner-bug phrases that appear in a dump's labels. */
export function ownerBugsIn(labels) {
  return OWNER_BUGS.filter(bug => labels.some(text => text.includes(bug.text))).map(bug => bug.text);
}

/** The attachment chips on screen: the Companion's chips are buttons named "Remove <kind>". */
export function chipLabels(all) {
  return [...new Set(all.map(labelOf).filter(text => /^Remove \S/.test(text)))];
}

/** The words inside the Companion's panel (the head, the state, the status, the composer): an empty sheet has none. */
export function panelWords(all) {
  const panel = byId(all, 'companion_panel')[0];
  if (!panel) return [];
  return [...new Set(all.filter(node => node !== panel && within(node, panel)).map(labelOf).filter(Boolean))];
}

/** The Let Claude drive setup drawer, from a dump: its heading, the task field and what it holds, its buttons. */
export function driveDrawer(all) {
  const field = all.find(node => /EditText/.test(node.class ?? '') && idOf(node) !== 'companion_compose');
  const named = text => all.some(node => labelOf(node) === text && !/Menu|Layout/.test(node.class ?? 'x'));
  return {
    heading: all.some(node => labelOf(node) === 'Let Claude drive' && /TextView/.test(node.class ?? '')),
    field: field ? (field.text ?? '') : undefined,
    start: named('Start'), cancel: named('Cancel'), presets: named('Rules preset'),
  };
}

/** What the drive setup drawer must show after a keyboard or rotation step: the drawer, with the typed name in it. */
export function drawerProblems(all, typed, {buttons = true} = {}) {
  const drawer = driveDrawer(all);
  const problems = [];
  if (!drawer.heading) problems.push('the "Let Claude drive" drawer is gone');
  else if (buttons && (!drawer.start || !drawer.cancel)) problems.push('the drawer has lost its Start or Cancel button');
  if (drawer.field === undefined) problems.push('the Task field is gone');
  else if (drawer.field !== typed) problems.push(`the Task field holds "${drawer.field}", not "${typed}"`);
  return problems;
}

/** The states of the drive pane's session line seen in dumps, in the order first seen (the host's own words). */
export const DRIVE_STATES = ['Starting session…', 'Confirm the session on this phone', 'Claude is driving', 'Claude is watching',
  'You are driving', 'Session ended', 'This session is unavailable', 'Open an HTTPS page in this browser',
  'Watch and Drive need a Lemma update', 'This request is unavailable', 'Give back to Claude'];

export function driveStatesIn(labels, seen = []) {
  const next = [...seen];
  for (const state of DRIVE_STATES) if (!next.includes(state) && labels.some(text => text.includes(state))) next.push(state);
  return next;
}

/** The pixel box of a tab card's thumbnail: the top `dp` density-independent pixels of the card (the kit's 112 dp). */
export function thumbnailBox(card, density, dp = 112) {
  return [card.box[0], card.box[1], card.box[2], Math.min(card.box[3], card.box[1] + Math.round(dp * density / 160 * 1))];
}

const short = error => String(error?.message ?? error).split('\n')[0].slice(0, 300);
const sentence = list => list.filter(Boolean).join('; ');

// --- The scenarios ---------------------------------------------------------------------------------------------------

/**
 * Run the scenarios of one device and mode. `w` is the walk's toolkit; `w.step(name, action)` records a step of the report
 * and `w.shot(name, note)` a screenshot with its UI dump on the current step.
 */
export async function runScenarios(w, {device, mode, filter = ''}) {
  const results = [];
  for (const item of selectScenarios(filter)) {
    if (w.stopReason()) break;
    const failed = new Set();
    const ctx = makeContext(w, {device, mode, scenario: item.id, failed, results});
    try {
      await {ask: askScenario, drive: driveScenario, return: returnScenario}[item.id](ctx);
    } catch (error) {
      results.push({scenario: item.id, step: 'scenario', pass: false, actual: `the scenario stopped: ${short(error)}`});
    } finally {
      await ctx.cleanup();
    }
  }
  return results;
}

function makeContext(w, {device, mode, scenario, failed, results}) {
  const dp = () => (w.screen().dpi || 420) / 160;
  const read = () => {
    const xml = w.dump();
    return {xml, all: xml ? w.nodes(xml) : []};
  };
  const labels = all => all.map(labelOf).filter(Boolean);
  const cleanups = [];
  const state = {lastUrl: '', imeSaves: 0};

  /** Poll the dump until `test(all, xml)` returns a truthy value; returns {ok, value, all, xml}. */
  async function waitFor(test, {timeout = 12_000, every = 900} = {}) {
    const until = Date.now() + timeout;
    let last = {all: [], xml: ''};
    do {
      last = read();
      const value = last.all.length ? test(last.all, last.xml) : undefined;
      if (value) return {ok: true, value, ...last};
      await delay(every);
    } while (Date.now() < until);
    return {ok: false, value: undefined, ...last};
  }

  /** Record one step as a named check. `run` returns {pass, actual}; `needs` are ids of steps this one depends on. */
  async function step(id, expected, run, {needs = []} = {}) {
    const name = `scenario-${mode}-${scenario}-${id}`;
    return w.step(name, async entry => {
      entry.check = `scenario-${scenario}-${id}`;
      entry.tasks = ['A34', 'B45'];
      entry.expected = expected;
      entry.actual = '';
      const blocked = needs.filter(need => failed.has(need));
      let result;
      if (blocked.length) {
        result = {pass: false, actual: `not run: ${blocked.join(', ')} did not pass`};
      } else {
        try {
          result = await run(entry);
        } catch (error) {
          result = {pass: false, actual: `the step broke: ${short(error)}`};
        }
      }
      const {all} = read();
      const bugs = ownerBugsIn(labels(all));
      if (bugs.length) result = {pass: false, actual: `${result.actual}; the Owner's bug is on screen: "${bugs.join('", "')}"`};
      try { await w.shot(name, result.actual.slice(0, 240)); } catch { /* the emulator may be gone */ }
      entry.actual = result.actual;
      results.push({scenario, step: id, pass: result.pass, actual: result.actual});
      if (!result.pass) {
        failed.add(id);
        entry.ok = false;
        entry.error = `expected: ${expected} actual: ${result.actual}`;
      }
    });
  }

  const tapNode = node => w.tapBox(node.box);
  const tapLabel = (all, text) => {
    const node = all.filter(item => labelOf(item) === text).sort((a, b) => area(a) - area(b))[0];
    if (!node) return false;
    tapNode(node);
    return true;
  };
  const tapId = (all, id) => {
    const node = byId(all, id)[0];
    if (!node) return false;
    tapNode(node);
    return true;
  };
  const type = text => w.sh('input', 'text', w.quote(text.replace(/ /g, '%s')));

  /** Whether the screenshot now is flat (one colour: a page that was not drawn). */
  const looksBlank = () => {
    const png = w.adb(['exec-out', 'screencap', '-p'], {binary: true});
    return {png, ...flatness(png)};
  };
  const flatNote = shot => `${shot.colours} colours, ${Math.round(shot.share * 100)} % ${shot.colour}`;

  async function keyboard() {
    const inputMethod = w.sh('dumpsys', 'input_method');
    const windows = w.sh('dumpsys', 'window', 'windows');
    if (state.imeSaves < 4) w.save(`scenario-${mode}-${scenario}-ime-${state.imeSaves++}.txt`, `${inputMethod}\n\n=== window ===\n${windows}`);
    return {shown: imeShown(inputMethod, windows), evidence: imeEvidence(inputMethod, windows)};
  }

  /** The fixture page `path` in the browser, in a fresh browser task (the one before's panels and menus are gone). */
  async function openPage(path, marker, {clear = true} = {}) {
    const url = `${w.fixture.origin}${path}`;
    state.lastUrl = url;
    if (w.app.views >= 12) await closeAllTabs();
    w.openInBrowser(url, {clear});
    w.app.views += 1;
    await w.waitForResumed('BrowserActivity', 45_000);
    await delay(2_000);
    const seen = await waitFor(all => labels(all).some(text => text.includes(marker)), {timeout: 30_000, every: 1_500});
    return {url, seen: seen.ok, all: seen.all};
  }

  async function closeAllTabs() {
    try {
      const {all} = read();
      if (!tapId(all, 'browser_tabs')) return;
      await delay(1_800);
      const overflow = byId(read().all, 'tab_switcher_overflow')[0];
      if (!overflow) { w.key(4); return; }
      tapNode(overflow);
      await delay(1_200);
      const close = read().all.find(node => labelOf(node) === 'Close all tabs');
      if (close) tapNode(close); else w.key(4);
      await delay(1_500);
      w.key(4);
      await delay(1_000);
      w.app.views = 0;
    } catch { /* the tabs stay; the next page opens as a new one */ }
  }

  /** Open the browser's Menu and tap `name`; throws with the rows the Menu has when there is no such row. */
  async function menuRow(name) {
    const first = read().all;
    if (!tapId(first, 'browser_menu') && !tapLabel(first, 'Menu')) throw new Error('no Menu button on screen');
    await delay(1_500);
    const seen = new Set();
    for (let attempt = 0; attempt < 6; attempt += 1) {
      const {all} = read();
      const row = all.filter(node => labelOf(node) === name).sort((a, b) => area(a) - area(b))[0];
      if (row) {
        tapNode(row);
        await delay(1_800);
        return `Menu › ${name}`;
      }
      for (const text of labels(all)) seen.add(text);
      const expand = attempt === 0 ? all.find(node => labelOf(node) === 'Expand menu') : undefined;
      if (expand) tapNode(expand);
      else {
        const {width, height} = w.screen();
        w.sh('input', 'swipe', String(Math.round(width / 2)), String(Math.round(height * 0.8)), String(Math.round(width / 2)),
          String(Math.round(height * 0.45)), '400');
      }
      await delay(1_200);
    }
    w.key(4);
    throw new Error(`no "${name}" in the Menu; it shows ${[...seen].slice(0, 30).join(', ')}`);
  }

  async function ensureCompanion() {
    let state = read();
    if (byId(state.all, 'companion_panel').length) return state;
    if (!tapId(state.all, 'browser_ask')) throw new Error('no Ask button (browser_ask) on screen');
    const opened = await waitFor(all => byId(all, 'companion_panel').length, {timeout: 12_000});
    if (!opened.ok) throw new Error(`Ask did not open the Companion; ${w.uiSummary(opened.xml)}`);
    return opened;
  }

  /** Hide the keyboard the way a person does (Back, once) when it is up. */
  async function hideKeyboard() {
    if ((await keyboard()).shown) {
      w.key(4);
      await delay(1_200);
    }
  }

  /** Add context › `kind`: opens the sheet and taps the row, scrolling the sheet when the row is below the fold. */
  async function addContext(kind) {
    await hideKeyboard();
    let state = read();
    if (!tapLabel(state.all, 'Add context')) throw new Error(`no "Add context" button in the Companion; ${w.uiSummary(state.xml)}`);
    await delay(1_500);
    for (let attempt = 0; attempt < 3; attempt += 1) {
      state = read();
      const row = state.all.filter(node => labelOf(node) === kind).sort((a, b) => area(b) - area(a))[0];
      if (row) {
        tapNode(row);
        await delay(1_500);
        return;
      }
      const {width, height} = w.screen();
      w.sh('input', 'swipe', String(Math.round(width / 2)), String(Math.round(height * 0.75)), String(Math.round(width / 2)),
        String(Math.round(height * 0.5)), '350');
      await delay(900);
    }
    const rows = labels(read().all).slice(0, 20).join(', ');
    w.key(4);
    throw new Error(`the Add context sheet has no "${kind}" row; it shows ${rows}`);
  }

  /** The fixture page's text node starting with `start` (the page's own words in the dump). */
  const pageNode = (all, start) => all.filter(node => labelOf(node).startsWith(start)).sort((a, b) => area(a) - area(b))[0];

  async function rotate() {
    const before = Number(w.sh('settings', 'get', 'system', 'user_rotation')) || 0;
    const target = before === 0 ? 1 : 0;
    cleanups.push(() => w.sh('settings', 'put', 'system', 'user_rotation', String(before)));
    w.sh('settings', 'put', 'system', 'accelerometer_rotation', '0');
    w.sh('settings', 'put', 'system', 'user_rotation', String(target));
    await delay(3_000);
    return {before, target, restore: async () => {
      w.sh('settings', 'put', 'system', 'user_rotation', String(before));
      await delay(3_000);
    }};
  }

  return {w, device, mode, state, step, read, labels, waitFor, tapNode, tapLabel, tapId, type, looksBlank, flatNote, keyboard, openPage,
    closeAllTabs, menuRow, ensureCompanion, hideKeyboard, addContext, pageNode, rotate, dp,
    cleanup: async () => { for (const undo of cleanups.splice(0)) try { await undo(); } catch { /* best effort */ } }};
}

// --- Ask -------------------------------------------------------------------------------------------------------------

async function askScenario(ctx) {
  const {w, step, read, labels, waitFor, tapId, tapLabel, type, mode, device} = ctx;
  const question = `Which bridge joins Kestrel Island to Long Island? (walk ${device} ${mode})`;

  await ctx.closeAllTabs();
  await step('open-page', 'the fixture article is open in the browser, drawn (not one flat colour), with the Ask button', async () => {
    const page = await ctx.openPage('/article.html', 'WALK-ARTICLE-OK');
    const drawn = ctx.looksBlank();
    const ask = byId(page.all, 'browser_ask').length > 0;
    return {pass: page.seen && !drawn.blank && ask,
      actual: sentence([page.seen ? `${page.url} is open` : `${page.url} did not show its marker`,
        `screen ${ctx.flatNote(drawn)}${drawn.blank ? ' (blank)' : ''}`, ask ? 'Ask button on screen' : 'no Ask button (browser_ask)'])};
  });

  await step('companion-opens', 'Ask opens the Companion in the v12 look on the page: the head, the not-attached state, the composer and ' +
    '"Send to Claude" (not an empty sheet, not "unavailable")', async () => {
    await ctx.ensureCompanion();
    const settled = await waitFor(items => panelWords(items).length >= 4, {timeout: 8_000});
    const all = settled.all.length ? settled.all : read().all;
    const words = panelWords(all);
    const state = byId(all, 'companion_state')[0];
    const compose = byId(all, 'companion_compose')[0];
    const send = byId(all, 'companion_send')[0];
    const problems = [];
    if (words.length < 4) problems.push(`the panel has ${words.length} labelled parts (${words.join(', ')}): an empty sheet?`);
    if (!compose) problems.push('no composer (companion_compose)');
    if (!send) problems.push('no Send button (companion_send)');
    else if (!/Send/.test(labelOf(send))) problems.push(`the Send button is named "${labelOf(send)}"`);
    if (!words.some(text => /Claude/.test(text))) problems.push('nothing in the panel names Claude');
    if (words.some(text => /unavailable to Ask/.test(text))) problems.push('the panel says this page is unavailable to Ask');
    return {pass: !problems.length, actual: sentence([...problems, `header "${state ? labelOf(state) : 'none'}"; parts: ${words.slice(0, 8).join(', ')}`])};
  }, {needs: ['open-page']});

  await step('new-tab-unavailable', 'on a new tab the Companion shows "This page is unavailable to Ask." with its explanation, not an empty sheet', async () => {
    let state = read();
    if (!tapId(state.all, 'browser_tabs')) throw new Error('no tabs button (browser_tabs)');
    await delay(1_800);
    state = read();
    if (!tapId(state.all, 'tab_switcher_add') && !tapLabel(state.all, 'New tab')) {
      w.key(4);
      await ctx.menuRow('New tab');
    }
    await delay(3_000);
    await ctx.ensureCompanion();
    const shown = await waitFor(all => labels(all).some(text => /unavailable to Ask/.test(text)), {timeout: 10_000});
    const words = panelWords(shown.all);
    const problems = [];
    if (!shown.ok) problems.push('no "This page is unavailable to Ask." on the new tab');
    if (!words.some(text => /Ask reads web pages in your personal tabs/.test(text))) problems.push('no explanation under it');
    if (words.length < 3) problems.push(`the sheet has ${words.length} labelled parts: empty`);
    return {pass: !problems.length, actual: sentence([...problems, `panel: ${words.slice(0, 6).join(', ')}`])};
  }, {needs: ['companion-opens']});

  await step('back-to-page', 'the article opens again in a tab of its own and the Companion is on it', async () => {
    const page = await ctx.openPage('/article.html', 'WALK-ARTICLE-OK', {clear: false});
    await ctx.ensureCompanion();
    const words = panelWords(read().all);
    const bad = words.some(text => /unavailable to Ask/.test(text));
    return {pass: page.seen && !bad, actual: sentence([page.seen ? 'article on screen' : 'article missing',
      bad ? 'the Companion still says the page is unavailable' : 'Companion ready'])};
  }, {needs: ['open-page']});

  // Each Add context kind adds one chip; the chip is a "Remove <kind>" button in the composer.
  const chipStep = (id, kind, word, {before: prepare, after: pick, needs = ['back-to-page'], onPage} = {}) =>
    step(`context-${id}`, `Add context › ${kind} ends in a "Remove ${word}" chip in the composer`, async () => {
      if (onPage) await onPage();
      await ctx.ensureCompanion();
      const chipsBefore = chipLabels(read().all);
      if (prepare) await prepare();
      await ctx.addContext(kind);
      if (pick) await pick();
      const result = await waitFor(all => chipLabels(all).some(chip => !chipsBefore.includes(chip)), {timeout: 16_000});
      const added = chipLabels(result.all).filter(chip => !chipsBefore.includes(chip));
      const status = byId(result.all, 'companion_status')[0];
      return {pass: result.ok && added.some(chip => chip.includes(word)),
        actual: sentence([result.ok ? `chip ${added.join(', ')}` : `no new chip (chips: ${chipLabels(result.all).join(', ') || 'none'})`,
          status ? `status "${labelOf(status)}"` : ''])};
    }, {needs});

  await step('context-selection-empty', 'Add context › Selection with nothing selected says "Nothing is selected." and how to select', async () => {
    await ctx.ensureCompanion();
    await ctx.addContext('Selection');
    const result = await waitFor(all => labels(all).some(text => /Nothing is selected/.test(text)), {timeout: 8_000});
    const text = labels(result.all).filter(item => /select/i.test(item)).slice(0, 3).join(' | ');
    return {pass: result.ok, actual: result.ok ? `guidance shown: ${text}` : `no guidance; the panel says: ${panelWords(result.all).slice(0, 6).join(', ')}`};
  }, {needs: ['back-to-page']});

  await chipStep('selection', 'Selection', 'Selection', {before: async () => {
    // Touch and hold a word of the article: the page selects it, and Add context › Selection takes it.
    const node = ctx.pageNode(read().all, 'A fictional town') ?? ctx.pageNode(read().all, 'Varnholt sits');
    if (!node) throw new Error('no paragraph of the article on screen to select');
    const x = String(Math.min(node.box[2] - 20, node.box[0] + 160));
    const y = String(Math.min(node.box[3] - 10, node.box[1] + 36));
    w.sh('input', 'swipe', x, y, x, y, '1300');
    await delay(1_800);
  }});

  // Element and Image put an overlay over the page that draws the page's candidates: tapping one picks it.
  await chipStep('element', 'Element', 'Element', {after: async () => {
    await delay(2_000);
    const node = ctx.pageNode(read().all, 'The lantern bridges of Varnholt');
    if (!node) throw new Error('no heading of the article on screen to pick');
    ctx.tapNode(node);
    await delay(1_500);
  }});

  await chipStep('image', 'Image', 'Image', {
    onPage: async () => { await ctx.openPage('/images.html', 'WALK-IMAGES-OK', {clear: false}); },
    after: async () => {
      await delay(2_000);
      let picture;
      for (let attempt = 0; attempt < 3 && !picture; attempt += 1) {
        const {all} = read();
        const panel = byId(all, 'companion_panel')[0];
        const node = ctx.pageNode(all, 'Checked tiles');
        if (node && (!panel || node.box[3] < panel.box[1])) picture = node;
        else {
          const {width, height} = w.screen();
          w.sh('input', 'swipe', String(Math.round(width / 2)), String(Math.round(height * 0.38)), String(Math.round(width / 2)),
            String(Math.round(height * 0.2)), '350');
          await delay(1_000);
        }
      }
      if (!picture) throw new Error('the PNG of the images page is not on screen above the Companion');
      ctx.tapNode(picture);
      await delay(1_500);
    }});

  await chipStep('whole-page', 'Whole page', 'Whole page', {needs: ['companion-opens']});

  await step('context-another-tab', 'Add context › Another tab lists the open tabs and choosing one adds a chip', async () => {
    await ctx.ensureCompanion();
    const before = chipLabels(read().all);
    await ctx.addContext('Another tab');
    const listed = await waitFor(all => all.some(node => /Walk · Article|Walk · Images|New tab/.test(labelOf(node))), {timeout: 8_000});
    const rows = labels(listed.all).filter(text => /Walk ·|New tab/.test(text));
    if (!listed.ok) return {pass: false, actual: `no tab list; ${w.uiSummary(listed.xml)}`};
    const choice = listed.all.filter(node => /Walk · Article/.test(labelOf(node))).sort((a, b) => area(a) - area(b))[0] ??
      listed.all.find(node => /Walk ·/.test(labelOf(node)));
    ctx.tapNode(choice);
    const result = await waitFor(all => chipLabels(all).some(chip => !before.includes(chip)), {timeout: 14_000});
    const added = chipLabels(result.all).filter(chip => !before.includes(chip));
    return {pass: result.ok, actual: sentence([`tabs listed: ${rows.slice(0, 4).join(', ')}`, result.ok ? `chip ${added.join(', ')}` : 'no new chip'])};
  }, {needs: ['companion-opens']});

  await step('context-drawing', 'Add context › Drawing opens Draw to Ask with Ask disabled; after strokes Ask is enabled, and Ask ends in a drawing chip', async () => {
    await ctx.ensureCompanion();
    await ctx.addContext('Drawing');
    const overlay = await waitFor(all => byId(all, 'b35_drawing_overlay').length, {timeout: 12_000});
    if (!overlay.ok) return {pass: false, actual: `no drawing overlay (b35_drawing_overlay); ${w.uiSummary(overlay.xml)}`};
    const ask = () => byId(read().all, 'b45_draw_ask')[0];
    const first = ask();
    if (!first) return {pass: false, actual: `no Ask button in the Draw to Ask toolbar (b45_draw_ask); ${labels(overlay.all).slice(0, 10).join(', ')}`};
    const startedDisabled = first.enabled === 'false';
    const pad = byId(overlay.all, 'b35_drawing_overlay')[0];
    const box = pad.box;
    const around = fraction => [Math.round(box[0] + (box[2] - box[0]) * fraction[0]), Math.round(box[1] + (box[3] - box[1]) * fraction[1])];
    let enabled = false;
    let strokes = 0;
    for (let attempt = 0; attempt < 8 && !enabled; attempt += 1) {
      const [x1, y1] = around([0.2, 0.35 + attempt * 0.02]);
      const [x2, y2] = around([0.75, 0.4 + attempt * 0.02]);
      w.sh('input', 'swipe', String(x1), String(y1), String(x2), String(y2), '700');
      strokes += 1;
      await delay(2_500);
      enabled = ask()?.enabled === 'true';
    }
    const status = byId(read().all, 'b45_draw_status')[0];
    if (!enabled) {
      return {pass: false, actual: sentence([`Ask stayed disabled after ${strokes} strokes`, status ? `toolbar says "${labelOf(status)}"` : '',
        startedDisabled ? 'it started disabled' : 'it was enabled before any stroke'])};
    }
    ctx.tapNode(ask());
    const chip = await waitFor(all => byId(all, 'b35_drawing_chip').length || chipLabels(all).some(text => /Drawing/.test(text)),
      {timeout: 30_000, every: 1_500});
    return {pass: chip.ok && startedDisabled, actual: sentence([startedDisabled ? 'Ask started disabled' : 'Ask was enabled before any stroke',
      `Ask enabled after ${strokes} stroke(s)`, chip.ok ? 'drawing chip in the composer' : `no drawing chip; ${labels(chip.all).slice(0, 8).join(', ')}`])};
  }, {needs: ['companion-opens']});

  await step('type-question', 'the question typed in the composer stays there when the keyboard is hidden (the drawer does not close)', async () => {
    await ctx.ensureCompanion();
    let state = read();
    const compose = byId(state.all, 'companion_compose')[0];
    if (!compose) throw new Error('no composer (companion_compose)');
    ctx.tapNode(compose);
    await delay(1_500);
    const up = await ctx.keyboard();
    type(question);
    await delay(1_200);
    await ctx.hideKeyboard();
    await delay(1_200);
    state = read();
    const field = byId(state.all, 'companion_compose')[0];
    const panel = byId(state.all, 'companion_panel').length > 0;
    const held = field?.text === question;
    return {pass: panel && held, actual: sentence([up.shown ? 'keyboard was up' : `keyboard was not up (${up.evidence || 'no evidence'})`,
      panel ? 'Companion still open' : 'the Companion closed', held ? 'the question is still in the composer' : `the composer holds "${field?.text ?? 'nothing'}"`])};
  }, {needs: ['companion-opens']});

  await step('send', 'Send to Claude hands off: a VIEW intent to https://claude.ai/new?q= carries the question and the page address, and ' +
    '"Could not send your question." never appears', async () => {
    const pageUrl = ctx.state.lastUrl;
    const state = read();
    const send = byId(state.all, 'companion_send')[0];
    if (!send) throw new Error('no Send button (companion_send)');
    const enabled = send.enabled !== 'false';
    ctx.tapNode(send);
    const seen = [];
    let links = [];
    let statusText = '';
    for (let attempt = 0; attempt < 16; attempt += 1) {
      await delay(900);
      const now = read();
      seen.push(...labels(now.all));
      const status = byId(now.all, 'companion_status')[0];
      if (status) statusText = labelOf(status);
      links = handOffLinks(w);
      if (links.some(link => link.query.includes(question))) break;
    }
    const link = links.find(item => item.query.includes(question));
    const bugs = ownerBugsIn(seen);
    const problems = [...linkProblems(link, {question, pageUrl}), ...bugs.map(text => `"${text}" appeared`)];
    if (!enabled) problems.unshift('the Send button was disabled');
    return {pass: !problems.length, actual: sentence([...problems, link ? `intent: ${link.url.slice(0, 160)}` : '',
      `status "${statusText}"`, `${links.length} claude.ai link(s) seen`])};
  }, {needs: ['type-question']});
}

const panelWordsOk = all => panelWords(all).length >= 4;

/** The hand-off links the app has started: the activity manager's events log keeps every activity start with its full
 *  data string, the one place the query is not cut (the system log redacts it). The question is in the link, so a link
 *  is told from an earlier one by it. */
export function handOffLinks(w) {
  let text = '';
  try {
    text = w.adb(['logcat', '-b', 'events', '-d'], {timeout: 60_000}).toString();
  } catch { /* no events log */ }
  const found = claudeLinks(text);
  try {
    found.push(...claudeLinks(w.sh('dumpsys', 'activity', 'activities')).filter(link => !found.some(other => other.url === link.url)));
  } catch { /* keep what the events log had */ }
  return found;
}

// --- Let Claude drive ------------------------------------------------------------------------------------------------

async function driveScenario(ctx) {
  const {w, step, read, labels, waitFor, tapId, tapLabel, type, mode, device} = ctx;
  const task = `Walk task ${device} ${mode}`;

  await ctx.closeAllTabs();
  await step('menu-row', 'on a page, Menu › Let Claude drive opens the setup drawer: its heading, the Task field, Start and Cancel', async () => {
    const page = await ctx.openPage('/article.html', 'WALK-ARTICLE-OK');
    const row = await ctx.menuRow('Let Claude drive');
    const drawer = await waitFor(all => driveDrawer(all).heading, {timeout: 10_000});
    const shape = driveDrawer(drawer.all);
    return {pass: page.seen && drawer.ok && shape.field !== undefined && shape.start && shape.cancel,
      actual: sentence([row, drawer.ok ? 'drawer open' : `no drawer; ${w.uiSummary(drawer.xml)}`,
        `Task field ${shape.field === undefined ? 'missing' : 'present'}, Start ${shape.start}, Cancel ${shape.cancel}`])};
  });

  await step('name-keyboard', 'tapping the Task field brings the keyboard up and the typed task name is in the field', async () => {
    const field = driveDrawer(read().all).field !== undefined ? read().all.find(node => /EditText/.test(node.class ?? '')) : undefined;
    if (!field) throw new Error('no Task field');
    ctx.tapNode(field);
    await delay(1_500);
    const up = await ctx.keyboard();
    type(task);
    await delay(1_200);
    const {all} = read();
    const held = driveDrawer(all).field;
    return {pass: up.shown && held === task, actual: sentence([up.shown ? 'keyboard up' : `the keyboard did not come up (${up.evidence || 'no keyboard dump'}); ` +
      'the Hide keyboard steps below prove nothing', held === task ? `"${task}" typed` : `the field holds "${held}"`])};
  }, {needs: ['menu-row']});

  await step('hide-back', 'Back once with the keyboard up hides it and leaves the drawer and the typed name (the Owner\'s bug: the drawer vanished)', async () => {
    const was = await ctx.keyboard();
    if (!was.shown) return {pass: false, actual: `the keyboard is not up, so Back would not hide it (${was.evidence || 'no keyboard dump'})`};
    w.key(4);
    const checks = [];
    for (const wait of [1_000, 2_500]) {
      await delay(wait);
      checks.push(drawerProblems(read().all, task));
    }
    const up = await ctx.keyboard();
    const problems = [...new Set(checks.flat())];
    if (up.shown) problems.push('the keyboard is still up');
    return {pass: !problems.length, actual: sentence(problems.length ? problems : [`drawer and "${task}" kept, keyboard hidden`])};
  }, {needs: ['menu-row']});

  await step('hide-outside', 'with the keyboard up again, a tap outside the field hides it and keeps the drawer and the name', async () => {
    const field = read().all.find(node => /EditText/.test(node.class ?? ''));
    if (!field) return {pass: false, actual: 'the Task field is gone (the drawer closed)'};
    ctx.tapNode(field);
    await delay(1_500);
    const up = await ctx.keyboard();
    const {width} = w.screen();
    const page = read().all.find(node => /WebView/.test(node.class ?? '')) ?? null;
    const y = page ? page.box[1] + 40 : 330;
    w.sh('input', 'tap', String(Math.round(width / 2)), String(y));
    const checks = [];
    for (const wait of [1_000, 2_500]) {
      await delay(wait);
      checks.push(drawerProblems(read().all, task));
    }
    const problems = [...new Set(checks.flat())];
    return {pass: !problems.length, actual: sentence([up.shown ? 'keyboard was up' : 'keyboard did not come up', ...problems,
      problems.length ? '' : `drawer and "${task}" kept after the tap`])};
  }, {needs: ['name-keyboard']});

  await step('rotate', 'turning the screen keeps the drawer and the typed name, and turning back does too', async () => {
    const turned = await ctx.rotate();
    const there = drawerProblems(read().all, task, {buttons: false});
    await w.shot(`scenario-${mode}-drive-rotated`, `turned from ${turned.before} to ${turned.target}`);
    await turned.restore();
    const back = drawerProblems(read().all, task);
    return {pass: !there.length && !back.length, actual: sentence([`rotation ${turned.before} to ${turned.target} and back`,
      ...there.map(item => `turned: ${item}`), ...back.map(item => `back: ${item}`),
      !there.length && !back.length ? 'drawer and name kept both ways' : ''])};
  }, {needs: ['menu-row']});

  await step('cancel', 'Cancel closes the drawer (the form is gone, the page is back)', async () => {
    await ctx.hideKeyboard();
    const cancelled = tapLabel(read().all, 'Cancel');
    await delay(1_800);
    const {all} = read();
    const gone = !driveDrawer(all).heading;
    return {pass: cancelled && gone, actual: sentence([cancelled ? 'tapped Cancel' : 'no Cancel button', gone ? 'drawer closed' : 'the drawer is still open'])};
  }, {needs: ['menu-row']});

  const startUrl = 'https://example.com/';
  await step('start', 'on an https page, naming the task and tapping Start leaves the setup (a session starts, or the state it ends in is named)', async () => {
    w.openInBrowser(startUrl, {clear: true});
    w.app.views += 1;
    await w.waitForResumed('BrowserActivity', 45_000);
    await delay(4_000);
    const row = await ctx.menuRow('Let Claude drive');
    const open = await waitFor(all => driveDrawer(all).heading, {timeout: 10_000});
    if (!open.ok) return {pass: false, actual: `${row}; the drawer did not open on ${startUrl}`};
    const field = open.all.find(node => /EditText/.test(node.class ?? ''));
    ctx.tapNode(field);
    await delay(1_200);
    type(task);
    await delay(1_000);
    await ctx.hideKeyboard();
    const before = drawerProblems(read().all, task);
    if (before.length) return {pass: false, actual: `before Start: ${before.join('; ')}`};
    if (!tapLabel(read().all, 'Start')) return {pass: false, actual: 'no Start button'};
    let states = [];
    let left = false;
    let last = [];
    for (let attempt = 0; attempt < 20; attempt += 1) {
      await delay(1_200);
      const now = read();
      last = labels(now.all);
      states = driveStatesIn(last, states);
      left = !driveDrawer(now.all).heading;
      if (left && attempt >= 2 && states.length) break;
    }
    const chooser = states.includes('Open an HTTPS page in this browser');
    return {pass: left && !chooser, actual: sentence([left ? 'the setup closed' : 'Start did nothing: the setup is still open',
      chooser ? `the page chooser appeared although ${startUrl} is an https page` : '',
      states.length ? `states seen: ${states.join(' › ')}` : 'no session state seen (the session ended at once, as without a signed-in Lemma account, or the pane showed nothing)'])};
  }, {needs: ['menu-row']});

  await step('stop', 'a running session is stopped with Stop and the Menu offers Let Claude drive again (if the session ended at once there is nothing to stop)', async () => {
    const {all} = read();
    const stop = all.find(node => labelOf(node) === 'Stop' && /Button/.test(node.class ?? ''));
    let note = 'no session to stop (it had ended)';
    if (stop) {
      ctx.tapNode(stop);
      await delay(2_500);
      note = 'tapped Stop';
    }
    const rest = read().all;
    const stillRunning = rest.some(node => labelOf(node) === 'Stop' && /Button/.test(node.class ?? ''));
    let offered = false;
    try {
      const first = read().all;
      if (tapId(first, 'browser_menu')) {
        await delay(1_500);
        offered = labels(read().all).some(text => text === 'Let Claude drive');
        w.key(4);
        await delay(800);
      }
    } catch { /* keep the answer */ }
    return {pass: !stillRunning && offered, actual: sentence([note, stillRunning ? 'Stop is still on screen' : 'the pane is at rest',
      offered ? 'the Menu offers Let Claude drive again' : 'the Menu has no Let Claude drive row'])};
  }, {needs: ['start']});
}

// --- Coming back to the browser --------------------------------------------------------------------------------------

async function returnScenario(ctx) {
  const {w, step, read, labels, waitFor, tapId} = ctx;

  await ctx.closeAllTabs();
  await step('page-drawn', 'the fixture article is open and drawn before leaving', async () => {
    const page = await ctx.openPage('/article.html', 'WALK-ARTICLE-OK');
    const drawn = ctx.looksBlank();
    return {pass: page.seen && !drawn.blank, actual: sentence([page.seen ? 'article open' : 'article missing', `screen ${ctx.flatNote(drawn)}`])};
  });

  await step('visit-another-app', 'Home, then another app (Settings) in front', async () => {
    w.key(3);
    await delay(1_800);
    w.sh('am', 'start', '-a', 'android.settings.SETTINGS');
    await delay(3_500);
    const front = w.resumedActivity();
    return {pass: /settings/i.test(front) && !/BrowserActivity/.test(front), actual: `in front: ${front.replace(/\s+/g, ' ').slice(-140)}`};
  }, {needs: ['page-drawn']});

  await step('return-page-drawn', 'returning to the browser shows the page, not one flat colour (a black page until reload was the Owner\'s bug), now and 3 s and 8 s later', async () => {
    w.sh('am', 'start', '-n', w.browserActivity);
    await w.waitForResumed('BrowserActivity', 30_000);
    const notes = [];
    let blank = false;
    for (const wait of [800, 3_000, 5_000]) {
      await delay(wait);
      const shot = ctx.looksBlank();
      notes.push(`${ctx.flatNote(shot)}${shot.blank ? ' BLANK' : ''}`);
      blank ||= shot.blank;
    }
    const shown = labels(read().all).some(text => text.includes('WALK-ARTICLE-OK'));
    return {pass: !blank && shown, actual: sentence([`screens: ${notes.join(' / ')}`, shown ? 'the page text is in the UI dump' : 'the page text is not in the UI dump'])};
  }, {needs: ['visit-another-app']});

  await step('recents-round-trip', 'Recents and back to the browser keeps the page drawn', async () => {
    w.key(187);
    await delay(2_200);
    const {width, height} = w.screen();
    await w.shot(`scenario-${ctx.mode}-return-recents`, 'Recents');
    w.sh('input', 'tap', String(Math.round(width / 2)), String(Math.round(height * 0.45)));
    await delay(2_500);
    const front = w.resumedActivity();
    if (!/BrowserActivity/.test(front)) {
      w.sh('am', 'start', '-n', w.browserActivity);
      await w.waitForResumed('BrowserActivity', 20_000);
    }
    const notes = [];
    let blank = false;
    for (const wait of [800, 3_000]) {
      await delay(wait);
      const shot = ctx.looksBlank();
      notes.push(`${ctx.flatNote(shot)}${shot.blank ? ' BLANK' : ''}`);
      blank ||= shot.blank;
    }
    return {pass: !blank, actual: sentence([/BrowserActivity/.test(front) ? 'the Recents card opened the browser' : 'the Recents card did not open the browser, so the walk started it', `screens: ${notes.join(' / ')}`])};
  }, {needs: ['return-page-drawn']});

  await step('tab-thumbnails', 'the tab switcher shows a thumbnail for the open tab that is not one flat colour', async () => {
    await delay(1_500);
    if (!tapId(read().all, 'browser_tabs')) throw new Error('no tabs button (browser_tabs)');
    const cards = await waitFor(all => all.filter(node => idOf(node) === 'tab_switcher_tab').length, {timeout: 10_000});
    if (!cards.ok) {
      w.key(4);
      return {pass: false, actual: `no tab cards (tab_switcher_tab); ${w.uiSummary(cards.xml)}`};
    }
    await delay(1_200);
    const png = w.adb(['exec-out', 'screencap', '-p'], {binary: true});
    const list = read().all.filter(node => idOf(node) === 'tab_switcher_tab');
    const density = w.screen().dpi || 420;
    const rows = list.slice(0, 6).map(card => ({title: labelOf(card) || labels(read().all).find(text => /Walk ·/.test(text)) || '?',
      shot: regionFlatness(png, thumbnailBox(card, density))}));
    const readable = rows.filter(row => !row.shot.unread);
    const blank = readable.filter(row => row.shot.blank);
    w.key(4);
    await delay(1_000);
    return {pass: readable.length > 0 && blank.length === 0, actual: sentence([`${list.length} tab card(s)`,
      ...readable.map(row => `thumbnail "${row.title.slice(0, 30)}": ${row.shot.colours} colours, ${Math.round(row.shot.share * 100)} % ${row.shot.colour}${row.shot.blank ? ' BLANK' : ''}`),
      readable.length ? '' : 'no thumbnail area could be read'])};
  }, {needs: ['return-page-drawn']});
}

void readPng;
