import {lineProblems} from './line.mjs';
// Phone walk screens (VP00 round 2, Owner 12 Dec 2026: "Make the walk cover every screen and menu"): the screens
// catalogue walk/screens.json checked; how a run splits into jobs by part, device and mode so each fits its time limit;
// and how the jobs' results are counted and merged into one screens.json and summary. No device and no files here:
// scripts/ci/phone-walk.mjs uses it for --check-data, --plan and --report and for the screens parts of a walk, and
// walk/test/*.test.mjs tests it with node --test.

export const devices = ['phone', 'tablet'];
export const modes = ['day', 'night'];
export const areas = ['web', 'browser', 'native'];
/** Why a listed screen is not captured: no real screen yet, it needs what the walk does not have (an account, a live
 *  session, a drag), it is a state after a change the walk does not make, or another sample of a captured screen. */
export const unreachedKinds = ['no-screen', 'needs', 'state', 'variant'];
/** What a run reports for a capture it tried and could not make, or did not try. */
export const runKinds = ['failed', 'not-run', 'out-of-time', 'device'];
export const openKinds = ['nav', 'route', 'view', 'browser', 'bridge', 'peek', 'activity', 'share', 'launcher', 'fresh'];
const webActions = ['click', 'follow', 'type', 'press', 'show', 'scroll', 'query', 'reload'];
const nativeActions = ['tap', 'tapId', 'tapNamed', 'longPress', 'text', 'address', 'swipe', 'menu', 'agent', 'session',
  'call', 'timer', 'grant', 'revoke', 'tiles', 'shade'];
export const actionKinds = [...webActions, 'route', 'wait', 'key', ...nativeActions];
const modifiers = new Set(['in', 'from', 'nth', 'within', 'optional', 'args', 'nowait']);
export const discoverKinds = ['menu', 'tab-menu', 'link-menu', 'image-menu', 'selection', 'media-menu', 'mini-menu', 'rows'];
const entryFields = new Set(['line', 'id', 'area', 'name', 'family', 'frames', 'devices', 'note', 'kind', 'unreached', 'open',
  'steps', 'after', 'ready', 'expect', 'settle', 'timeout', 'crawl', 'tabs', 'secure', 'discover', 'covers', 'nativeEvidence']);
const uiFields = new Set(['all', 'any', 'none', 'exact', 'named', 'within', 'ids', 'noIds', 'web']);
/** Minutes each part gets on one device in one mode (its job's timeout); the walk keeps 12 for its own wrap-up. */
export const partMinutes = {checks: 100, web: 175, browser: 120, native: 90, frames: 150};
export const scopes = {
  full: ['checks', 'web', 'browser', 'native'],
  checks: ['checks'],
  screens: ['web', 'browser', 'native'],
  web: ['web'],
  browser: ['browser'],
  native: ['native'],
  frames: ['frames'],
};

const isRegex = source => {
  try {
    new RegExp(source);
    return typeof source === 'string' && source.length > 0;
  } catch {
    return false;
  }
};
const text = value => typeof value === 'string' && value.length > 0;
const oneOf = list => value => list.includes(value);
const actionValues = {
  click: isRegex,
  follow: isRegex,
  show: isRegex,
  type: text,
  press: text,
  scroll: oneOf(['top', 'bottom', 'down']),
  query: value => text(value) && value.includes('='),
  reload: value => value === true,
  route: value => text(value) && (value.startsWith('/') || value.startsWith('{here}')),
  wait: value => typeof value === 'number' && value >= 0 && value <= 60_000,
  key: value => Number.isInteger(value) && value > 0,
  tap: text,
  tapId: value => text(value) && /^[a-z0-9_|]+$/.test(value),
  tapNamed: text,
  longPress: text,
  text,
  address: value => value === true || typeof value === 'string',
  swipe: value => Array.isArray(value) && value.length === 4 && value.every(part => typeof part === 'number' && part >= 0 && part <= 1),
  menu: value => typeof value === 'string',
  agent: oneOf(['watch', 'drive']),
  session: oneOf(['fake', 'clear']),
  call: value => text(value) && /^(?:[A-Z][a-zA-Z]*\.)?[a-zA-Z]+$/.test(value),
  timer: oneOf(['running', 'paused', 'clear']),
  grant: oneOf(['usage', 'health', 'notifications']),
  revoke: oneOf(['usage', 'health', 'notifications']),
  tiles: oneOf(['add', 'remove']),
  shade: oneOf(['notifications', 'quick-settings', 'close']),
};

