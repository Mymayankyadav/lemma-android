// SPDX-License-Identifier: MPL-2.0
// Run: node --test scripts/ci/test/focused-rules.mjs
import { test } from 'node:test';
import { spawnSync } from 'node:child_process';
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, symlinkSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import assert from 'node:assert/strict';
import { parseFocused, parseChain, evaluateFocused, evaluatePreview, isStackedBase, stackFor, UNION_MAX } from '../focused.mjs';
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

test('an already-started serial chain can finish its remaining runs and full run', () => {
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

// Exercise the actual browser-device Bash on an isolated filesystem. Git can
// reach only our local repository, including on the cache-miss path.
const deviceYaml = readFileSync(new URL('../../../.github/workflows/browser-device.yml', import.meta.url), 'utf8');
const deviceSteps = deviceYaml.split(/^      - /m);
function block(marker) {
  const step = deviceSteps.filter(s => s.includes(marker));
  assert.equal(step.length, 1, marker);
  const body = step[0].split(/^        run: \|\n/m)[1];
  assert.ok(body, marker);
  return body.replace(/^          /gm, '');
}
const publicUrl = 'https://github.com/Mymayankyadav/lemma.git';
const kitUrl = 'https://github.com/Mymayankyadav/lemma-browser.git';
const androidUrl = 'https://github.com/Mymayankyadav/lemma-android';
const tcp = url => `fatal: unable to access '${url}/': Failed to connect to github.com port 443 after 13 ms: Could not connect to server\n`;
const unavailable = url => `fatal: unable to access '${url}/': The requested URL returned error: 503\n`;
const rpc = "error: RPC failed; HTTP 503 curl 22 The requested URL returned error: 503\nfatal: expected 'packfile'\n";
const authError = 'fatal: Authentication failed\n';
const pinnedFetch = ['-c', 'protocol.version=2', 'fetch', '--no-tags', '--prune', '--no-recurse-submodules', '--depth=1', 'origin', H];

function transfer(t) {
  const dir = mkdtempSync(join(tmpdir(), 'browser-transfer-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const file = name => join(dir, name);
  const read = name => readFileSync(file(name), 'utf8');
  const write = (name, body) => writeFileSync(file(name), body);
  mkdirSync(file('bin'));
  mkdirSync(file('app/browser'), { recursive: true });
  write('app/browser/kit.sha', H + '\n');
  for (const name of ['calls', 'out', 'env']) write(name, '');
  const env = {
    PATH: file('bin') + ':/usr/bin:/bin', HOME: dir, TMPDIR: dir, RUNNER_TEMP: dir, SHA: H,
    GITHUB_OUTPUT: file('out'), GITHUB_ENV: file('env'), LC_ALL: 'C',
    GIT_ALLOW_PROTOCOL: 'file', GIT_CONFIG_NOSYSTEM: '1', GIT_CONFIG_GLOBAL: '/dev/null',
    GIT_CONFIG_COUNT: '2', GIT_CONFIG_KEY_0: 'url.file://' + file('public') + '.insteadOf',
    GIT_CONFIG_VALUE_0: publicUrl,
    GIT_CONFIG_KEY_1: 'url.file://' + file('kit') + '.insteadOf', GIT_CONFIG_VALUE_1: kitUrl,
  };
  const exec = (tool, args, extra, input = '') => {
    const result = spawnSync(tool, args, {
      cwd: dir, encoding: 'utf8', timeout: 10000, env: { ...env, ...extra }, input,
    });
    assert.ifError(result.error);
    return result;
  };
  const run = (script, extra = {}) => exec('bash', ['-eo', 'pipefail', '-c', script], extra);
  const ok = (script, extra) => {
    const result = run(script, extra);
    assert.equal(result.status, 0, result.stderr);
    return result.stdout.trim();
  };
  // The fake transport records synthetic arguments only. All real Git in the
  // restore tests is restricted to file:// and an isolated HOME.
  const tool = (name, body) => writeFileSync(file('bin/' + name), '#!/bin/bash\nset -eu\n' + body, { mode: 0o755 });
  tool('sleep', 'echo "sleep $*" >> "$RUNNER_TEMP/calls"\n');
  tool('timeout', `
    [[ $1 == --verbose && $2 == --kill-after=5s && $3 == 45s && $4 == bash && $8 == "$REAL_GIT" ]]
    echo bounded >> "$RUNNER_TEMP/timers"
    if [[ -n \${WATCHDOG:-} ]]; then
      echo "timeout: sending signal TERM to command 'bash'" >&2
      exit 124
    fi
    exec /usr/bin/timeout "$@"
  `);
  tool('git', `
    echo "git $*" >> "$RUNNER_TEMP/calls"
    if [[ -n \${FORWARD:-} ]]; then
      printf '%s\\0' "$@"
      cat
      printf '%s' "$FORWARD" >&2
      exit 17
    fi
    if [[ -n \${REPLAY:-} ]]; then
      n=$(grep -c '^git ' "$RUNNER_TEMP/calls")
      cat "$RUNNER_TEMP/msg$n" >&2
      exit "$(cat "$RUNNER_TEMP/code$n")"
    fi
    if [[ -n \${READ_REF:-} && " $* " == *" rev-parse "* && \${!#} == "$READ_REF" ]]; then
      echo "$READ_VALUE"
      exit "$READ_CODE"
    fi
    exec /usr/bin/git "$@"
  `);
  ok(block('id: transfer'));
  const output = key => read('out').split('\n').find(line => line.startsWith(key + '='))?.slice(key.length + 1);
  env.REAL_GIT = output('git');
  env.TRANSFER_DIR = output('dir');
  assert.equal(env.REAL_GIT, file('bin/git'));
  assert.equal(output('path'), env.TRANSFER_DIR + ':' + env.PATH);
  const args = ['-C', file('stage'), 'fetch', '--no-tags', '--depth=1', publicUrl, H];
  const kitArgs = ['-C', file('kit-source'), 'fetch', '--no-tags', '--depth=1', kitUrl, H];
  const invoke = (argv, extra, input) => exec('git', argv, { PATH: output('path'), UPSTREAM: H, KIT: H, ...extra }, input);
  const calls = () => read('calls').trim().split('\n').filter(Boolean);
  function replay(argv, outcomes, launches = 1) {
    write('calls', '');
    outcomes.forEach(([code, msg], i) => {
      write('msg' + (i + 1), msg);
      write('code' + (i + 1), String(code));
    });
    const results = Array.from({ length: launches }, () => invoke(argv, { REPLAY: '1' }));
    assert.equal(results.map(r => r.stdout).join(''), '');
    assert.equal(results.map(r => r.stderr).join(''), outcomes.map(([, msg]) => msg).join(''));
    assert.deepEqual(calls().filter(s => !s.startsWith('sleep ')), outcomes.map(() => 'git ' + argv.join(' ')));
    return [results.map(r => r.status), calls().map(s => s.startsWith('sleep ') ? s : 'git')];
  }
  return { file, read, write, env, run, ok, output, args, kitArgs, invoke, calls, replay };
}

test('browser-device retries a pinned public fetch after TCP failures and stops immediately on success', t => {
  const { args, replay } = transfer(t);
  const error = [128, tcp(publicUrl)];
  const success = [0, 'From upstream\n'];
  assert.deepEqual(replay(args, [error, error, success]), [[0], ['git', 'sleep 10', 'git', 'sleep 30', 'git']]);
  assert.deepEqual(replay(args, [success]), [[0], ['git']]);
});

test('browser-device fails after three connection failures without checkout or a final sleep', t => {
  const { args, replay } = transfer(t);
  const error = [128, unavailable(publicUrl)];
  assert.deepEqual(replay(args, [error, error, error]), [[128], ['git', 'sleep 10', 'git', 'sleep 30', 'git']]);
});

test('browser-device immediately rejects auth, bad refs, other hosts or ports, mixed output and other exit codes', t => {
  const { args, replay } = transfer(t);
  for (const [argv, url] of [[args, publicUrl], [pinnedFetch, androidUrl]]) {
    for (const msg of [authError, 'fatal: remote error: not our ref\n', 'fatal: SSL certificate problem\n',
      tcp(url).replaceAll('github.com', 'example.invalid'), tcp(url).replace('443', '80'),
      unavailable(url).replace('503', '403'), tcp(url) + authError, rpc + authError]) {
      assert.deepEqual(replay(argv, [[128, msg]]), [[128], ['git']]);
    }
    assert.deepEqual(replay(argv, [[1, tcp(url)]]), [[1], ['git']]);
    assert.deepEqual(replay(argv, [[128, tcp(url)], [128, authError]]), [[128], ['git', 'sleep 10', 'git']]);
  }
});

test('checkout shares two network retries across its three built-in fetches, with a separate public budget', t => {
  const { args, replay } = transfer(t);
  const error = [128, unavailable(androidUrl)];
  assert.deepEqual(replay(pinnedFetch, [[128, rpc], error, error, error, error], 3),
    [[128, 128, 128], ['git', 'sleep 10', 'git', 'sleep 30', 'git', 'git', 'git']]);
  assert.deepEqual(replay(args, [[128, tcp(publicUrl)], [0, 'ok\n']]), [[0], ['git', 'sleep 10', 'git']]);
});

test('checkout preserves unrelated Git calls and retries a progress fetch only for the tested SHA', t => {
  const { invoke, replay, args } = transfer(t);
  const argv = ['config', '--get', 'probe with spaces', '', '*'];
  const result = invoke(argv, { FORWARD: 'probe' }, 'input');
  assert.equal(result.status, 17);
  assert.equal(result.stderr, 'probe');
  assert.equal(result.stdout, argv.join('\0') + '\0input');
  for (const other of [pinnedFetch.with(-1, base), pinnedFetch.with(-2, 'other'), [...pinnedFetch, 'extra'],
    [pinnedFetch.join(' ')], [args.join(' ')], args.with(-1, base), args.with(-2, androidUrl)]) {
    assert.deepEqual(replay(other, [[128, rpc]]), [[128], ['git']]);
  }
  const progress = pinnedFetch.toSpliced(6, 0, '--progress');
  assert.deepEqual(replay(progress, [[128, unavailable(androidUrl)], [0, 'ok\n']]), [[0], ['git', 'sleep 10', 'git']]);
});

function localWeb(t) {
  const x = transfer(t);
  const { read, file, run, ok, write } = x;
  mkdirSync(file('scripts'));
  ok(`
    git init --quiet --template='' public
    echo first > public/page
    git -C public add page
    git -C public -c user.name=Test -c user.email=test@example.invalid commit -qm first
    echo second > public/page
    git -C public -c user.name=Test -c user.email=test@example.invalid commit -qam second
  `);
  const pin = ok('git -C public rev-parse HEAD');
  const old = ok('git -C public rev-parse HEAD^');
  const stage = (extra = {}) => run(block('Prepare the pinned public web source'),
    { UPSTREAM: pin, CACHE_HIT: '', ...extra });
  const reset = () => {
    rmSync(file('stage'), { recursive: true, force: true });
    for (const name of ['calls', 'env']) write(name, '');
  };
  function assertReady() {
    assert.equal(read('env'), 'STAGE=' + file('stage') + '\n');
    assert.equal(read('stage/page'), 'second\n');
    assert.equal(read('stage/.git/HEAD').trim(), pin);
    assert.equal(ok('git -C stage rev-parse --is-shallow-repository'), 'true');
    assert.equal(ok('git -C stage status --porcelain'), '');
  }
  reset();
  return { ...x, pin, old, stage, reset, assertReady };
}

test('browser-device rejects invalid pins and mismatches before the Android overlay', t => {
  const { write, run, output, calls, pin, stage, reset, read } = localWeb(t);
  const checkWeb = (value, head) => {
    write('scripts/build-community-android.sh', 'upstream=' + value + '\n');
    return run(block('id: web\n'), { READ_REF: 'HEAD', READ_VALUE: head, READ_CODE: '0' });
  };
  for (const invalid of ['main', pin + '0', pin + '\nupstream=' + pin]) assert.notEqual(checkWeb(invalid, H).status, 0);
  assert.notEqual(checkWeb(pin, base).status, 0);
  assert.equal(output('sha'), undefined);
  assert.equal(checkWeb(pin, H).status, 0);
  assert.equal(output('sha'), pin);
  assert.equal(output('kit'), H);
  reset();
  assert.notEqual(stage({ UPSTREAM: 'main' }).status, 0);
  assert.deepEqual(calls(), []);
  for (const ref of ['FETCH_HEAD', 'HEAD']) {
    reset();
    assert.notEqual(stage({ READ_REF: ref, READ_VALUE: base, READ_CODE: '0' }).status, 0);
    assert.equal(read('env'), '');
  }
});

test('browser-device preserves rev-parse failure even with matching output', t => {
  const { write, run, pin, stage, reset, read } = localWeb(t);
  write('scripts/build-community-android.sh', 'upstream=' + pin + '\n');
  assert.equal(run(block('id: web\n'), { READ_REF: 'HEAD', READ_VALUE: H, READ_CODE: '128' }).status, 128);
  for (const ref of ['FETCH_HEAD', 'HEAD']) {
    reset();
    assert.equal(stage({ READ_REF: ref, READ_VALUE: pin, READ_CODE: '128' }).status, 128);
    assert.equal(read('env'), '');
  }
});

test('browser-device restores a pinned shallow pack offline without carrying workspace changes into it', t => {
  const { file, write, calls, stage, pin, reset, assertReady } = localWeb(t);
  const miss = stage();
  assert.equal(miss.status, 0, miss.stderr);
  assertReady();
  assert.deepEqual(calls().filter(line => line.includes(' fetch ')),
    [`git -C ${file('stage')} fetch --no-tags --depth=1 ${publicUrl} ${pin}`]);
  assert.equal(calls().filter(line => line.includes(' checkout ')).length, 1);
  write('stage/page', 'overlay');
  rmSync(file('public'), { recursive: true });
  reset();
  const hit = stage({ CACHE_HIT: 'true' });
  assert.equal(hit.status, 0, hit.stderr);
  assertReady();
  assert.equal(calls().some(line => line.includes(' fetch ')), false);
  assert.equal(calls().filter(line => line.includes(' checkout ')).length, 1);
  assert.equal(calls().some(line => line.includes(' rev-parse HEAD')), true);
});

test('a missing, corrupt or wrong-pin cache hit never stages the Android overlay or falls back to network', t => {
  const { write, calls, read, file, stage, old, reset } = localWeb(t);
  function rejected(extra = {}) {
    reset();
    assert.notEqual(stage({ CACHE_HIT: 'true', ...extra }).status, 0);
    assert.equal(read('env'), '');
    assert.equal(calls().some(line => line.includes(' fetch ')), false);
  }
  rejected();
  write('lemma-web.pack', 'corrupt');
  rejected();
  reset();
  assert.equal(stage().status, 0);
  rejected({ UPSTREAM: old });
  rejected({ READ_REF: 'HEAD', READ_VALUE: base, READ_CODE: '0' });
  const pack = file('lemma-web.pack');
  write('other.pack', readFileSync(pack));
  rmSync(pack);
  symlinkSync(file('other.pack'), pack);
  rejected();
});

test('checkout alone gets a scoped PATH and both cache steps use the exact validated pin before any overlay', t => {
  const { ok, env } = transfer(t);
  const checkout = deviceSteps.find(s => s.includes('steps.transfer.outputs.path'));
  assert.match(checkout, /^uses: actions\/checkout@v4\n/);
  assert.ok(checkout.includes('ref: ${{ env.SHA }}') && checkout.includes('persist-credentials: false'));
  assert.ok(checkout.includes('PATH: ${{ steps.transfer.outputs.path }}'));
  assert.ok(checkout.includes('REAL_GIT: ${{ steps.transfer.outputs.git }}'));
  assert.doesNotMatch(checkout, /continue-on-error/);
  assert.doesNotMatch(block('id: transfer'), /GITHUB_PATH/);
  assert.equal(deviceYaml.split('steps.transfer.outputs.path').length, 2);
  const caches = deviceSteps.filter(s => s.includes('key: web-source-v1-'));
  assert.equal(caches.length, 2);
  for (const [i, step] of caches.entries()) {
    const method = i ? 'save' : 'restore';
    assert.ok(step.includes('actions/cache/' + method + '@0057852bfaa89a56745cba8c7296529d2fc39830'));
    assert.ok(step.includes('path: ${{ runner.temp }}/lemma-web.pack\n'));
    assert.ok(step.includes('key: web-source-v1-${{ steps.web.outputs.sha }}\n'));
    assert.doesNotMatch(step, /restore-keys/);
  }
  assert.ok(caches[1].includes("if: steps.web-cache.outputs.cache-hit != 'true'"));
  const prepare = deviceSteps.find(s => s.includes('Prepare the pinned public web source'));
  assert.ok(prepare.includes('UPSTREAM: ${{ steps.web.outputs.sha }}'));
  assert.ok(prepare.includes('CACHE_HIT: ${{ steps.web-cache.outputs.cache-hit }}'));
  assert.ok(prepare.includes('TRANSFER_DIR: ${{ steps.transfer.outputs.dir }}'));
  assert.ok(prepare.includes('REAL_GIT: ${{ steps.transfer.outputs.git }}'));
  const order = [checkout, 'id: web\n', caches[0], prepare,
    'Remove the temporary Git wrapper', caches[1], 'stage="$STAGE"', 'git archive "$SHA" android'];
  const positions = order.map(x => deviceYaml.indexOf(x));
  assert.ok(positions.every((n, i) => n >= 0 && (!i || n > positions[i - 1])));
  assert.match(deviceSteps.find(s => s.includes('Remove the temporary Git wrapper')), /if: always\(\)/);
  ok(block('Remove the temporary Git wrapper'));
  assert.equal(existsSync(env.TRANSFER_DIR), false);
  assert.equal(ok('command -v git'), env.REAL_GIT);
});

test('the Kit fetch gets its own bounded attempts on the exact GitHub timeout from run 50386244672', t => {
  const { args, kitArgs, replay, read } = transfer(t);
  const error = "fatal: unable to access '" + kitUrl + "/': Connection timed out after 300000 milliseconds\n";
  for (const wrong of [kitArgs.with(-1, base), kitArgs.with(1, args[1]), kitArgs.with(-2, publicUrl)]) {
    assert.deepEqual(replay(wrong, [[128, error]]), [[128], ['git']]);
  }
  for (const msg of [error + authError, error.replace('github.com', 'example.invalid'), authError]) {
    assert.deepEqual(replay(kitArgs, [[128, msg]]), [[128], ['git']]);
  }
  assert.deepEqual(replay(kitArgs, [[128, error], [128, error], [0, 'ok\n']]),
    [[0], ['git', 'sleep 10', 'git', 'sleep 30', 'git']]);
  assert.deepEqual(replay(args, [[128, tcp(publicUrl)], [0, 'ok\n']]), [[0], ['git', 'sleep 10', 'git']]);
  assert.equal(read('timers'), 'bounded\n'.repeat(8));
});

test('only the three designated fetches get a 45s watchdog and child exit 124 cannot trigger retries', t => {
  const { args, kitArgs, invoke, replay, calls, read, file, write } = transfer(t);
  const message = "timeout: sending signal TERM to command 'bash'\n";
  for (const argv of [['version'], ['config', '--get', 'test'], ['rev-parse', 'HEAD'], ['checkout', '--detach', H]]) {
    assert.equal(invoke(argv, { FORWARD: 'probe' }).status, 17);
  }
  assert.equal(existsSync(file('timers')), false);
  for (const argv of [args, pinnedFetch, kitArgs]) {
    for (const text of ['', message, authError]) assert.deepEqual(replay(argv, [[124, text]]), [[124], ['git']]);
    write('calls', '');
    const expired = invoke(argv, { WATCHDOG: '1' });
    assert.equal(expired.status, 124);
    assert.equal(expired.stderr, message.repeat(3));
    assert.deepEqual(calls(), ['sleep 10', 'sleep 30']);
  }
  assert.equal(read('timers'), 'bounded\n'.repeat(18));
});

test('the Kit pin comes from the tested tree and a malformed, missing or linked pin stops both caches', t => {
  const { write, file, run, output } = transfer(t);
  mkdirSync(file('scripts'));
  write('scripts/build-community-android.sh', 'upstream=' + H + '\n');
  const check = () => run(block('id: web\n'), { READ_REF: 'HEAD', READ_VALUE: H, READ_CODE: '0' });
  for (const value of ['main', H + '0', H + '\n' + H, H.toUpperCase()]) {
    write('app/browser/kit.sha', value + '\n');
    assert.notEqual(check().status, 0);
  }
  rmSync(file('app/browser/kit.sha'));
  assert.notEqual(check().status, 0);
  write('other', H + '\n');
  symlinkSync(file('other'), file('app/browser/kit.sha'));
  assert.notEqual(check().status, 0);
  assert.equal(output('sha'), undefined);
  assert.equal(output('kit'), undefined);
});

test('the separate Kit pack restores offline into a pristine repository and rejects invalid hits', t => {
  const { file, run, ok, calls, write, read, pin, stage } = localWeb(t);
  const kit = extra => run(block('Prepare the pinned browser Kit source'), { KIT: revision, CACHE_HIT: '', ...extra });
  ok('git clone --quiet --local public kit && echo kit > kit/page && git -C kit -c user.name=Test -c user.email=test@example.invalid commit -qam kit');
  const revision = ok('git -C kit rev-parse HEAD');
  assert.notEqual(revision, pin);
  assert.equal(stage().status, 0);
  const miss = kit();
  assert.equal(miss.status, 0, miss.stderr);
  assert.equal(read('kit-source/.git/HEAD').trim(), revision);
  assert.equal(read('stage/.git/HEAD').trim(), pin);
  assert.deepEqual(calls().filter(s => s.includes(' fetch ')).slice(-1),
    ['git -C ' + file('kit-source') + ' fetch --no-tags --depth=1 ' + kitUrl + ' ' + revision]);
  rmSync(file('kit'), { recursive: true });
  write('kit-source/page', 'modified');
  const hit = extra => {
    rmSync(file('kit-source'), { recursive: true, force: true });
    write('calls', '');
    const result = kit({ CACHE_HIT: 'true', ...extra });
    assert.equal(calls().some(s => s.includes(' fetch ')), false);
    return result;
  };
  assert.equal(hit().status, 0);
  assert.equal(read('kit-source/page'), 'kit\n');
  assert.equal(ok('git -C kit-source rev-parse HEAD'), revision);
  assert.equal(hit({ READ_REF: 'HEAD', READ_VALUE: revision, READ_CODE: '128' }).status, 128);
  assert.notEqual(hit({ KIT: pin }).status, 0);
  write('lemma-kit.pack', readFileSync(file('lemma-web.pack')));
  assert.notEqual(hit().status, 0);
  write('lemma-kit.pack', 'bad pack');
  assert.notEqual(hit().status, 0);
  rmSync(file('lemma-kit.pack'));
  assert.notEqual(hit().status, 0);
});

test('only the clean Kit pack is cached and the overlay preparer remains the sole patch authority', () => {
  const caches = deviceSteps.filter(s => s.includes('key: kit-source-v1-'));
  assert.equal(caches.length, 2);
  for (const [i, step] of caches.entries()) {
    assert.ok(step.includes('actions/cache/' + (i ? 'save' : 'restore') + '@0057852bfaa89a56745cba8c7296529d2fc39830'));
    assert.ok(step.includes('path: ${{ runner.temp }}/lemma-kit.pack\n'));
    assert.ok(step.includes('key: kit-source-v1-${{ steps.web.outputs.kit }}\n'));
    assert.doesNotMatch(step, /restore-keys|\.gradle/);
  }
  const prepare = deviceSteps.find(s => s.includes('Prepare the pinned browser Kit source'));
  assert.ok(prepare.includes('KIT: ${{ steps.web.outputs.kit }}'));
  assert.ok(prepare.includes('CACHE_HIT: ${{ steps.kit-cache.outputs.cache-hit }}'));
  assert.ok(caches[1].includes("if: steps.kit-cache.outputs.cache-hit != 'true'"));
  const order = [caches[0], prepare, caches[1], 'git archive "$SHA" android',
    'LEMMA_BROWSER_KIT_REPOSITORY="$RUNNER_TEMP/kit-source"', 'bash "$stage/app/browser/session/prepare-kit.sh" "$stage/android/.gradle/browser-kit" --offline'];
  const positions = order.map(x => deviceYaml.indexOf(x));
  assert.ok(positions.every((n, i) => n >= 0 && (!i || n > positions[i - 1])));
});

// Exercise the dispatch workflow itself, with a temporary checkout and local stand-ins for
// adb and Gradle. No Android installation, network, live status or emulator is involved.
const entryPath = 'app/browser/src/androidTest/java/io/github/mymayankyadav/lemma/browser/BrowserEntryInstrumentation.java';
const trackedEntry = readFileSync(new URL('../../../' + entryPath, import.meta.url), 'utf8');
const deviceRun = block("name: Run the browser host's device tests");
const deviceCollect = block('name: Collect device evidence');
function deviceFixture(t, entry = trackedEntry) {
  const dir = mkdtempSync(join(tmpdir(), 'device-evidence-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const file = name => join(dir, name);
  const read = name => readFileSync(file(name), 'utf8');
  const write = (name, value) => writeFileSync(file(name), value);
  for (const path of ['build', 'walk', 'stage/android', 'sdk/platform-tools', entryPath + '/..', 'stage/' + entryPath + '/..'])
    mkdirSync(file(path), { recursive: true });
  const env = {
    HOME: dir, PATH: join(process.execPath, '..') + ':/usr/bin:/bin', TMPDIR: dir, STAGE: file('stage'),
    ANDROID_HOME: file('sdk'), SUITE: 'true', RUNNERS: 'none', MODE: 'day', JOURNEY: 'none',
    TESTS: 'MiniKitInstrumentation', SHARD_COUNT: '1', SHARD_INDEX: '0', SHARD_OFFSET: '0',
    GITHUB_EVENT_NAME: 'workflow_dispatch', GIT_CONFIG_NOSYSTEM: '1', GIT_CONFIG_GLOBAL: '/dev/null',
    GIT_ALLOW_PROTOCOL: 'file', LC_ALL: 'C',
  };
  const execute = (tool, args, extra = {}) => {
    const result = spawnSync(tool, args, { cwd: dir, env: { ...env, ...extra }, encoding: 'utf8', timeout: 10000 });
    assert.ifError(result.error);
    return result;
  };
  write(entryPath, entry);
  write('stage/' + entryPath, entry);
  const checkout = execute('bash', ['-ec', 'git init -q && git add app && git -c user.name=Test -c user.email=test@example.invalid commit -qm fixture && git rev-parse HEAD']);
  assert.equal(checkout.status, 0, checkout.stderr);
  env.SHA = checkout.stdout.trim();
  const fake = (name, body) => writeFileSync(file(name), '#!/bin/bash\nset -e\n' + body, { mode: 0o755 });
  fake('sdk/platform-tools/adb', `
    case " $* " in
      *" getprop "*) echo 1 ;;
      *" logcat -d "*) echo 'buffer after interruption' ;;
      *" logcat "*)
        if [[ $SUITE != true || $JOURNEY != none ]]; then exit 0; fi
        echo '12-18 23:57:10.553  2363  2377 W LemmaEntry: start index='"$SHARD_INDEX"' step=MiniKitInstrumentation'
        echo '12-18 23:57:10.554  2363  2377 W Unrelated: private line'
        if [[ -z "$HANG" ]]; then
          if [[ -n "$FAIL" ]]; then
            echo '12-18 23:57:10.555  2363  2377 E LemmaShard: fail index='"$SHARD_INDEX"' step=MiniKitInstrumentation'
          else
            echo '12-18 23:57:10.555  2363  2377 W LemmaShard: pass index='"$SHARD_INDEX"' step=MiniKitInstrumentation ms=2'
          fi
        fi ;;
      *" am instrument "*) echo 'INSTRUMENTATION_CODE: -1'; exit "\${RUNNER_RC:-0}" ;;
    esac
  `);
  fake('stage/android/gradlew', `
    echo "$*" > "$HOME/args"
    mkdir -p ../app/browser/build/{outputs/androidTest-results,reports}
    echo 'partial UTP output' > ../app/browser/build/outputs/androidTest-results/test-results.log
    echo 'instrument output'
    if [[ $JOURNEY == siteaccess ]]; then exit 0; fi
    # Prove the start is visible while this command is still running.
    for n in {1..100}; do
      if grep -q 'device test START' "$HOME/build/instrument/device.log"; then break; fi
      sleep 0.01
    done
    grep -q 'device test START' "$HOME/build/instrument/device.log" || exit 96
    if [[ -n "$HANG" ]]; then exec sleep 30; fi
    exit "\${FAIL:-0}"
  `);
  const run = (extra = {}) => execute('bash', ['-eo', 'pipefail', '-c', deviceRun], extra);
  const collect = outcome => {
    const result = execute('bash', ['-eo', 'pipefail', '-c', deviceCollect], { OUTCOME: outcome });
    assert.equal(result.status, 0, result.stderr);
  };
  return { execute, run, read, write, file, collect };
}

test('device watchdog reserves collection and upload time before cache save, including cancellation', () => {
  const job = deviceYaml.split('\n  device:\n')[1].split('\n  order-result:')[0];
  const position = ["Run the browser host's device tests", 'Collect device evidence', 'actions/upload-artifact@', 'Save the Gradle dependency cache']
    .map(marker => job.indexOf(marker));
  assert.ok(position.every((v, i) => v >= 0 && (!i || v > position[i - 1])));
  assert.match(job.slice(0, position[0]), /timeout-minutes: 100\b/);
  assert.match(job.slice(position[0], position[1]), /timeout-minutes: 65\b/);
  for (const [i, limit] of [[1, 1], [2, 3]]) {
    const step = job.slice(position[i], position[i + 1]);
    assert.ok(step.includes('if: ${{ always() }}'));
    assert.ok(step.includes('timeout-minutes: ' + limit));
  }
  for (const path of ['instrument/', 'logcat.txt', 'results/', 'runners/', 'shard/'])
    assert.ok(job.slice(position[2], position[3]).includes('build/' + path));
});

test('selected entry gets exactly one staged start before timing, with original source, arguments and pass intact', t => {
  const { run, collect, read } = deviceFixture(t);
  const result = run();
  assert.equal(result.status, 0, result.stderr);
  assert.equal(read(entryPath), trackedEntry);
  const timer = '                long started = SystemClock.uptimeMillis();';
  const line = '                Log.w("LemmaEntry", "start index=" + logIndex() + " step=" + step.name());';
  assert.equal(read('stage/' + entryPath), trackedEntry.replace(timer, line + '\n' + timer));
  assert.equal(read('build/instrument/entry.diff').split('\n').filter(l => /^\+[^+]/.test(l)).length, 1);
  assert.match(result.stdout, /tested sha256 [a-f0-9]{64}/);
  assert.match(result.stdout, /staged sha256 [a-f0-9]{64}/);
  assert.match(result.stdout, /device test START index=0 step=MiniKitInstrumentation/);
  assert.match(result.stdout, /device test END index=0 step=MiniKitInstrumentation result=pass ms=2/);
  assert.doesNotMatch(result.stdout, /private line/);
  assert.match(read('build/logcat.txt'), /private line/);
  assert.match(read('args'), /Arguments.tests=MiniKitInstrumentation :browser-host:connectedCanaryDebugAndroidTest/);
  assert.doesNotMatch(read('args'), /numShards/);
  collect('success');
  assert.match(read('build/results/androidTest-results/test-results.log'), /partial UTP/);
  assert.match(read('build/shard/leg.txt'), /suite_status=0\nexit=0/);
});

test('device failures keep the real exit, shard arguments, failure marker and partial instrument logs', t => {
  const { run, collect, read } = deviceFixture(t);
  const result = run({ TESTS: '', SHARD_COUNT: '3', SHARD_INDEX: '1', SHARD_OFFSET: '2', FAIL: '29' });
  assert.equal(result.status, 29);
  assert.match(result.stdout, /device test END index=1 step=MiniKitInstrumentation result=fail/);
  assert.match(read('args'), /numShards=3 .*shardIndex=1 .*shardOffset=2 /);
  assert.doesNotMatch(read('args'), /Arguments.tests/);
  collect('failure');
  assert.match(read('build/shard/leg.txt'), /suite_status=29\nexit=29/);
  assert.match(read('build/instrument/status.txt'), /suite_exit=29\nshell_exit=29\ndevice_step=failure/);
  assert.match(read('build/instrument/device.log'), /instrument output/);
  assert.match(read('build/instrument/logcat-tail.txt'), /buffer after interruption/);
  assert.match(read('build/logcat.txt'), /fail index=1/);
});

test('the collector retains a timed-out command’s evidence without reporting a fabricated end', t => {
  const { execute, collect, read, file } = deviceFixture(t);
  const result = execute('timeout', ['--kill-after=2s', '2s', 'bash', '-eo', 'pipefail', '-c', deviceRun], { HANG: '1' });
  assert.equal(result.status, 124, result.stderr);
  collect('cancelled');
  const trace = read('build/instrument/device.log');
  assert.match(trace, /device test START index=0 step=MiniKitInstrumentation/);
  assert.match(trace, /instrument output/);
  assert.doesNotMatch(trace, /device test END/);
  assert.match(read('build/instrument/status.txt'), /device_step=cancelled/);
  assert.match(read('build/logcat.txt'), /start index=0/);
  assert.match(read('build/results/androidTest-results/test-results.log'), /partial UTP/);
  assert.equal(existsSync(file('build/shard/leg.txt')), false);
});

test('missing, repeated and mismatched selected-loop anchors fail closed before Gradle', t => {
  for (const entry of [trackedEntry.replace('step.body().run();', 'changed();'), trackedEntry + trackedEntry, trackedEntry]) {
    const { run, file, write } = deviceFixture(t, entry);
    if (entry === trackedEntry) write('stage/' + entryPath, entry + '\n');
    const result = run();
    assert.notEqual(result.status, 0);
    assert.equal(existsSync(file('args')), false);
  }
});

test('registered runner output preserves its exit and never replaces an instrument failure with a pass', t => {
  const { run, read, write, file } = deviceFixture(t);
  write('walk/device-runners.json', JSON.stringify([{ id: 'sample', component: 'x.y/z.Runner', verifier: 'walk/check.mjs' }]));
  const apk = 'stage/app/browser/build/outputs/apk/androidTest/canary/debug';
  mkdirSync(file(apk), { recursive: true });
  write(apk + '/test.apk', '');
  const result = run({ RUNNERS: 'all', RUNNER_RC: '17', SUITE: 'false', TESTS: '' });
  assert.equal(result.status, 1, result.stderr);
  assert.match(result.stdout, /device instrument START sample/);
  assert.match(result.stdout, /device instrument END sample exit=17/);
  assert.match(read('build/runners/sample/instrument.txt'), /INSTRUMENTATION_CODE: -1/);
  assert.match(read('build/runners/summary.txt'), /sample 1/);
  assert.equal(read('stage/' + entryPath), trackedEntry);
});

test('journey keeps its init script and does not instrument BrowserEntry or add shard arguments', t => {
  const { run, read, file } = deviceFixture(t);
  const result = run({ JOURNEY: 'siteaccess', TESTS: '' });
  assert.equal(result.status, 0, result.stderr);
  assert.equal(read('stage/' + entryPath), trackedEntry);
  assert.equal(existsSync(file('build/instrument/entry.diff')), false);
  assert.match(read('args'), /--init-script .*siteaccess\/test\/device-fixture.init.gradle :browser-host:connectedCanaryDebugAndroidTest/);
  assert.doesNotMatch(read('args'), /RunnerArguments/);
  assert.match(result.stdout, /device journey START siteaccess/);
  assert.match(result.stdout, /device journey END siteaccess exit=0/);
  assert.doesNotMatch(result.stdout, /device test START/);
});

test('an interruption before the test shell starts collects the fallback buffer without inventing a suite result', t => {
  const { collect, read, file } = deviceFixture(t);
  collect('skipped');
  assert.equal(read('build/instrument/status.txt'), 'device_step=skipped\n');
  assert.equal(existsSync(file('build/shard/leg.txt')), false);
  assert.equal(read('build/logcat.txt'), 'buffer after interruption\n');
});

// ---- stacked previews (Mayank, 19 Dec 2026) ----
const R = 'o/r';
const body = (tests) => `Task: T · Agent: chat-2#k7q3\n\nFocused tests: ${tests}\n`;
const open = [
  { number: 82, headRef: 'task/A37', headRepo: R, baseRef: 'integration/lemma-android', body: body('A37Profiles, MiniKit') },
  { number: 81, headRef: 'task/A36', headRepo: R, baseRef: 'task/A37', body: body('A36Drive, MiniKit') },
  { number: 92, headRef: 'task/A41', headRepo: R, baseRef: 'task/A36', body: body('A41Walk') },
];
const self = (over = {}) => ({ number: 99, baseRef: 'task/A41', headRepo: R, body: body('A38Tasks, A37Profiles'), ...over });
const sctx = (over = {}) => ctx({
  pr: { number: 99, body: body('A38Tasks'), draft: false, state: 'open', baseRef: 'task/A41', headSha: H, headRepo: R, labels: [] },
  stack: stackFor(self(), open, R), protectedHit: [], preview: null, ...over });

const a41 = 'claude/project-thread-d78gi6';
const throughA41 = [...open.slice(0, 2), { ...open[2], headRef: a41 }];

test('only task branches and the exact A41 branch are preview candidates', () => {
  assert.equal(isStackedBase('task/A37-private-default-r'), true);
  assert.equal(isStackedBase(a41), true);
  for (const b of ['main', 'integration/lemma-android', 'rules/x', 'task', '', null, 'task/a b',
    'claude/other', a41 + '-copy', a41 + '/child', a41.toUpperCase()]) assert.equal(isStackedBase(b), false, b);
});

test('A38 and A42 retain the lowest-first diagnostic union but run only their own selection', () => {
  const pr = { ...sctx().pr, baseRef: a41, headRef: 'task/A38', body: self().body };
  const stack = stackFor(pr, throughA41, R);
  const preview = evaluatePreview(sctx({ pr, stack }));
  assert.equal(preview.action, 'preview');
  assert.deepEqual(preview.levels, [82, 81, 92]);
  assert.equal(preview.tests, 'A37Profiles,MiniKit,A36Drive,A41Walk,A38Tasks');
  assert.equal(evaluateFocused(sctx({ pr, stack, preview: { state: 'success' } })).action, 'focused');
  assert.equal(evaluateFocused(sctx({ pr, stack })).tests, 'A38Tasks,A37Profiles');
  assert.equal(evaluateFocused(sctx({ pr, stack, protectedHit: ['scripts/ci/gate.mjs'] })).action, 'none');
  assert.equal(evaluateFocused(sctx({ pr, stack, checks: { gate: 'pending' } })).action, 'none');
  const next = { ...pr, number: 100, headRef: 'task/A42', baseRef: pr.headRef, body: body('A42Walk, MiniKit') };
  const upper = evaluatePreview(sctx({ pr: next, stack: stackFor(next, [...throughA41, pr], R) }));
  assert.equal(evaluateFocused(sctx({ pr: next, stack: stackFor(next, [...throughA41, pr], R) })).tests, 'A42Walk,MiniKit');
  assert.equal(upper.action, 'preview');
  assert.deepEqual(upper.levels, [82, 81, 92, 99]);
  assert.equal(upper.tests, preview.tests + ',A42Walk');
});

test('the A41 branch requires the unique open same-repo #92 at every depth', () => {
  const pr = { ...sctx().pr, baseRef: a41, headRef: 'task/A38' };
  const parent = throughA41[2];
  for (const parents of [[], [{ ...parent, headRepo: 'fork/r' }], [{ ...parent, number: 93 }],
    [parent, { ...parent, number: 93 }], [{ ...parent, baseRef: 'rules/x' }]]) {
    const list = [...throughA41.slice(0, 2), ...parents];
    const stack = stackFor(pr, list, R);
    assert.ok(stack.problem);
    assert.equal(evaluateFocused(sctx({ pr, stack })).action, 'none');
    assert.ok(stackFor(self({ number: 100, baseRef: pr.headRef }), [...list, pr], R).problem);
  }
});

test('stackFor walks down to the PR into integration and joins the tests lowest first', () => {
  const s = stackFor(self(), open, R);
  assert.deepEqual(s.levels, [82, 81, 92]);
  assert.equal(s.tests, 'A37Profiles,MiniKit,A36Drive,A41Walk,A38Tasks');
  assert.equal(s.count, 5);
  assert.deepEqual(stackFor(self({ baseRef: 'task/A37' }), open, R).levels, [82]);
});

test('stackFor refuses a broken, ambiguous, looping, too deep, foreign or oversized stack', () => {
  assert.match(stackFor(self({ baseRef: 'task/none' }), open, R).problem, /no open PR/);
  assert.match(stackFor(self(), [...open, { ...open[2], number: 93 }], R).problem, /more than one/);
  assert.match(stackFor(self(), open.map((p) => p.number === 82 ? { ...p, baseRef: 'main' } : p), R).problem, /must end at a PR into integration/);
  assert.match(stackFor(self(), open.map((p) => p.number === 82 ? { ...p, baseRef: 'task/A41' } : p), R).problem, /loops back/);
  assert.match(stackFor(self(), open.map((p) => ({ ...p, headRepo: 'fork/r' })), R).problem, /no open PR/);
  const deep = Array.from({ length: 14 }, (_, i) => ({ number: 200 + i, headRef: `task/D${i}`, headRepo: R,
    baseRef: i === 13 ? 'integration/x' : `task/D${i + 1}`, body: body('X') }));
  assert.match(stackFor(self({ baseRef: 'task/D0' }), deep, R).problem, /deeper than/);
  assert.match(stackFor(self({ body: body('A; rm') }), open, R).problem, /#99/);
  const long = Array.from({ length: 3 }, (_, i) => 'T' + String(i).repeat(480)).join(',');
  const big = open.map((p) => ({ ...p, body: body(long.replace(/T/g, 'T' + p.number)) }));
  assert.ok(UNION_MAX < 3 * 3 * 480);
  assert.ok(stackFor(self(), big, R).problem);
  assert.match(stackFor(self({ body: 'none' }), open.map((p) => ({ ...p, body: 'none' })), R).problem, /no level/);
});

test('a stacked PR gets three focused slots, regardless of preview state, never a whole run', () => {
  const r = evaluatePreview(sctx());
  assert.equal(r.action, 'preview');
  assert.equal(r.tests, 'A37Profiles,MiniKit,A36Drive,A41Walk,A38Tasks');
  assert.deepEqual(r.levels, [82, 81, 92]);
  for (const preview of [null, { state:'pending' }, { state:'failure' }, { state:'success' }]) {
    const run = evaluateFocused(sctx({ preview }));
    assert.equal(run.action, 'focused');
    assert.equal(run.tests, 'A38Tasks');
    assert.deepEqual(run.slots, [1,2,3]);
    for (const focused of [st('success','3 of 3 passed'), st('pending','1 of 3 passed'),
      st('failure','run 1 of 3 failed: error'),{ state:'pending',parallelWaiting:true }]) {
      assert.equal(evaluateFocused(sctx({ preview, focused })).action, 'none');
    }
  }
});

test('a stacked focused run waits for gate and refuses holds, drafts, forks, protected paths and broken stacks', () => {
  assert.equal(evaluateFocused(sctx({ checks: { gate: 'pending' } })).action, 'none');
  assert.equal(evaluateFocused(sctx({ checks: { gate: 'failure' } })).action, 'none');
  assert.equal(evaluateFocused(sctx({ checks: { gate: 'success', 'pr-gate': 'failure' } })).action, 'none');
  assert.equal(evaluateFocused(sctx({ protectedHit: ['scripts/ci/focused.mjs'] })).action, 'none');
  assert.equal(evaluateFocused(sctx({ stack: { problem: 'x' } })).action, 'none');
  assert.equal(evaluateFocused(sctx({ stack: null })).action, 'none');
  const pr = sctx().pr;
  assert.equal(evaluateFocused(sctx({ pr: { ...pr, labels: ['hold'] } })).action, 'none');
  assert.equal(evaluateFocused(sctx({ pr: { ...pr, draft: true } })).action, 'none');
  assert.equal(evaluateFocused(sctx({ pr: { ...pr, headRepo: 'fork/r' } })).action, 'none');
  assert.equal(evaluateFocused(sctx({ pr: { ...pr, state: 'closed' } })).action, 'none');
  assert.equal(evaluatePreview({ ...sctx(), stack: undefined }).action, 'none');
});

test('PRs into main or integration keep the focused chain unchanged', () => {
  assert.equal(evaluateFocused(ctx()).action, 'focused');
  assert.equal(evaluateFocused(ctx({ pr: { ...ctx().pr, baseRef: 'integration/lemma-android' } })).action, 'focused');
  assert.equal(evaluateFocused(ctx({ pr: { ...ctx().pr, baseRef: 'rules/x' } })).action, 'none');
});

test('oversized preview union does not block the current task’s own three slots', () => {
  const parents = Array.from({length: 5}, (_,n) => ({
    number: n+1, headRef: 'task/'+n, headRepo: R,
    baseRef: n ? 'task/'+(n-1) : 'integration/lemma-android',
    body: body('Test'+n+'x'.repeat(410)),
  }));
  const pr = {...sctx().pr, baseRef:'task/4', number:99};
  const stack = stackFor(pr,parents,R);
  assert.deepEqual(stack.levels, [1,2,3,4,5]);
  assert.ok(stack.tests.length > UNION_MAX);
  const ctx = sctx({pr,stack});
  assert.equal(evaluatePreview(ctx).action,'none');
  const own = evaluateFocused(ctx);
  assert.equal(own.action,'focused');
  assert.equal(own.tests,'A38Tasks');
  assert.deepEqual(own.slots,[1,2,3]);
});
