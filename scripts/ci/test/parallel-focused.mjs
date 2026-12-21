// SPDX-License-Identifier: MPL-2.0
import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readFileSync, mkdtempSync, mkdirSync, writeFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { spawnSync } from 'node:child_process';
import { REPO } from '../lib.mjs';
import { parseFocused, evaluateFocused, handle } from '../focused.mjs';
import { selection, reservation, inspect, history, launch, confirmed, legacyStatus, FOCUSED } from '../parallel-focused.mjs';

const sha = 'a'.repeat(40), tests = 'Draft,BrowserEntryInstrumentation#links';
const pr = { number: 82, head: { sha }, body: 'Task: A37\nFocused tests: Draft, BrowserEntryInstrumentation#links' };
const select = p => selection(p, parseFocused(p.body)?.tests);
const selected = select(pr);
const creator = { login: 'github-actions[bot]' };
const url = id => `https://github.com/${REPO}/actions/runs/${id}`;
const hash = text => createHash('sha256').update(text).digest('hex');
const ctx = focused => ({ repo: REPO, defaultBranch: 'main', checks: { gate: 'success' }, focused,
  pr: { ...pr, state: 'open', baseRef: 'main', headRepo: REPO, headSha: sha } });

function rig() {
  const rows = [], launches = [], runs = new Map();
  let index = 100;
  function put(body) {
    const row = { id: ++index, creator, ...body };
    rows.unshift(row);
    return row;
  }
  const post = async (method, path, body) => {
    assert.equal(method, 'POST');
    if (path.endsWith('/statuses/' + sha)) return put(body);
    assert.ok(path.endsWith('/actions/workflows/browser-device.yml/dispatches'));
    launches.push(body.inputs);
  };
  function finish(n, success = true, id = n + 800, gen = 400, names = tests) {
    const context = `${FOCUSED}/82/${gen}/${n}`;
    const base = { context, target_url: url(id), description: hash(names) };
    runs.set(String(id), { id, actor: creator, path: '.github/workflows/browser-device.yml', workflow_id: 455331072,
      event: 'workflow_dispatch', head_branch: 'main', status: 'completed', conclusion: success ? 'success' : 'failure',
      repository: { full_name: REPO }, display_title: `focus-82-${sha}-p${n}.${gen}`, run_attempt: 1 });
    put({ ...base, state: 'pending' });
    return put({ ...base, state: success ? 'success' : 'failure' });
  }
  runs.set('55', { id: 55, actor: creator, path: '.github/workflows/browser-device.yml', workflow_id: 455331072,
    event: 'workflow_dispatch', head_branch: 'main', status: 'completed', conclusion: 'success',
    repository: { full_name: REPO }, display_title: 'browser-device', run_attempt: 1 });
  const read = async (m, p) => runs.get(p.split('/').at(-1));
  const evidence = () => inspect(reservation(rows, selected), rows, read);
  const start = (id = 400, request = post) => launch(selected, [...rows], 'main', id, request);
  return { rows, launches, start, post, finish, put, read, runs, evidence };
}

test('all three independent slots start before any dispatch response, and no second wake repeats one', async () => {
  const r = rig(), release = [];
  const start = r.start(400, async (...args) => {
    await r.post(...args);
    if (args[1].endsWith('/dispatches')) await new Promise(resolve => release.push(resolve));
  });
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(release.length, 3);
  assert.deepEqual(evaluateFocused(ctx(null)).slots, [1, 2, 3]);
  assert.deepEqual(r.launches, [1, 2, 3].map(n => ({ sha, tests, pr: '82', chain: 'p' + n + '.400',
    devices: 'both', modes: 'both', runners: 'none', suite: true, journey: 'none', shard_offset: '0' })));
  for (const done of release) done();
  await start;
  await r.start(401);
  assert.equal(r.launches.length, 3);
});

test('every completion order needs three distinct children and exact terminal proof before full or merge', async () => {
  for (const order of ['123','132','213','231','312','321']) {
    const r = rig();
    await r.start();
    for (const n of order) {
      assert.equal((await r.evidence()).state, 'pending');
      r.finish(+n);
    }
    const result = await r.evidence();
    assert.deepEqual(result, { context: FOCUSED, state: 'success', description: '3 of 3 passed', target_url: url(803) });
    assert.equal(await confirmed(pr, tests, r.rows, r.read), null);
    const written = r.put(result);
    assert.equal(await confirmed(pr, tests, r.rows, r.read), written);
    assert.equal(evaluateFocused(ctx(written)).action, 'full');
    assert.equal(evaluateFocused({ ...ctx(written), pr: { ...ctx(written).pr, baseRef: 'integration/app' } }).action, 'none');
    assert.equal(evaluateFocused({ ...ctx(written), e2e: { state: 'pending' } }).action, 'none');
  }
});