/** The one action kind of a step (`click`, `tap` …), or undefined. */
export const actionKind = action => Object.keys(action ?? {}).find(name => actionKinds.includes(name));
/** The open kind of an entry's `open`: the first of openKinds it has. */
export const openKind = open => openKinds.find(kind => open?.[kind] !== undefined);

function actionProblems(where, list, action) {
  const names = Object.keys(action ?? {}).filter(name => actionKinds.includes(name));
  const others = Object.keys(action ?? {}).filter(name => !actionKinds.includes(name) && !modifiers.has(name));
  if (names.length !== 1) return [`${where}: each of ${list} needs exactly one action (${JSON.stringify(action)})`];
  const problems = [];
  if (!actionValues[names[0]](action[names[0]])) problems.push(`${where}: ${JSON.stringify(action)} is not a valid ${names[0]}`);
  if (others.length) problems.push(`${where}: ${JSON.stringify(action)} has unknown fields ${others.join(', ')}`);
  if (action.in !== undefined && !['page', 'layer', 'auto'].includes(action.in)) problems.push(`${where}: "in" is page, layer or auto`);
  if (action.nth !== undefined && !(Number.isInteger(action.nth) && action.nth >= 1)) problems.push(`${where}: "nth" counts from 1`);
  if (action.from !== undefined && !(Array.isArray(action.from) && action.from.every(route => text(route) && route.startsWith('/')))) {
    problems.push(`${where}: "from" is a list of routes`);
  }
  return problems;
}

function uiProblems(where, name, ui) {
  if (ui === undefined) return [];
  if (!ui || typeof ui !== 'object' || Array.isArray(ui)) return [`${where}: ${name} must be a ui block`];
  const problems = Object.keys(ui).filter(key => !uiFields.has(key)).map(key => `${where}: ${name} has an unknown field ${key}`);
  for (const key of ['all', 'any', 'none', 'exact', 'named', 'ids', 'noIds']) {
    if (ui[key] !== undefined && !(Array.isArray(ui[key]) && ui[key].every(text))) problems.push(`${where}: ${name}.${key} is a list of text`);
  }
  if (ui.web !== undefined) {
    const {layer, route, text: shown, ...rest} = ui.web ?? {};
    if (Object.keys(rest).length) problems.push(`${where}: ${name}.web takes layer, route and text`);
    if (layer !== undefined && typeof layer !== 'boolean') problems.push(`${where}: ${name}.web.layer is true or false`);
    for (const [key, value] of [['route', route], ['text', shown]]) {
      if (value !== undefined && !isRegex(value)) problems.push(`${where}: ${name}.web.${key} is a regular expression`);
    }
  }
  return problems;
}

/** Control's registered-runner evidence descriptor. This metadata is never a passed result. */
export function nativeEvidenceProblems(where, evidence) {
  if (evidence === undefined) return [];
  if (!evidence || typeof evidence !== 'object' || Array.isArray(evidence)) {
    return [`${where}: nativeEvidence must be an object with runner and markers`];
  }
  const problems = Object.keys(evidence).filter(key => !['runner', 'markers'].includes(key))
    .map(key => `${where}: nativeEvidence has an unknown field ${key}`);
  if (typeof evidence.runner !== 'string' || !/^[a-z0-9-]+$/.test(evidence.runner)) {
    problems.push(`${where}: nativeEvidence.runner must be a registered lower-case runner id`);
  }
  const markers = evidence.markers;
  if (!Array.isArray(markers) || markers.length === 0 || !markers.every(marker =>
    typeof marker === 'string' && marker === marker.trim() && /^[^\u0000-\u001f\u007f]+$/u.test(marker))) {
    problems.push(`${where}: nativeEvidence.markers must be a non-empty list of exact single-line markers`);
  } else if (new Set(markers).size !== markers.length) {
    problems.push(`${where}: nativeEvidence.markers must not repeat a marker`);
  }
  return problems;
}

