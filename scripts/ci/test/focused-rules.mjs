// SPDX-License-Identifier: MPL-2.0
// Run: node --test scripts/ci/test/focused-rules.mjs
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { parseFocused, parseChain, evaluateFocused } from '../focused.mjs';
import { HEAD, eligible, samples, artifact, evidence, compare } from '../a35-order.mjs';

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

const repo = 'Mymayankyadav/lemma-android';
const base = '93424fb588f4892586b9e72662dbe7011165149a';
const mini = 'MiniKitInstrumentation';
const v12 = 'A35MiniV12Instrumentation';
const pair = [mini, v12].join(',');
const digest = '8abcefaab8ce249fe183bc32c4982518acf47ad35b3d10205224f03e2f42c2f0';

test('A35 diagnostics require the same open PR, failed chain, gate and ordered selection', () => {
  const head = { ref: 'task/A35-mini-browser', sha: HEAD, repo: { full_name: repo } };
  const target = { ref: 'integration/lemma-android', sha: base, repo: { full_name: repo } };
  const pr = { number: 68, state: 'open', draft: false, head, base: target, labels: [], body: `Focused tests: ${mini}, ${v12}` };
  const gate = { id: 1, name: 'gate', status: 'completed', conclusion: 'success' };
  const red = { context: 'browser-device-focused', state: 'failure', target_url: `https://github.com/${repo}/actions/runs/50306462787` };
  const ok = (changes, checks = [gate], statuses = [red]) => eligible({ ...pr, ...changes }, checks, statuses);
  assert.equal(ok({}), true);
  for (const change of [
    { number: 69 }, { state: 'closed' }, { draft: true }, { labels: [{ name: 'hold' }] },
    { head: { ...head, repo: null } }, { head: { ...head, ref: 'other' } }, { head: { ...head, sha: H } },
    { base: { ...target, ref: 'main' } }, { base: { ...target, sha: H } }, { base: { ...target, repo: { full_name: 'fork' } } },
    { body: '' }, { body: `Focused tests: ${mini}` }, { body: `Focused tests: ${v12},${mini}` },
  ]) assert.equal(ok(change), false);
  assert.equal(Boolean(ok({}, [])), false);
  for (const newer of [{ status: 'queued' }, { conclusion: 'failure' }, { name: 'pr-gate', conclusion: 'failure' }]) {
    assert.equal(ok({}, [gate, { ...gate, id: 2, ...newer }]), false);
  }
  for (const statuses of [[], [{ ...red, context: 'browser-device' }], [{ ...red, state: 'pending' }, red],
    [{ ...red, target_url: 'other' }], [{ ...red, state: 'success' }]]) assert.equal(ok({}, [gate], statuses), false);
});

test('A35 makes 36 separate legs and artifact names, with each list in every mode three times', () => {
  const cases = samples();
  assert.equal(cases.length, 36);
  assert.equal(new Set(cases.map(artifact)).size, cases.length);
  for (const device of ['phone', 'tablet']) for (const mode of ['day', 'night']) {
    const legs = cases.filter(c => c.device === device && c.mode === mode && c.shard === 0);
    assert.deepEqual(legs.map(c => c.tests), [mini, mini, mini, v12, v12, v12, pair, pair, pair]);
  }
});

const leg = (tests, exit = 0) => `shard=0\ncount=1\noffset=0\nsharded=false\nsuite=true\nsuite_status=${exit}\nexit=${exit}\ntests=${tests}\n`;
function lines(tests, failed) {
  const names = tests.split(',');
  return [`focus selected=${names.length} total=16 digest=${digest} steps=${tests}`,
    ...names.map(s => s === failed ? `fail index=0 step=${s}` : `pass index=0 step=${s} ms=8`)]
    .map(line => `12-18 13:44:55.540  2286  2301 W LemmaShard: ${line}\n`).join('');
}

test('A35 preserves a failure followed by a pass and rejects missing, duplicated or reordered evidence', () => {
  const pairResult = (data, info = leg(pair)) => evidence({ tests: pair }, info, data);
  assert.deepEqual(pairResult(lines(pair)), ['PASS', 'PASS']);
  assert.deepEqual(pairResult(lines(pair, mini), leg(pair, 1)), ['FAIL', 'PASS']);
  const good = lines(pair);
  const [start, a, b] = good.trim().split('\n');
  for (const bad of [good + good, good.replace(digest, H), good.replace('selected=2', 'selected=1'),
    lines(pair, v12), [start, a].join('\n'), [start, b, a].join('\n'), [start, a, b, b].join('\n'),
    good.replace('pass index=0', 'pass index=1'), good + ' E LemmaShard: stop index=0 after=MiniKit\n']) {
    assert.throws(() => pairResult(bad));
  }
  for (const bad of [leg(mini), leg(pair, 1), leg(pair).replace('shard=0', 'shard=1'),
    leg(pair).replace('exit=0', 'exit=1')]) assert.throws(() => pairResult(good, bad));
});

test('A35 comparison continues through all 36 legs, tracking incomplete evidence apart from assertion failures', () => {
  const files = new Map();
  for (const c of samples()) {
    const path = `shards/${artifact(c)}/shard`;
    files.set(path + '/leg.txt', leg(c.tests));
    files.set(path + '/lines.txt', lines(c.tests));
  }
  const all = () => compare(path => files.get(path));
  assert.deepEqual([all().failed, all().incomplete], [0, 0]);
  const first = `shards/${artifact(samples()[0])}/shard`;
  files.delete(first + '/lines.txt');
  const last = `shards/${artifact(samples().at(-1))}/shard`;
  files.set(last + '/leg.txt', leg(pair, 1));
  files.set(last + '/lines.txt', lines(pair, mini));
  const result = all();
  assert.deepEqual([result.failed, result.incomplete, result.rows.length], [1, 1, 38]);
  assert.match(result.rows[2], /INCOMPLETE/);
  assert.match(result.rows.at(-1), /FAIL \| PASS/);
});