test('one failed completion stays red before and after the two other results and a later success', async () => {
  for (const n of [1, 2, 3]) {
    const r = rig();
    await r.start();
    const failed = r.finish(n, false);
    assert.equal((await r.evidence()).state, 'failure');
    for (const i of [1,2,3]) if (i !== n) r.finish(i);
    r.put({ ...failed, id: 200, state: 'success' });
    const red = await r.evidence();
    assert.equal(red.state, 'failure');
    assert.equal(red.target_url, url(800 + n));
    assert.match(red.description, /^run [123] of 3 failed:/);
    assert.equal(evaluateFocused(ctx(red)).action, 'none');
  }
});

test('missing, repeated, cross-head, cross-line and foreign evidence never counts', async () => {
  for (const mutate of [
    r => r.rows.shift(), r => r.finish(2), r => r.finish(1, true, 802),
    r => { r.rows[0].creator = { login: 'someone' }; },
    r => { r.rows[1].description = hash('Other'); },
    r => { r.rows[0].target_url = url(801); },
    r => { r.rows[0].target_url = 'https://github.com/other/repo/actions/runs/803'; },
    r => { r.rows[0].description = hash('Draft'); },
    ...[{ run_attempt: 2 }, { workflow_id: 1 }, { head_branch: 'other' }, { path: '.github/workflows/another.yml' },
      { event: 'push' }, { actor: { login: 'owner' } }, { repository: { full_name: 'elsewhere/repo' } },
      { display_title: 'focus-82-' + 'b'.repeat(40) + '-p3.400' }, { display_title: 'focus-82-' + sha + '-p3.401' },
      { status: 'in_progress' }, { conclusion: 'cancelled' }, { id: 801 }].map(patch => r => Object.assign(r.runs.get('803'), patch)),
  ]) {
    const r = rig();
    await r.start(); r.finish(1); r.finish(2); r.finish(3);
    mutate(r);
    assert.notEqual((await r.evidence()).state, 'success');
  }
});

test('line edit while a serial run is in flight invalidates its later green result and forces a new generation', async () => {
  const r = rig();
  const serial = { state: 'success', context: FOCUSED, description: '3 of 3 passed', target_url: url(55) };
  for (const n of [1, 2]) {
    r.runs.set(String(n), { ...r.runs.get('55'), id: n });
    r.put({ context: FOCUSED, state: 'pending', description: n + ' of 3 passed', target_url: url(n) });
  }
  const legacy = r.put(serial);
  assert.equal(await confirmed(pr, tests, r.rows, r.read), legacy);
  r.put({ state: 'success', context: 'focused-line-changed/82', description: 'edited' });
  r.put(serial);
  assert.equal(reservation(r.rows, selected).changed, true);
  assert.equal(await confirmed(pr, tests, r.rows, r.read), null);
  await r.start(); r.finish(1); r.finish(2);
  r.put(serial);
  assert.equal(await confirmed(pr, tests, r.rows, r.read), null);
  assert.equal((await r.evidence()).state, 'pending');
  r.finish(3);
  r.put(await r.evidence());
  assert.ok(await confirmed({ ...pr, body: pr.body + '\nmore text' }, tests, r.rows, r.read));
  for (const next of [{ ...pr, number: 83 }, { ...pr, head: { sha: 'b'.repeat(40) } },
    { ...pr, body: pr.body.replace(', ', ',') }, { ...pr, body: 'Focused tests: Other' }]) {
    assert.equal(await confirmed(next, parseFocused(next.body)?.tests, r.rows, r.read), null);
  }
  const next = select({ ...pr, body: 'Focused tests: Other' });
  await launch(next, [...r.rows], 'main', 401, r.post);
  assert.deepEqual(r.launches.slice(3).map(l => [l.chain, l.tests]), [['p1.401','Other'],['p2.401','Other'],['p3.401','Other']]);
  assert.equal(await confirmed(pr, tests, r.rows, r.read), null);
  assert.ok(parseFocused(pr.body + '\nFocused tests: More').problem);
});