function openProblems(where, entry) {
  const open = entry.open;
  const kind = openKind(open);
  if (!kind) return [`${where}: open needs one of ${openKinds.join(', ')}`];
  const value = open[kind];
  const problems = [];
  if (kind === 'browser') {
    if (typeof value !== 'string') problems.push(`${where}: open.browser is an address, or "" for the last tab`);
  } else if (kind === 'fresh') {
    if (!['welcome', 'sign-in'].includes(value)) problems.push(`${where}: open.fresh is welcome or sign-in`);
  } else if (kind === 'launcher') {
    if (!['drawer', 'menu'].includes(value)) problems.push(`${where}: open.launcher is drawer or menu`);
  } else if (!text(value)) {
    problems.push(`${where}: open.${kind} must be a non-empty string`);
  }
  if ((kind === 'nav' && !text(open.route)) || ((kind === 'nav' || kind === 'route') && !String(open.route).startsWith('/'))) {
    problems.push(`${where}: open.route must be a route (it is also where nav falls back to)`);
  }
  if (open.demo !== undefined && !['0', '1', 'first-use'].includes(open.demo)) problems.push(`${where}: open.demo is 0, 1 or first-use`);
  if (kind === 'peek' && !['float', 'dock', 'full'].includes(open.mode ?? 'float')) problems.push(`${where}: open.mode is float, dock or full`);
  if (open.over !== undefined && !String(open.over).startsWith('/')) problems.push(`${where}: open.over is a route`);
  if (open.follow !== undefined && !isRegex(open.follow)) problems.push(`${where}: open.follow is a regular expression`);
  if (kind === 'share' && (!text(open.as) || !['lemma', 'ask'].includes(open.to))) problems.push(`${where}: a share needs as (a type) and to (lemma or ask)`);
  if (open.session !== undefined && !['fake', 'clear'].includes(open.session)) problems.push(`${where}: open.session is fake or clear`);
  if (entry.area === 'web' && !['nav', 'route'].includes(kind)) problems.push(`${where}: a web screen opens with nav or route`);
  if (entry.area === 'browser' && !(entry.line && kind === 'peek') && !['view', 'browser'].includes(kind)) problems.push(`${where}: a browser screen opens with view or browser`);
  return problems;
}

/** What is wrong with one entry of walk/screens.json (empty when it can run, or is listed with its reason). */
export function entryProblems(entry) {
  const where = entry?.id ?? JSON.stringify(entry).slice(0, 60);
  const problems = [];
  if (!/^[a-z0-9][a-z0-9-]*$/.test(entry?.id ?? '')) problems.push(`${where}: the id must be lower case letters, digits and dashes`);
  if (String(entry?.id).includes('--')) problems.push(`${where}: "--" is kept for screens the walk discovers`);
  if (!areas.includes(entry?.area)) problems.push(`${where}: area is ${areas.join(', ')}`);
  if (!text(entry?.name)) problems.push(`${where}: no name`);
  for (const key of Object.keys(entry ?? {})) if (!entryFields.has(key)) problems.push(`${where}: unknown field ${key}`);
  if (entry?.line !== undefined) problems.push(...lineProblems(entry).map(problem => where + ': ' + problem));
  problems.push(...nativeEvidenceProblems(where, entry?.nativeEvidence));
  for (const [device, frame] of Object.entries(entry?.frames ?? {})) {
    if (!devices.includes(device)) problems.push(`${where}: frames names an unknown device ${device}`);
    else if (!new RegExp(`^[a-z0-9][a-z0-9-]*-${device === 'tablet' ? 'ipad' : 'phone'}$`).test(String(frame))) {
      problems.push(`${where}: ${frame} is not a ${device} frame id (v12/png/<mode>/<id>.png)`);
    }
  }
  if (entry?.devices !== undefined && !(Array.isArray(entry.devices) && entry.devices.length && entry.devices.every(item => devices.includes(item)))) {
    problems.push(`${where}: devices is a list of ${devices.join(' and ')}`);
  }
  if (entry?.unreached !== undefined) {
    if (!text(entry.unreached)) problems.push(`${where}: unreached is the reason, in words`);
    if (!unreachedKinds.includes(entry.kind)) problems.push(`${where}: an unreached screen needs a kind (${unreachedKinds.join(', ')})`);
    for (const key of ['open', 'steps', 'after', 'ready', 'expect', 'crawl', 'discover', 'nativeEvidence']) {
      if (entry[key] !== undefined) problems.push(`${where}: an unreached screen has no ${key}`);
    }
    return problems;
  }
  if (entry?.kind !== undefined) problems.push(`${where}: kind is only for an unreached screen`);
  problems.push(...openProblems(where, entry ?? {}));
  for (const list of ['steps', 'after']) {
    if (entry[list] === undefined) continue;
    if (!Array.isArray(entry[list])) problems.push(`${where}: ${list} must be a list`);
    else for (const action of entry[list]) problems.push(...actionProblems(where, list, action));
  }
  problems.push(...uiProblems(where, 'ready', entry.ready), ...uiProblems(where, 'expect', entry.expect));
  for (const name of ['settle', 'timeout']) {
    if (entry[name] !== undefined && !(typeof entry[name] === 'number' && entry[name] >= 0 && entry[name] <= 120_000)) {
      problems.push(`${where}: ${name} must be a number of ms up to 120000`);
    }
  }
  if (entry.crawl !== undefined && !(Number.isInteger(entry.crawl) && entry.crawl >= 0 && entry.crawl <= 12)) {
    problems.push(`${where}: crawl is how many controls to press, 0 to 12`);
  }
  if ((entry.crawl || entry.tabs) && entry.area !== 'web') problems.push(`${where}: crawl and tabs are for web screens`);
  if (entry.discover !== undefined && !discoverKinds.includes(entry.discover)) problems.push(`${where}: discover is ${discoverKinds.join(', ')}`);
  if (entry.covers !== undefined && !String(entry.covers).startsWith('/')) problems.push(`${where}: covers is a route of App.tsx`);
  return problems;
}

