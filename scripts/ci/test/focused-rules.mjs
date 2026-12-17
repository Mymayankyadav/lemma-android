// SPDX-License-Identifier: MPL-2.0
// Run: node --test scripts/ci/test/focused-rules.mjs
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { parseFocused, parseChain, evaluateFocused } from '../focused.mjs';

const H = 'f'.repeat(40);
const at = (h, m = 0) => `2026-12-17T${String(h).padStart(2, '0')}:${String(m).padStart(2, '0')}:00Z`;
const BODY = 'Task: T1 · Agent: chat-2#k7q3\n\nFocused tests: BrowserStateInstrumentation, BrowserEntryInstrumentation#linksPreservePersonalTabs\n';
const ctx = (over = {}) => ({
  pr: { number: 20, body: BODY, draft: false, state: 'open', baseRef: 'main', headSha: H, headRepo: 'o/r', labels: [] },
  defaultBranch: 'main', repo: 'o/r', checks: { gate: 'success', 'pr-gate': 'skipped' }, focused: null, e2e: null,
  now: Date.parse(at(12)), ...over });
const st = (state, description, h = 11, m = 30) => ({ state, description, updated_at: at(h, m) });

test('parseFocused reads step names and ignores a missing or empty line', () => {
  assert.deepEqual(parseFocused(BODY), { tests: 'BrowserStateInstrumentation,BrowserEntryInstrumentation#linksPreservePersonalTabs', count: 2 });
  assert.deepEqual(parseFocused('Focused tests: `A32SearchInstrumentation`,\r\n'), { tests: 'A32SearchInstrumentation', count: 1 });
  assert.equal(parseFocused('no line here'), null);
  assert.equal(parseFocused('Focused tests:   '), null);
  assert.equal(parseFocused(null), null);
  assert.ok(parseFocused('Focused tests: A; rm -rf /').problem);
  assert.ok(parseFocused(`Focused tests: ${'A,'.repeat(300)}`).problem);
  assert.equal(parseFocused('Emulator tests: A'), null, 'only the Focused tests line counts');
});

test('parseChain reads every description the chain writes', () => {
  assert.deepEqual(parseChain('run 1 of 3 queued'), { run: 1, phase: 'queued', again: false });
  assert.deepEqual(parseChain('run 2 of 3 running (attempt 1)'), { run: 2, phase: 'running', again: false });
  assert.deepEqual(parseChain('run 2 of 3 queued again'), { run: 2, phase: 'queued', again: true });
  assert.deepEqual(parseChain('run 3 of 3 running again'), { run: 3, phase: 'running', again: true });
  assert.deepEqual(parseChain('2 of 3 passed'), { run: 2, phase: 'passed' });
  assert.deepEqual(parseChain('run 2 of 3 failed: browser device failure'), { run: 2, phase: 'failed' });
  assert.equal(parseChain('passed'), null);
});

test('no line, a bad line, a draft, a hold or another repository: nothing runs', () => {
  assert.equal(evaluateFocused(ctx({ pr: { ...ctx().pr, body: 'Task: T1' } })).action, 'none');
  assert.equal(evaluateFocused(ctx({ pr: { ...ctx().pr, body: 'Focused tests: A B; C' } })).action, 'none');
  assert.equal(evaluateFocused(ctx({ pr: { ...ctx().pr, draft: true } })).action, 'none');
  assert.equal(evaluateFocused(ctx({ pr: { ...ctx().pr, labels: ['hold'] } })).action, 'none');
  assert.equal(evaluateFocused(ctx({ pr: { ...ctx().pr, headRepo: 'fork/r' } })).action, 'none');
  assert.equal(evaluateFocused(ctx({ pr: { ...ctx().pr, state: 'closed' } })).action, 'none');
});

test('run 1 starts only once gate is green, and not after a failed pr-gate', () => {
  assert.equal(evaluateFocused(ctx({ checks: { gate: 'pending', 'pr-gate': 'missing' } })).action, 'none');
  assert.equal(evaluateFocused(ctx({ checks: { gate: 'failure', 'pr-gate': 'success' } })).action, 'none');
  assert.equal(evaluateFocused(ctx({ checks: { gate: 'success', 'pr-gate': 'failure' } })).action, 'none');
  for (const prGate of ['success', 'pending', 'skipped', 'missing']) {
    const r = evaluateFocused(ctx({ checks: { gate: 'success', 'pr-gate': prGate } }));
    assert.equal(r.action, 'focused', prGate);
    assert.equal(r.run, 1);
    assert.equal(r.again, false);
    assert.equal(r.tests, 'BrowserStateInstrumentation,BrowserEntryInstrumentation#linksPreservePersonalTabs');
  }
});