test('recover only a missing claim or explicit dispatch refusal, never an ambiguous request', async () => {
  for (const fault of ['missing', 'refused', 'ambiguous']) {
    const r = rig();
    await assert.rejects(r.start(400, async (...args) => {
      const body = args[2];
      if (fault === 'missing' && body.context?.endsWith('/2')) throw Error('claim failed');
      if (fault === 'refused' && body.inputs?.chain === 'p2.400') throw Object.assign(Error('refused'), { status: 422 });
      await r.post(...args);
      if (fault === 'ambiguous' && body.inputs?.chain === 'p2.400') throw Error('timeout');
    }));
    await r.start(401); await r.start(402);
    assert.deepEqual(r.launches.map(l => l.chain).sort(), ['p1.400','p2.400','p3.400']);
    r.finish(1); r.finish(2); r.finish(3);
    assert.equal((await r.evidence()).state, 'success');
  }
});

test('terminal report can precede workflow completion, reread within a fixed bound', async () => {
  const r = rig(); await r.start(); r.finish(1); r.finish(2); r.finish(3);
  r.runs.get('803').status = 'in_progress';
  let waits = 0;
  const b = reservation(r.rows, selected);
  assert.equal((await inspect(b, r.rows, r.read, async () => { waits++; })).state, 'pending');
  assert.equal(waits, 12);
  assert.equal((await inspect(b, r.rows, r.read, async () => { r.runs.get('803').status = 'completed'; })).state, 'success');
});

test('status history preserves an older failure beyond the first page', async () => {
  const data = Array.from({ length: 100 }, (_, i) => ({ id: 101 - i }));
  const rows = await history(sha, async (m, p) => p.endsWith('page=1') ? data : [{ id: 2 }, { id: 1, state: 'failure' }]);
  assert.equal(rows.length, 101);
  assert.equal(rows.at(-1).state, 'failure');
  await assert.rejects(history(sha, async () => data), /incomplete/);
  await assert.rejects(history(sha, async (m, p) => p.endsWith('page=1') ? data : [{ id: 2, state: 'failure' }]), /ambiguous/);
});

const yml = name => readFileSync(new URL('../../../.github/workflows/' + name + '.yml', import.meta.url), 'utf8');
function block(source, label) {
  const at = source.indexOf(label);
  const start = source.indexOf('        run: |\n', at);
  assert.ok(at !== -1 && start !== -1);
  const lines = source.slice(start + 15).split('\n');
  const end = lines.findIndex(l => l && !l.startsWith('          '));
  return lines.slice(0, end < 0 ? lines.length : end).map(l => l.slice(10)).join('\n');
}
test('actual shell emits isolated receipts and rejects an incomplete device matrix and malformed slot', t => {
  assert.match(yml('pr-gate'), /^        run: node --test scripts\/ci\/test\/\*\.mjs$/m);
  const wf = yml('browser-device');
  const dir = mkdtempSync(join(tmpdir(), 'parallel-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const run = (step, env) => spawnSync('bash', ['-e', '-o', 'pipefail', '-c',
    'gh() { printf "%s\\n" "$*"; }\n' + block(wf, step)], { cwd: dir, encoding: 'utf8', env: {
      ...process.env, SHA: sha, PR: '82', STATUS_CONTEXT: FOCUSED, URL: url(803), CHAIN: 'p3.400',
      TESTS: tests, SHAPE: 'both/both/none/none/true/0', GITHUB_REF: 'refs/heads/main', GITHUB_RUN_ATTEMPT: '1',
      PLAN: 'success', DEVICE: 'success', RESULT: 'success', ...env } });
  const start = 'Mark the run as started', end = 'Post the result on the PR';
  for (const step of [start, end]) {
    const r = run(step);
    assert.equal(r.status, 0, r.stderr);
    assert.ok(r.stdout.includes('context=' + FOCUSED + '/82/400/3'));
    assert.ok(r.stdout.includes('description=' + hash(tests)));
  }
  assert.notEqual(run(start, { SHAPE: 'phone/day/none/none/true/0' }).status, 0);
  assert.notEqual(run(start, { CHAIN: 'p9.400' }).status, 0);
  for (const bad of [{ RESULT: 'failure' }, { DEVICE: 'skipped' }, { PLAN: 'failure' }, { GITHUB_RUN_ATTEMPT: '2' }]) {
    assert.match(run(end, bad).stdout, /state=failure/);
  }
  assert.match(wf, /group: .*tests-\{0\}.*github.run_id/);
  assert.match(wf, /fail-fast: false/);
  assert.match(yml('focused-device'), /cancel-in-progress: false/);
});