/** A route pattern of core's App.tsx (/p/:slug, /read/:book/:section?, /money/*) as a regular expression. */
export function routeRegex(pattern) {
  if (pattern === '/') return /^\/$/;
  let source = '';
  for (const part of pattern.split('/').filter(Boolean)) {
    if (part === '*') source += '(?:/.*)?';
    else if (part.startsWith(':')) source += part.endsWith('?') ? '(?:/[^/?]+)?' : '/[^/?]+';
    else source += `/${part.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}`;
  }
  return new RegExp(`^${source}$`);
}

/** The routes an entry names: where it opens, routes its steps go to, and the App.tsx route it says it covers. */
export function entryRoutes(entry) {
  const routes = [];
  const open = entry.open ?? {};
  if (open.route) routes.push(open.route);
  if (open.over) routes.push(open.over);
  for (const action of [...(entry.steps ?? []), ...(entry.after ?? [])]) {
    if (typeof action.route === 'string' && action.route.startsWith('/')) routes.push(action.route);
    for (const route of action.from ?? []) routes.push(route);
  }
  return routes.map(route => route.split('?')[0]);
}

/** App.tsx routes no entry reaches: by a route it names, or its `covers`. "*" is covered by a route no other matches. */
export function uncoveredRoutes(doc) {
  const patterns = doc.routes ?? [];
  const reachable = (doc.screens ?? []).filter(entry => entry.unreached === undefined);
  const named = reachable.flatMap(entryRoutes);
  const covers = new Set(reachable.map(entry => entry.covers).filter(Boolean));
  const others = patterns.filter(pattern => pattern !== '*').map(routeRegex);
  return patterns.filter(pattern => {
    if (covers.has(pattern)) return false;
    if (pattern === '*') return !named.some(route => !others.some(re => re.test(route)));
    const re = routeRegex(pattern);
    return !named.some(route => re.test(route));
  });
}

/** What is wrong with the whole catalogue (empty when it is usable). */
export function catalogueProblems(doc) {
  if (!doc || !Array.isArray(doc.screens) || !doc.screens.length) return ['screens.json: no "screens" list'];
  const problems = [];
  const ids = new Map();
  const families = new Map();
  for (const entry of doc.screens) {
    problems.push(...entryProblems(entry).map(text => `screens.json ${text}`));
    if (ids.has(entry?.id)) problems.push(`screens.json ${entry.id}: the id is used twice`);
    ids.set(entry?.id, entry);
    if (entry?.family) {
      if (families.has(entry.family)) problems.push(`screens.json ${entry.id}: family ${entry.family} is ${families.get(entry.family)}'s too`);
      families.set(entry.family, entry.id);
    }
  }
  if (!Array.isArray(doc.routes) || !doc.routes.length) problems.push('screens.json: no "routes" (core App.tsx\'s routes)');
  else for (const route of uncoveredRoutes(doc)) problems.push(`screens.json: no screen reaches the App.tsx route ${route}`);
  return problems;
}

