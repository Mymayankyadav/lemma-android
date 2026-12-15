// walk/screens/catalogue.mjs and walk/screens.json (VP00 round 2): the catalogue is usable, reaches every route of
// core's App.tsx, and a run's jobs and results count as the summary says. Run: node --test walk/test/*.test.mjs
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import test from 'node:test';
import {catalogueProblems, entryProblems, expectedRows, merge, nativeEvidenceProblems, plan, routeRegex, row, select, staticRow, summarise,
  summaryMarkdown, uncoveredRoutes, walkedBefore} from '../screens/catalogue.mjs';

const doc = JSON.parse(readFileSync(new URL('../screens.json', import.meta.url), 'utf8'));
const web = {id: 'a-screen', area: 'web', name: 'A screen', open: {route: '/review'}};

test('walk/screens.json is usable as it stands', () => {
  assert.deepEqual(catalogueProblems(doc), []);
  assert.ok(doc.screens.length >= 400, `${doc.screens.length} screens`);
});

test('each v12 frame family is one screen, and each frame names its device', () => {
  const families = doc.screens.map(entry => entry.family).filter(Boolean);
  assert.equal(new Set(families).size, families.length);
  for (const entry of doc.screens) {
    if (entry.frames?.phone) assert.match(entry.frames.phone, /-phone$/);
    if (entry.frames?.tablet) assert.match(entry.frames.tablet, /-ipad$/);
  }
});

test('every unreached screen says why, and every reachable one opens', () => {
  for (const entry of doc.screens) {
    if (entry.unreached !== undefined) assert.ok(entry.unreached.length > 20 && entry.kind, entry.id);
    else assert.ok(entry.open, entry.id);
  }
});

test('entryProblems names what is wrong with an entry', () => {
  assert.deepEqual(entryProblems(web), []);
  const problems = entry => entryProblems(entry).join('\n');
  assert.match(problems({...web, id: 'Bad Id'}), /lower case/);
  assert.match(problems({...web, id: 'a--b'}), /kept for screens the walk discovers/);
  assert.match(problems({...web, colour: 'red'}), /unknown field colour/);
  assert.match(problems({...web, open: {view: 'https://example.com'}}), /web screen opens with nav or route/);
  assert.match(problems({...web, steps: [{click: '('}]}), /not a valid click/);
  assert.match(problems({...web, steps: [{click: 'More', tap: 'More'}]}), /exactly one action/);
  assert.match(problems({...web, steps: [{click: 'More', in: 'sheet'}]}), /page, layer or auto/);
  assert.match(problems({...web, frames: {phone: 'today-ipad'}}), /not a phone frame/);
  assert.match(problems({id: 'x', area: 'web', name: 'X', unreached: 'because it is not there yet at all'}), /needs a kind/);
  assert.match(problems({id: 'x', area: 'web', name: 'X', unreached: 'because', kind: 'needs', open: {route: '/'}}), /has no open/);
  assert.match(problems({...web, crawl: 40}), /0 to 12/);
  assert.match(problems({...web, area: 'native', crawl: 2}), /crawl and tabs are for web screens/);
});

test('native evidence is a closed runner and ordered-marker descriptor, never a passed page result', () => {
  const evidence = {runner: 'a37-profiles', markers: ['A37-DONE-switch', 'A37-DONE-plus']};
  const entry = {...web, nativeEvidence: evidence};
  assert.deepEqual(nativeEvidenceProblems('check', evidence), []);
  assert.deepEqual(entryProblems(entry), []);
  for (const bad of [null, true, 'a37-profiles', [], {}, {runner: '../a37', markers: evidence.markers},
    {runner: 'A37', markers: evidence.markers}, {runner: evidence.runner, markers: []},
    {runner: evidence.runner, markers: 'A37-DONE-switch'}, {runner: evidence.runner, markers: ['']},
    {runner: evidence.runner, markers: [' A37-DONE-switch']}, {runner: evidence.runner, markers: ['A37-DONE-switch\nPASS']},
    {runner: evidence.runner, markers: ['A37-DONE-switch', 'A37-DONE-switch']}, {...evidence, passed: true}]) {
    assert.notEqual(nativeEvidenceProblems('check', bad).length, 0, JSON.stringify(bad));
    assert.notEqual(entryProblems({...web, nativeEvidence: bad}).length, 0, JSON.stringify(bad));
  }
  assert.match(entryProblems({id: 'x', area: 'web', name: 'X', kind: 'needs', unreached: 'not available',
    nativeEvidence: evidence}).join('\n'), /has no nativeEvidence/);
  const native = row(entry, 'phone', 'day', {status: 'native', runner: evidence.runner});
  assert.equal(summarise([native]).reached, 0);
  assert.deepEqual([...walkedBefore({screens: [native]})], []);
});