test('the actual aggregate rejects missing, repeated, unrequested or failed named tests', t => {
  const root = mkdtempSync(join(tmpdir(), 'aggregate-'));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const stages = ['phone-day', 'phone-night', 'tablet-day', 'tablet-night'].map(key => {
    const stage = join(root, 'shards', 'browser-device-' + key + '-none-' + sha + '-shard0', 'shard');
    mkdirSync(stage, { recursive: true });
    writeFileSync(join(stage, 'leg.txt'), 'shard=0\ncount=1\noffset=0\nsharded=false\nsuite=true\nexit=0\nsuite_status=0\ntests=' + tests + '\n');
    return stage;
  });
  const run = lines => {
    stages.forEach((stage, i) => writeFileSync(join(stage, 'lines.txt'), i === 3 ? lines : good));
    return spawnSync('bash', ['-e', '-c', block(yml('browser-device'), 'Check that every step and runner')], {
      cwd: root, encoding: 'utf8', env: { ...process.env, GITHUB_STEP_SUMMARY: join(root, 'summary'), SHA: sha, TESTS: tests,
        CHAIN: 'p3.400', LEGS: 'success', SUITE: 'true', DEVICES: '["phone","tablet"]', MODES: '["day","night"]', COUNT: '1', OFFSET: '0', JOURNEY: 'none' } });
  };
  const good = ' LemmaShard: focus selected=2 total=17 digest=' + 'f'.repeat(64) + ' steps=links,Draft\n' +
    ' LemmaShard: pass index=0 step=links ms=3\n LemmaShard: pass index=0 step=Draft ms=5\n';
  assert.equal(run(good).status, 0);
  for (const bad of [good.replace(/links/g, 'Other'), good.replace('pass index=0 step=links', 'missing'),
    good + ' LemmaShard: pass index=0 step=Draft ms=5\n', good + ' LemmaShard: fail index=0 step=Draft\n',
    good + ' LemmaShard: pass index=2 step=Draft ms=5\n', good + ' LemmaShard: fail index=1 step=Draft\n',
    good + ' LemmaShard: stop index=2 after=Draft failure\n', good.replace('digest=f', 'digest=e'),
    good.replace('total=17', 'total=1')]) {
    assert.notEqual(run(bad).status, 0);
  }
});

test('an independently verified failure wins over a sibling API outage, otherwise no credit', async () => {
  for (const success of [false, true]) {
    const r = rig(); await r.start(); r.finish(1, success); r.finish(2); r.finish(3);
    const unavailable = async (method, path) => {
      if (path.endsWith('/802')) throw Error('not available');
      return r.read(method, path);
    };
    const proof = inspect(reservation(r.rows, selected), r.rows, unavailable);
    if (success) await assert.rejects(proof, /not available/);
    else assert.equal((await proof).state, 'failure');
  }
});