/** Whether an entry belongs to a part on a device: its area, or (frames) a screen with a frame for the device. */
export function inPart(entry, part, device) {
  if (entry.devices && !entry.devices.includes(device)) return false;
  if (part === 'frames') return Boolean(entry.frames?.[device]);
  if (part === 'screens' || part === 'full') return true;
  return entry.area === part;
}

/** The entries of one job, in catalogue order; `filter` (ids, or prefixes ending in *, comma separated) narrows them. */
export function select(doc, {part, device, filter = ''}) {
  const wanted = String(filter).split(',').map(item => item.trim()).filter(Boolean);
  const matches = id => !wanted.length || wanted.some(item => item.endsWith('*') ? id.startsWith(item.slice(0, -1)) : id === item);
  return doc.screens.filter(entry => inPart(entry, part, device) && matches(entry.id));
}

/** The jobs of a run (the workflow's matrix): the checks once per device, each screens part per device and mode. */
export function plan({scope = 'full', devices: which = 'both', modes: when = 'both', filter = ''} = {}) {
  if (!scopes[scope]) throw new Error(`scope is ${Object.keys(scopes).join(', ')}`);
  const deviceList = which === 'both' ? devices : [which];
  const modeList = when === 'both' ? modes : [when];
  if (!deviceList.every(item => devices.includes(item))) throw new Error('devices is both, phone or tablet');
  if (!modeList.every(item => modes.includes(item))) throw new Error('modes is both, day or night');
  const jobs = [];
  for (const part of scopes[scope]) {
    for (const device of deviceList) {
      // The checks walk by day (their night step is part of them); a screens part walks one mode.
      for (const mode of part === 'checks' ? ['day'] : modeList) {
        jobs.push({name: `${part} ${device}${part === 'checks' ? '' : ` ${mode}`}`, part, device, mode, minutes: partMinutes[part],
          filter: part === 'checks' ? '' : filter});
      }
    }
  }
  return jobs;
}

/** One listed screen that the run does not capture, as a row of screens.json. */
export function staticRow(entry, device, mode) {
  return row(entry, device, mode, {status: 'unreached', kind: entry.kind, reason: entry.unreached});
}

/** A row of screens.json for an entry, a device and a mode. */
export function row(entry, device, mode, fields = {}) {
  const frame = entry.frames?.[device] ?? null;
  return {id: entry.id, name: entry.name, area: entry.area, device, mode, family: entry.family ?? null, frame,
    compare: frame ? `v12/png/${mode}/${frame}.png` : null, ...fields};
}

/** Every capture a set of jobs should report: the catalogue entries of each job's part, device and mode. */
export function expectedRows(doc, jobs) {
  const rows = [];
  const seen = new Set();
  for (const job of jobs.filter(item => item.part !== 'checks')) {
    for (const entry of select(doc, job)) {
      const key = `${entry.id}|${job.device}|${job.mode}`;
      if (seen.has(key)) continue;
      seen.add(key);
      rows.push(row(entry, job.device, job.mode, {status: 'unreached', kind: 'not-run', job: job.name,
        reason: `the ${job.name} job left no result for it (the job failed, was cancelled or ran out of time)`}));
    }
  }
  return rows;
}

const findingCount = item => (item.findings ?? []).reduce((sum, finding) => sum + (finding.count ?? 0), 0);