test('routeRegex reads App.tsx patterns', () => {
  assert.ok(routeRegex('/').test('/'));
  assert.ok(!routeRegex('/').test('/review'));
  assert.ok(routeRegex('/read/:book/:section?').test('/read/demo'));
  assert.ok(routeRegex('/read/:book/:section?').test('/read/demo/1'));
  assert.ok(!routeRegex('/read/:book/:section?').test('/read'));
  assert.ok(routeRegex('/money/*').test('/money'));
  assert.ok(routeRegex('/money/*').test('/money/accounts/3'));
  assert.ok(routeRegex('/p/:slug/cp/:code/tutor').test('/p/real-analysis/cp/CP4/tutor'));
  assert.ok(!routeRegex('/p/:slug/tutor').test('/p/real-analysis/cp/CP4/tutor'));
});

test('a route of App.tsx that no screen reaches is a problem', () => {
  assert.deepEqual(uncoveredRoutes(doc), []);
  const withoutNotFound = {...doc, screens: doc.screens.filter(entry => entry.id !== 'not-found' && entry.id !== 'money-walk-unknown-view')};
  assert.deepEqual(uncoveredRoutes(withoutNotFound), ['*']);
  const withoutFocus = {...doc, screens: doc.screens.filter(entry => !entry.id.startsWith('focus'))};
  assert.deepEqual(uncoveredRoutes(withoutFocus), ['/focus']);
  assert.match(catalogueProblems(withoutFocus).join('\n'), /no screen reaches the App.tsx route \/focus/);
});

test('plan splits a run into jobs that each fit their time limit', () => {
  const full = plan({});
  assert.equal(full.length, 2 + 3 * 2 * 2);
  assert.deepEqual(full.filter(job => job.part === 'checks').map(job => `${job.device} ${job.mode}`), ['phone day', 'tablet day']);
  assert.ok(full.every(job => job.minutes <= 180));
  assert.deepEqual(plan({scope: 'web', devices: 'tablet', modes: 'night'}).map(job => job.name), ['web tablet night']);
  assert.deepEqual(plan({scope: 'frames', devices: 'phone'}).map(job => job.name), ['frames phone day', 'frames phone night']);
  assert.throws(() => plan({scope: 'everything'}), /scope is/);
  assert.throws(() => plan({devices: 'watch'}), /devices is/);
});

test('select keeps a job to its part, its device and its filter', () => {
  const tabletOnly = doc.screens.find(entry => entry.devices?.length === 1 && entry.devices[0] === 'tablet');
  assert.ok(tabletOnly);
  assert.ok(!select(doc, {part: tabletOnly.area, device: 'phone'}).includes(tabletOnly));
  assert.ok(select(doc, {part: tabletOnly.area, device: 'tablet'}).includes(tabletOnly));
  assert.ok(select(doc, {part: 'frames', device: 'phone'}).every(entry => entry.frames?.phone));
  assert.deepEqual(select(doc, {part: 'web', device: 'phone', filter: 'today,focus-*'}).map(entry => entry.id),
    doc.screens.filter(entry => entry.area === 'web' && (entry.id === 'today' || entry.id.startsWith('focus-'))).map(entry => entry.id));
});

test('merge counts reached and unreached captures, with and without a frame, and fills in what no job wrote', () => {
  const small = {routes: ['/', '/review', '*'], screens: [
    {id: 'today', area: 'web', name: 'Today', family: 'today-after', frames: {phone: 'today-after-phone'}, open: {route: '/'}},
    {id: 'review', area: 'web', name: 'Review', open: {route: '/review'}},
    {id: 'gone', area: 'web', name: 'Gone', unreached: 'not in the app yet, nothing to capture', kind: 'no-screen'},
  ]};
  const jobs = plan({scope: 'web', devices: 'phone', modes: 'day'});
  assert.equal(expectedRows(small, jobs).length, 3);
  const [today, review, gone] = small.screens;
  const result = {part: 'web', device: 'phone', mode: 'day', routes: ['/', '/nowhere'], screens: [
    row(today, 'phone', 'day', {status: 'reached', png: 'screens/day/today.png', shot: 'ok',
      findings: [{rule: 'target-44', count: 2, examples: ['button "x": 30x30']}]}),
    staticRow(gone, 'phone', 'day'),
    {...row(today, 'phone', 'day', {status: 'reached', shot: 'ok'}), id: 'today--more', discovered: 'today', frame: null, compare: null},
  ]};
  const merged = merge(small, jobs, [result]);
  const s = merged.summary;
  assert.equal(s.captures, 3);
  assert.equal(s.reached, 1);
  assert.equal(s.unreached, 2);
  assert.equal(s.reachedWithFrame, 1);
  assert.equal(s.unreachedWithoutFrame, 2);
  assert.deepEqual(s.unreachedBy, {'no-screen': 1, 'not-run': 1});
  assert.equal(s.discovered, 1);
  assert.deepEqual(s.findings, {'target-44': 1});
  assert.equal(merged.screens.find(item => item.id === 'review').kind, 'not-run');
  assert.deepEqual(merged.routes.appRoutesNotReached, ['/review']);
  const md = summaryMarkdown(merged);
  assert.match(md, /\| Reached \| 1 \| 0 \| 1 \|/);
  assert.match(md, /\| Unreached \| 0 \| 2 \| 2 \|/);
  assert.match(md, /review: Review .*not-run: no result from the web phone day job/);
  assert.match(md, /Captures their job left no result for \(it failed, was cancelled or ran out of time first\): web phone day 1\./);
  assert.match(md, /gone: Gone .*no-screen: not in the app yet/);
  assert.match(md, /\| target-44 \| 1 \|/);
  assert.match(md, /App.tsx routes reached: all but \/review/);
});