test('actual edit trigger signals only focused-line changes and always invalidates before waking', t => {
  const dir = mkdtempSync(join(tmpdir(), 'edits-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const code = block(yml('focused-device'), 'Invalidate serial evidence');
  writeFileSync(join(dir, 'gh'), '#!/bin/sh\necho "$*" >>calls\n', { mode: 0o755 });
  const run = (before, after) => {
    writeFileSync(join(dir, 'calls'), '');
    const event = join(dir, 'event.json');
    writeFileSync(event, JSON.stringify({ changes: { body: { from: before } }, pull_request: { body: after } }));
    const r = spawnSync('bash', ['-e', '-c', code], { cwd: dir, encoding: 'utf8', env: {
      ...process.env, PATH: dir + ':' + process.env.PATH, GITHUB_EVENT_PATH: event, PR: '82', SHA: sha, BASE: 'main',
    } });
    assert.equal(r.status, 0, r.stderr);
    return readFileSync(join(dir, 'calls'), 'utf8').trim();
  };
  assert.equal(run(pr.body, pr.body + '\nnew evidence'), '');
  assert.equal(run(pr.body + '\n', (pr.body + '\n').replace(/\n/g, '\r\n')), '');
  for (const next of [pr.body.replace(', ', ','), pr.body.replace(', ', '\r, '), 'Focused tests: Other', 'Task: A37']) {
    const calls = run(pr.body, next).split('\n');
    assert.equal(calls.length, 2);
    assert.ok(calls[0].includes('statuses/' + sha) && calls[0].includes('focused-line-changed/82'));
    assert.ok(calls[1].includes('focused-device.yml/dispatches'));
  }
});

test('real coordinator handles edited line, late serial green, coalesced completions and a single full dispatch', async t => {
  const r = rig(), saved = { ...process.env };
  process.env.GITHUB_TOKEN = 'local-fixture';
  process.env.GITHUB_RUN_ID = '400';
  t.after(() => {
    for (const key of ['GITHUB_TOKEN', 'GITHUB_RUN_ID']) {
      if (saved[key] === undefined) delete process.env[key]; else process.env[key] = saved[key];
    }
  });
  const serial = () => r.put({ state: 'success', context: FOCUSED, description: '3 of 3 passed', target_url: url(55) });
  const snapshot = { ...pr, head: { ...pr.head, repo: { full_name: REPO } }, state: 'open', base: { ref: 'main' }, labels: [] };
  t.mock.method(globalThis, 'fetch', async (uri, init) => {
    const path = new URL(uri).pathname;
    let data = null;
    if (init.method === 'POST') await r.post('POST', path, JSON.parse(init.body));
    else if (path.endsWith('/pulls/82')) data = snapshot;
    else if (path.endsWith('/statuses')) data = r.rows;
    else if (path.endsWith('/check-runs')) data = { check_runs: [{ name: 'gate', status: 'completed', conclusion: 'success' }] };
    else if (path.includes('/actions/runs/')) data = await r.read('GET', path);
    else if (path === '/repos/' + REPO) data = { default_branch: 'main' };
    else throw Error('unexpected mock request ' + path);
    return new Response(JSON.stringify(data));
  });
  r.put({ state: 'pending', context: FOCUSED, description: 'run 2 of 3 running' });
  r.put({ state: 'success', context: 'focused-line-changed/82', description: 'edited' });
  serial();
  await handle(82);
  assert.equal(r.launches.length, 3);
  assert.ok(r.launches.every(input => input.tests === tests));
  serial();
  r.finish(3); r.finish(1);
  await handle(82);
  assert.equal(r.launches.length, 3);
  r.finish(2);
  assert.equal((await handle(82)).action, 'full');
  await handle(82);
  assert.equal(r.launches.length, 4);
  assert.deepEqual(r.launches.at(-1), { sha, pr: '82' });
});

test('green replacement list cannot erase an earlier owned red, even when it reports late', async () => {
  const changed = { ...pr, body: 'Focused tests: Other' }, next = select(changed);
  for (const when of ['early', 'late', 'unavailable', 'prior success']) {
    const r = rig();
    await r.start(); r.finish(1); r.finish(3);
    if (when === 'early') r.finish(2, false);
    await launch(next, [...r.rows], 'main', 401, r.post);
    const b = reservation(r.rows, next);
    for (const i of [1, 2, 3]) r.finish(i, true, 900 + i, 401, 'Other');
    if (when !== 'early') {
      assert.equal((await inspect(b, r.rows, r.read)).state, 'pending');
      r.finish(2, when !== 'late');
    }
    const ok = { state: 'success', context: FOCUSED, description: '3 of 3 passed', target_url: url(903) };
    r.put(ok);
    if (when === 'unavailable') {
      const read = (m, path) => path.endsWith('/802') ? Promise.reject(Error('offline')) : r.read(m, path);
      await assert.rejects(confirmed(changed, 'Other', r.rows, read), /offline/);
    } else if (when === 'prior success') {
      assert.equal((await confirmed(changed, 'Other', r.rows, r.read)).state, 'success');
    } else {
      const result = await inspect(b, r.rows, r.read);
      assert.equal(result.state, 'failure');
      assert.equal(result.target_url, url(802));
      assert.equal(await confirmed(changed, 'Other', r.rows, r.read), null);
      assert.equal(evaluateFocused(ctx(result)).action, 'none');
    }
  }
});

test('live pre-migration serial work must finish, legitimate failure survives, foreign status is ignored', async () => {
  const r = rig();
  r.put({ context: FOCUSED, state: 'pending', description: 'run 1 of 3 queued' });
  r.put({ context: FOCUSED, state: 'pending', description: 'run 1 of 3 running', target_url: url(55) });
  r.put({ context: 'focused-line-changed/82', state: 'success', description: 'edited' });
  await r.start(); r.finish(1); r.finish(2); r.finish(3);
  assert.equal((await r.evidence()).state, 'pending');
  const failed = { context: FOCUSED, state: 'failure', description: 'run 1 of 3 failed: browser device failure', target_url: url(55) };
  r.runs.get('55').conclusion = 'failure';
  r.put(failed);
  assert.deepEqual(await r.evidence(), failed);
  r.put({ state: 'success', context: FOCUSED, description: '3 of 3 passed', target_url: url(803) });
  assert.equal(await confirmed(pr, tests, r.rows, r.read), null);
  const safe = rig(); await safe.start(); safe.finish(1); safe.finish(2); safe.finish(3);
  safe.put({ ...failed, creator: { login: 'elsewhere' } });
  safe.put({ ...failed, context: FOCUSED + '/82/400/3', creator: { login: 'elsewhere' } });
  assert.equal((await safe.evidence()).state, 'success');
  safe.runs.get('55').repository = { full_name: 'someone/fork' };
  safe.put(failed);
  assert.equal((await safe.evidence()).state, 'success');
});

test('legacy green needs three real ordered completed runs and cannot erase an earlier failed restart', async () => {
  for (const mode of ['clean', 'foreign red', 'failed', 'active', 'unknown', 'same run', 'wrong order', 'last only', 'no URL']) {
    const r = rig();
    const record = (state, description, id, who = creator) =>
      r.put({ context: FOCUSED, state, description, target_url: id && url(id), creator: who });
    for (const n of [1, 2, 3, 4]) r.runs.set(String(n), { ...r.runs.get('55'), id: n });
    if (mode !== 'last only') {
      for (const n of mode === 'wrong order' ? [2, 1] : [1, 2]) record('pending', n + ' of 3 passed', mode === 'same run' ? 1 : n);
    }
    if (['failed', 'foreign red', 'active', 'unknown'].includes(mode)) {
      r.runs.get('3').conclusion = 'failure';
      const who = mode === 'foreign red' ? { login: 'foreign' } : creator;
      record('pending', 'run 3 of 3 running', 3, who);
      record('failure', 'run 3 of 3 failed: browser device failure, plan success', 3, who);
      if (mode === 'active') r.runs.get('3').status = 'in_progress';
      if (mode === 'unknown') r.runs.delete('3');
    }
    record('success', '3 of 3 passed', mode === 'no URL' ? null : 4);
    const verdict = await legacyStatus(r.rows, r.read);
    const green = ['clean', 'foreign red'].includes(mode);
    assert.equal(Boolean(await confirmed(pr, tests, r.rows, r.read)), green, mode);
    assert.equal(evaluateFocused(ctx(verdict)).action, green ? 'full' : 'none', mode);
    if (mode === 'failed') {
      assert.equal(verdict.state, 'failure');
      assert.equal(verdict.target_url, url(3));
      const partial = (method, path) => path.endsWith('/4') ? Promise.reject(Error('outage')) : r.read(method, path);
      assert.equal((await legacyStatus(r.rows, partial)).state, 'failure');
    }
  }
});


test('literal selection keeps interior carriage returns while normal CRLF lines keep their proof', async () => {
  const r = rig(); await r.start();
  for (const n of [1,2,3]) r.finish(n);
  r.put(await r.evidence());
  const lf = { ...pr, body: pr.body + '\nMore evidence\n' };
  const crlf = { ...lf, body: lf.body.replace(/\n/g, '\r\n') };
  const changed = { ...lf, body: lf.body.replace('Draft,', 'Draft\r,') };
  assert.deepEqual(parseFocused(changed.body), parseFocused(lf.body));
  assert.equal(select(crlf).key, select(lf).key);
  assert(await confirmed(crlf, tests, r.rows, r.read));
  assert.equal(await confirmed(changed, tests, r.rows, r.read), null);
  assert.notEqual(select(changed).key, select(lf).key);
  assert.equal(reservation(r.rows, select(changed)).changed, true);
});