/** The counts the summary gives: reached, unreached (and why), with a frame and without, discovered, findings. */
export function summarise(rows) {
  const listed = rows.filter(item => !item.discovered);
  const discovered = rows.filter(item => item.discovered);
  const reached = listed.filter(item => item.status === 'reached');
  const unreached = listed.filter(item => item.status !== 'reached');
  const count = (list, key) => list.reduce((map, item) => ({...map, [item[key] ?? 'none']: (map[item[key] ?? 'none'] ?? 0) + 1}), {});
  const rules = {};
  for (const item of rows) {
    for (const finding of item.findings ?? []) rules[finding.rule] = (rules[finding.rule] ?? 0) + 1;
  }
  const ids = new Set(listed.map(item => item.id));
  const reachedIds = new Set(reached.map(item => item.id));
  return {
    screens: ids.size,
    screensReached: reachedIds.size,
    screensUnreached: [...ids].filter(id => !reachedIds.has(id)).length,
    captures: listed.length,
    reached: reached.length,
    unreached: unreached.length,
    withFrame: listed.filter(item => item.frame).length,
    withoutFrame: listed.filter(item => !item.frame).length,
    reachedWithFrame: reached.filter(item => item.frame).length,
    reachedWithoutFrame: reached.filter(item => !item.frame).length,
    unreachedWithFrame: unreached.filter(item => item.frame).length,
    unreachedWithoutFrame: unreached.filter(item => !item.frame).length,
    unreachedBy: count(unreached, 'kind'),
    blank: rows.filter(item => item.shot === 'blank').length,
    secure: rows.filter(item => item.shot === 'secure').length,
    discovered: discovered.length,
    discoveredReached: discovered.filter(item => item.status === 'reached').length,
    withFindings: rows.filter(item => findingCount(item) > 0).length,
    findings: rules,
  };
}

/**
 * The screens an earlier attempt of a job reached (its screens.json, WALK_DONE), as `id|mode`: a second attempt leaves
 * them out. A screen it reached but stopped looking inside (`explored: false`) is walked again, and so is a capture of
 * something no entry names (it is found again from its screen).
 */
export function walkedBefore(done) {
  return new Set((done?.screens ?? []).filter(item => item.status === 'reached' && !item.discovered && item.explored !== false)
    .map(item => `${item.id}|${item.mode}`));
}

/** Merge the jobs' screens.json files: the rows they wrote, and a not-run row for each capture none of them wrote. */
export function merge(doc, jobs, results) {
  const rows = new Map(expectedRows(doc, jobs).map(item => [`${item.id}|${item.device}|${item.mode}`, item]));
  const extra = new Map();
  const routes = new Set();
  const meta = [];
  for (const result of results) {
    meta.push({part: result.part, device: result.device, mode: result.mode, web: result.web ?? null, kit: result.kit ?? null,
      startedAt: result.startedAt, finishedAt: result.finishedAt, file: result.file});
    for (const route of result.routes ?? []) routes.add(route);
    for (const found of result.screens ?? []) {
      // `source`: the screens.json the row came from; its png and xml are in that file's folder.
      const item = result.file && !found.source ? {...found, source: result.file} : found;
      const key = `${item.id}|${item.device}|${item.mode}`;
      const into = item.discovered ? extra : rows;
      // A reached capture wins over another job's or attempt's unreached one (the same screen in two parts, or a
      // screen walked again after the emulator was gone).
      if (!into.has(key) || into.get(key).status !== 'reached') into.set(key, item);
    }
  }
  const all = [...rows.values(), ...extra.values()];
  const appRoutes = doc.routes ?? [];
  // Only a job that walked every web screen (the web part, or all screens, with no filter) shows which routes the walk
  // reaches; a browser or native part alone reaches none of them.
  const walkedWeb = results.some(result => ['web', 'screens', 'full'].includes(result.part) && !result.filter);
  const missing = walkedWeb ? appRoutes.filter(pattern => {
    if (pattern === '*') return ![...routes].some(route => !appRoutes.filter(item => item !== '*').some(other => routeRegex(other).test(route)));
    return ![...routes].some(route => routeRegex(pattern).test(route));
  }) : null;
  return {jobs: meta, summary: summarise(all), routes: {reached: [...routes].sort(), appRoutesNotReached: missing}, screens: all};
}

const cell = value => String(value ?? '').replace(/\|/g, '/').replace(/\n/g, ' ');

/**
 * The run's summary in Markdown: the counts, every unreached screen with its reason, the findings by rule and the
 * captures with findings (at most `findingRows`: a job summary on GitHub holds 1 MB; screens.json has them all).
 */