test('the chain runs 1, 2, 3 one after another, then the whole browser-device run', () => {
  assert.equal(evaluateFocused(ctx({ focused: st('pending', 'run 1 of 3 queued') })).action, 'none');
  assert.equal(evaluateFocused(ctx({ focused: st('pending', 'run 1 of 3 running') })).action, 'none');
  const two = evaluateFocused(ctx({ focused: st('pending', '1 of 3 passed') }));
  assert.deepEqual([two.action, two.run, two.again], ['focused', 2, false]);
  const three = evaluateFocused(ctx({ focused: st('pending', '2 of 3 passed') }));
  assert.deepEqual([three.action, three.run], ['focused', 3]);
  const full = evaluateFocused(ctx({ focused: st('success', '3 of 3 passed') }));
  assert.equal(full.action, 'full');
});

test('a failed focused run means no whole run on this head', () => {
  for (const d of ['run 1 of 3 failed: browser device failure', 'run 3 of 3 failed: browser device failure']) {
    const r = evaluateFocused(ctx({ focused: st('failure', d) }));
    assert.equal(r.action, 'none');
    assert.match(r.reasons[0], /no whole run/);
  }
});

test('once the full run has started, nothing more happens here', () => {
  assert.equal(evaluateFocused(ctx({ focused: st('success', '3 of 3 passed'), e2e: { state: 'pending' } })).action, 'none');
  assert.equal(evaluateFocused(ctx({ e2e: { state: 'success' } })).action, 'none', 'a whole run already on this head');
});

test('a run lost for over 3 hours is started again once', () => {
  const r = evaluateFocused(ctx({ focused: st('pending', 'run 2 of 3 running', 8, 30) }));
  assert.deepEqual([r.action, r.run, r.again], ['focused', 2, true]);
  assert.equal(evaluateFocused(ctx({ focused: st('pending', 'run 2 of 3 queued again', 8, 30) })).action, 'none');
  assert.equal(evaluateFocused(ctx({ focused: st('pending', 'run 2 of 3 running again', 8, 30) })).action, 'none');
  assert.equal(evaluateFocused(ctx({ focused: st('pending', 'run 2 of 3 running', 10, 0) })).action, 'none', 'not stale yet');
});

test('an unknown browser-device-focused description is left to Control', () => {
  assert.equal(evaluateFocused(ctx({ focused: st('pending', 'something else') })).action, 'none');
  assert.equal(evaluateFocused(ctx({ focused: st('success', '2 of 3 passed') })).action, 'none');
});

test('integration/* PRs get the three focused runs but never the full run (rules/integration-branches)', () => {
  const ic = (over = {}) => ctx({ pr: { ...ctx().pr, baseRef: 'integration/lemma-browser' }, ...over });
  assert.equal(evaluateFocused(ic({})).action, 'focused');
  assert.equal(evaluateFocused(ic({ focused: st('pending', '1 of 3 passed (attempt 1)') })).action, 'focused');
  const last = evaluateFocused(ic({ focused: st('success', '3 of 3 passed (attempt 1)') }));
  assert.equal(last.action, 'none');
  assert.match(last.reasons[0], /gets no full run/);
  assert.equal(evaluateFocused(ic({ focused: st('failure', 'run 2 of 3 failed: x (attempt 1)') })).action, 'none');
  assert.equal(evaluateFocused(ic({ pr: { ...ctx().pr, baseRef: 'dev' } })).action, 'none');
  assert.equal(evaluateFocused(ic({ pr: { ...ctx().pr, baseRef: 'integrations/x' } })).action, 'none');
});
test('main still starts the full run after three passes', () => {
  assert.equal(evaluateFocused(ctx({ focused: st('success', '3 of 3 passed (attempt 1)') })).action, 'full');
});