test('App.tsx routes are only counted when a job walked the web screens in full', () => {
  const small = {routes: ['/', '/review'], screens: [{id: 'today', area: 'web', name: 'Today', open: {route: '/'}}]};
  const [today] = small.screens;
  const reached = row(today, 'phone', 'day', {status: 'reached'});
  const browserOnly = merge(small, plan({scope: 'browser', devices: 'phone', modes: 'day'}),
    [{part: 'browser', device: 'phone', mode: 'day', routes: [], screens: []}]);
  assert.equal(browserOnly.routes.appRoutesNotReached, null);
  assert.match(summaryMarkdown(browserOnly), /App.tsx routes: not counted, as no job of this run walked the web screens in full/);
  assert.doesNotMatch(summaryMarkdown(browserOnly), /App.tsx routes reached/);
  const filtered = merge(small, plan({scope: 'web', devices: 'phone', modes: 'day', filter: 'today'}),
    [{part: 'web', device: 'phone', mode: 'day', filter: 'today', routes: ['/'], screens: [reached]}]);
  assert.equal(filtered.routes.appRoutesNotReached, null);
  const walked = merge(small, plan({scope: 'web', devices: 'phone', modes: 'day'}),
    [{part: 'web', device: 'phone', mode: 'day', filter: '', routes: ['/'], screens: [reached]}]);
  assert.deepEqual(walked.routes.appRoutesNotReached, ['/review']);
});

test('a second attempt keeps what the first reached, walks again what it cut short, and the report says where rows are', () => {
  const small = {routes: ['/'], screens: [
    {id: 'menu', area: 'browser', name: 'Menu', open: {view: '{origin}/article.html'}, discover: 'menu'},
    {id: 'page', area: 'browser', name: 'Page', open: {view: '{origin}/article.html'}},
    {id: 'other', area: 'browser', name: 'Other', open: {view: '{origin}/index.html'}},
  ]};
  const [menu, page, other] = small.screens;
  const first = {part: 'browser', device: 'phone', mode: 'day', file: 'index-a/phone-walk-1/screens.json', screens: [
    row(menu, 'phone', 'day', {status: 'reached', explored: false}),
    {...row(menu, 'phone', 'day', {status: 'unreached', kind: 'device', reason: 'gone'}), id: 'menu--settings', discovered: 'menu'},
    row(page, 'phone', 'day', {status: 'reached'}),
    row(other, 'phone', 'day', {status: 'unreached', kind: 'device', reason: 'gone'}),
  ]};
  assert.deepEqual([...walkedBefore(first)], ['page|day']);
  assert.equal(walkedBefore(null).size, 0);
  const second = {part: 'browser', device: 'phone', mode: 'day', file: 'index-a/phone-walk-2/screens.json', screens: [
    row(menu, 'phone', 'day', {status: 'reached'}),
    {...row(menu, 'phone', 'day', {status: 'reached'}), id: 'menu--settings', discovered: 'menu'},
    row(other, 'phone', 'day', {status: 'reached'}),
  ]};
  const merged = merge(small, plan({scope: 'browser', devices: 'phone', modes: 'day'}), [first, second]);
  assert.equal(merged.screens.filter(item => item.id === 'menu--settings').length, 1, 'one row per capture');
  assert.equal(merged.summary.discovered, 1);
  assert.equal(merged.summary.discoveredReached, 1);
  assert.equal(merged.summary.reached, 3);
  const source = id => merged.screens.find(item => item.id === id).source;
  assert.equal(source('page'), 'index-a/phone-walk-1/screens.json');
  assert.equal(source('other'), 'index-a/phone-walk-2/screens.json');
  assert.equal(source('menu--settings'), 'index-a/phone-walk-2/screens.json');
});

test('a reached capture wins over an unreached one of the same screen from another job', () => {
  const small = {routes: ['/'], screens: [{id: 'today', area: 'web', name: 'Today', open: {route: '/'}}]};
  const jobs = [...plan({scope: 'web', devices: 'phone', modes: 'day'}), ...plan({scope: 'frames', devices: 'phone', modes: 'day'})];
  const [today] = small.screens;
  const merged = merge(small, jobs, [
    {screens: [row(today, 'phone', 'day', {status: 'reached'})]},
    {screens: [row(today, 'phone', 'day', {status: 'unreached', kind: 'failed', reason: 'it timed out'})]},
  ]);
  assert.equal(summarise(merged.screens).reached, 1);
});