export function summaryMarkdown(merged, {title = 'Phone walk screens', findingRows = 300} = {}) {
  const s = merged.summary;
  const lines = [`## ${title}`, '',
    `${s.screens} screens of walk/screens.json in this run, on ${[...new Set(merged.screens.map(item => `${item.device} ${item.mode}`))].length} ` +
    `device and mode pairs: ${s.captures} captures.`, '',
    '| | With a v12 frame | Without | All |', '| --- | --- | --- | --- |',
    `| Reached | ${s.reachedWithFrame} | ${s.reachedWithoutFrame} | ${s.reached} |`,
    `| Unreached | ${s.unreachedWithFrame} | ${s.unreachedWithoutFrame} | ${s.unreached} |`,
    `| All | ${s.withFrame} | ${s.withoutFrame} | ${s.captures} |`, '',
    `Screens reached at least once: ${s.screensReached} of ${s.screens}. Unreached captures by reason: ` +
    `${Object.entries(s.unreachedBy).map(([kind, count]) => `${kind} ${count}`).join(', ') || 'none'}. ` +
    `Discovered by the crawl and the menus: ${s.discoveredReached} captured of ${s.discovered}. ` +
    `Blank screenshots: ${s.blank}; secure (black by design): ${s.secure}.`, ''];
  if (merged.routes?.appRoutesNotReached) {
    const missing = merged.routes.appRoutesNotReached;
    lines.push(`App.tsx routes reached: ${missing.length ? `all but ${missing.join(', ')}` : 'all'}.`, '');
  } else if (merged.routes) {
    lines.push('App.tsx routes: not counted, as no job of this run walked the web screens in full.', '');
  }
  // A job that failed, was cancelled or ran out of time before writing its screens leaves them not-run: each such job
  // once here, with its count, and by job in the table.
  const silent = new Map();
  for (const entry of merged.screens.filter(item => item.kind === 'not-run' && item.job)) {
    silent.set(entry.job, (silent.get(entry.job) ?? 0) + 1);
  }
  if (silent.size) {
    lines.push(`Captures their job left no result for (it failed, was cancelled or ran out of time first): ` +
      `${[...silent].map(([job, count]) => `${job} ${count}`).join(', ')}.`, '');
  }
  const byId = new Map();
  for (const item of merged.screens.filter(entry => entry.status !== 'reached' && !entry.discovered)) {
    const group = byId.get(item.id) ?? {item, where: [], reasons: new Set(), silent: []};
    group.where.push(`${item.device} ${item.mode}`);
    if (item.kind === 'not-run' && item.job) group.silent.push(item.job);
    else group.reasons.add(`${item.kind}: ${item.reason}`);
    byId.set(item.id, group);
  }
  lines.push(`### Unreached screens (${byId.size})`, '', '| Screen | Frame | Where | Why |', '| --- | --- | --- | --- |');
  for (const {item, where, reasons, silent: jobs} of byId.values()) {
    const why = [...reasons, ...(jobs.length ? [`not-run: no result from the ${jobs.join(', ')} job${jobs.length > 1 ? 's' : ''}`] : [])];
    lines.push(`| ${cell(`${item.id}: ${item.name}`)} | ${cell(item.family ?? '')} | ${cell(where.join(', '))} | ${cell(why.join('; '))} |`);
  }
  const rules = Object.entries(s.findings).sort((a, b) => b[1] - a[1]);
  lines.push('', `### Layout findings (${s.withFindings} captures with at least one)`, '');
  if (rules.length) {
    lines.push('| Rule | Captures |', '| --- | --- |', ...rules.map(([rule, count]) => `| ${rule} | ${count} |`), '',
      '| Screen | Device, mode | Findings |', '| --- | --- | --- |');
    const withFindings = merged.screens.filter(entry => (entry.findings ?? []).length);
    for (const item of withFindings.slice(0, findingRows)) {
      lines.push(`| ${cell(item.id)} | ${item.device} ${item.mode} | ${cell(item.findings.map(finding =>
        `${finding.rule} x${finding.count} (${(finding.examples ?? []).slice(0, 2).join('; ')})`).join('; '))} |`);
    }
    if (withFindings.length > findingRows) {
      lines.push('', `${withFindings.length - findingRows} more captures with findings are in screens.json (\`findings\`).`);
    }
  } else {
    lines.push('None.');
  }
  return `${lines.join('\n')}\n`;
}
