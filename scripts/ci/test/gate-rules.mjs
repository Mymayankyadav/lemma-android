// Run: node --test scripts/ci/test/gate-rules.mjs scripts/ci/test/merge-rules.mjs
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { evaluateGate, integrationGate, isIntegrationPR } from '../gate.mjs';
import { CONFIG, matches, parseLine1, validAgentName, boardTaskFor, scopeFindings, dependencyChanges, loadBoard, BOARD_URL } from '../lib.mjs';

const R = CONFIG.repo;
const BOARD = {
  T1: { repo: R, title: 'Engine', lane: 'roadmap', lock: true, done: false, scope: ['engine/**', 'tests/**', '**/src/test/**'], scope_open: false, scope_unreadable: [], dependencies: [], pr: null },
  T2: { repo: R, title: 'Shell', lane: 'roadmap', lock: false, done: false, scope: ['shell/**'], scope_open: false, scope_unreadable: ['the settings screens'], dependencies: [], pr: 4 },
  T3: { repo: R, title: 'Deps', lane: 'roadmap', lock: false, done: false, scope: ['**'], scope_open: false, scope_unreadable: [], dependencies: ['okio'], pr: null },
  OLD: { repo: R, title: 'Done', lane: 'roadmap', lock: false, done: true, scope: ['x/**'], scope_open: false, scope_unreadable: [], dependencies: [], pr: null },
  CTL: { repo: R, title: 'Control', lane: 'control', lock: false, done: false, scope: [], scope_open: false, scope_unreadable: [], dependencies: [], pr: null },
  BUG9: { repo: R, title: 'Fix bug', lane: 'bugs', lock: false, done: false, scope: [], scope_open: true, scope_unreadable: [], dependencies: [], pr: null },
  OTHER: { repo: 'somewhere-else', title: 'x', lane: 'roadmap', lock: false, done: false, scope: ['**'], scope_open: false, scope_unreadable: [], dependencies: [], pr: null },
};
const f = (filename, status = 'added', patch = '@@\n+x') => ({ filename, status, patch });
const ctx = (over = {}) => ({ number: 20, title: 'T1 Engine', body: 'Task: T1 · Agent: chat-2#k7q3\n\nbody', author: 'crew-bot', board: BOARD,
  files: [f('engine/a.kt'), f('tests/a.kt')], openPrs: [], ...over });
const rules = (c) => evaluateGate(c).failures.map((x) => x.rule);

test('a task PR inside its Scope passes; docs/current/<ID>.md and NEXT.md are always allowed', () => {
  assert.deepEqual(rules(ctx({ files: [f('engine/a.kt'), f('docs/current/T1.md'), f('NEXT.md', 'modified')] })), []);
  assert.equal(evaluateGate(ctx()).task, 'T1');
});
test('rule 1: title and line 1', () => {
  assert.deepEqual(rules(ctx({ title: 'Engine work' })), ['TASK-ID']);
  assert.deepEqual(rules(ctx({ body: 'Agent: chat-2#k7q3 · Item: T1' })), ['BODY-LINE-1']);
  assert.deepEqual(rules(ctx({ body: 'Task: T2 · Agent: chat-2#k7q3' })), ['BODY-LINE-1']);
  assert.deepEqual(rules(ctx({ body: 'Task: T1 · Agent: someone' })), ['AGENT-NAME']);
});
test('rule 2: unknown, other-repo, done and Control-lane tasks fail; an unreadable board fails', () => {
  assert.deepEqual(rules(ctx({ title: 'T99 nothing', body: 'Task: T99 · Agent: chat-2#k7q3' })), ['TASK-ID']);
  assert.deepEqual(rules(ctx({ title: 'OTHER x', body: 'Task: OTHER · Agent: chat-2#k7q3' })), ['TASK-ID']);
  assert.deepEqual(rules(ctx({ title: 'OLD Done', body: 'Task: OLD · Agent: chat-2#k7q3', files: [f('x/a')] })), ['TASK-DONE']);
  assert.deepEqual(rules(ctx({ title: 'CTL Control', body: 'Task: CTL · Agent: chat-2#k7q3', files: [] })), ['TASK-CONTROL']);
  const r = evaluateGate(ctx({ board: null, boardError: 'HTTP 404' }));
  assert.deepEqual(r.failures.map((x) => x.rule), ['TASK-BOARD']);
  assert.match(r.failures[0].msg, /HTTP 404/);
});
test('an in-flight PR named as the task PR keeps its title and body', () => {
  assert.deepEqual(rules(ctx({ number: 4, title: 'T2 · Add the shell', body: '## Scope\nstuff', files: [f('shell/a.kt')] })), []);
  assert.deepEqual(boardTaskFor(4, 'anything', BOARD), { id: 'T2', via: 'pr' });
});
test('rule 3: one open PR per task', () => {
  const r = evaluateGate(ctx({ openPrs: [{ number: 5, title: 'T1 Engine', body: '' }, { number: 20, title: 'T1 Engine', body: '' }] }));
  assert.deepEqual(r.failures.map((x) => x.rule), ['ONE-PR-PER-TASK']);
  assert.match(r.failures[0].msg, /#5/);
  assert.doesNotMatch(r.failures[0].msg, /#20/);
  assert.deepEqual(rules(ctx({ title: 'T2 x', body: 'Task: T2 · Agent: chat-2#k7q3', files: [f('shell/a')], openPrs: [{ number: 4, title: 'old title', body: '' }] })), ['ONE-PR-PER-TASK']);
});
test('rule 4: Scope fails outside paths, warns when the Scope line has prose, is open for bugs', () => {
  const r = evaluateGate(ctx({ files: [f('engine/a.kt'), f('README.md')] }));
  assert.deepEqual(r.failures.map((x) => x.rule), ['TASK-SCOPE']);
  assert.match(r.failures[0].msg, /README\.md/);
  assert.match(r.failures[0].msg, /Notes for Control/);
  const h = evaluateGate(ctx({ title: 'T2 Shell', body: 'Task: T2 · Agent: chat-2#k7q3', number: 21, files: [f('shell/a'), f('settings/b')] }));
  assert.deepEqual(h.failures, []);
  assert.match(h.warnings.join(' '), /the settings screens.*settings\/b/);
  assert.deepEqual(rules(ctx({ title: 'BUG9 Fix bug', body: 'Task: BUG9 · Agent: codex-B-BUG9-1', files: [f('anything/x.kt')] })), []);
  assert.deepEqual(scopeFindings(BOARD.T1, 'T1', ['docs/current/T1.md', 'NEXT.md', 'engine/x', 'z']), { outside: ['z'], hint: false });
});
test('rule 5: protected paths, and rules: PRs only from the Owner', () => {
  const p = CONFIG.protected.find((g) => g.startsWith('.github')).replace('**', 'workflows/x.yml');
  assert.ok(rules(ctx({ files: [f('engine/a'), f(p)] })).includes('PROTECTED-PATH'));
  assert.ok(rules(ctx({ files: [f('engine/a'), f('AGENTS.md', 'modified')] })).includes('PROTECTED-PATH'));
  assert.deepEqual(rules(ctx({ title: 'rules: v4', body: '', author: CONFIG.owner, files: [f(p)] })), []);
  assert.deepEqual(rules(ctx({ title: 'rules: v4', body: '', author: 'crew-bot', files: [f(p)] })), ['RULES-AUTHOR']);
});
test('rule 6: dependency changes need the spec\'s Dependencies line', () => {
  const g = CONFIG.manifests.gradle.includes('**/*.gradle') ? 'engine/build.gradle' : 'build.gradle';
  const dep = f(g, 'modified', "@@\n+    implementation 'com.squareup.okio:okio:3.9.0'");
  assert.ok(rules(ctx({ files: [f('engine/a'), { ...dep, filename: 'engine/build.gradle' }] })).includes('DEPENDENCIES'));
  const other = f('engine/build.gradle', 'modified', "@@\n+    namespace = \"x\"\n-    minSdk = 26\n+    implementation project(':browser-core')\n+    classpath = sourceSets.test.runtimeClasspath");
  assert.deepEqual(rules(ctx({ files: [other] })), []);
  const allowed = evaluateGate(ctx({ title: 'T3 Deps', body: 'Task: T3 · Agent: chat-2#k7q3', files: [{ ...dep, filename: 'engine/build.gradle' }] }));
  assert.deepEqual(allowed.failures, []);
  assert.match(allowed.warnings.join(' '), /okio/);
  for (const whole of CONFIG.manifests.whole) {
    const name = whole.replace('**/', 'x/');
    assert.deepEqual(dependencyChanges([f(name, 'modified', '@@\n+anything')]), [name], whole);
  }
  if (CONFIG.manifests.npm.length) {
    assert.deepEqual(dependencyChanges([f('package.json', 'modified', '@@\n+    "left-pad": "^1.3.0",')]), ['package.json']);
    assert.deepEqual(dependencyChanges([f('package.json', 'modified', '@@\n+    "lint": "eslint ."')]), []);
  }
  assert.deepEqual(dependencyChanges([{ filename: 'engine/build.gradle', status: 'modified' }]), ['engine/build.gradle']); // patch too large to show
  for (const line of ["implementation('org.jetbrains.kotlin:kotlin-stdlib') {", "api libs.okio", "id 'com.android.library' version '8.11.1'", 'alias(libs.plugins.kotlin)', "classpath 'com.android.tools.build:gradle:8.11.1'"]) {
    assert.deepEqual(dependencyChanges([f('a/build.gradle', 'modified', `@@\n+    ${line}`)]), ['a/build.gradle'], line);
  }
});
test('helpers: globs, names, line 1', () => {
  assert.ok(matches('a/b/c.kt', 'a/**'));
  assert.ok(matches('x/y/z.test.kt', '*.test.*'));
  assert.ok(!matches('a/b', 'b/**'));
  for (const n of ['chat-2#k7q3', 'codex-B-A9-1', 'codex-R-B11-b08f629-2', 'codex-C-OS-L6-1']) assert.ok(validAgentName(n), n);
  for (const n of ['lemma-1', 'chat-2', 'codex-x', 'priority']) assert.ok(!validAgentName(n), n);
  for (const n of ['claude-R-BF2-5a47d52-1', 'claude-C-OS-L28-1']) assert.ok(validAgentName(n), n);
  for (const n of ['claude', 'claude-x', 'claude-Z-A9-1']) assert.ok(!validAgentName(n), n);
  assert.deepEqual(parseLine1('Task: B11 · Agent: chat-2#k7q3\nx'), { task: 'B11', agent: 'chat-2#k7q3' });
  assert.deepEqual(parseLine1('Agent: chat-438003#abf8 · Item: B11'), { task: 'B11', agent: 'chat-438003#abf8', legacy: true });
  assert.equal(parseLine1('## Scope'), null);
});
test('the board is read from lemma-control, with CI_BOT_TOKEN as the fallback', async () => {
  const ok = (tasks) => ({ ok: true, status: 200, json: async () => ({ version: 1, tasks }) });
  assert.deepEqual(await loadBoard(async (u) => { assert.equal(u, BOARD_URL); return ok({ A: 1 }); }, ''), { A: 1 });
  const seen = [];
  assert.deepEqual(await loadBoard(async (u, o) => { seen.push(o.headers.authorization); return u === BOARD_URL ? { ok: false, status: 404 } : ok({ B: 2 }); }, 'tok'), { B: 2 });
  assert.deepEqual(seen, [undefined, 'Bearer tok']);
  await assert.rejects(loadBoard(async () => ({ ok: false, status: 404 }), ''), /HTTP 404/);
});

const integration = { number: 120, commits: 1, base: { ref: 'main', repo: { id: 1 } },
  head: { ref: 'integration/' + CONFIG.repo, repo: { id: 1 }, sha: 'a'.repeat(40) } };

test('integration requires exact branch, same repository and main', () => {
  assert.ok(isIntegrationPR(integration));
  for (const head of [{ ref: 'integration/other' }, { ref: integration.head.ref + '-test' }, { repo: { id: 2 } }]) {
    assert.equal(isIntegrationPR({ ...integration, head: { ...integration.head, ...head } }), false);
  }
  assert.equal(isIntegrationPR({ ...integration, base: { ...integration.base, ref: 'dev' } }), false);
});

test('integration lists only included tasks and checks every original head and scope', async () => {
  const head = 'b'.repeat(40);
  const ready = { author_association: 'OWNER', body: 'Ready · Head: ' + head + '\nAgent: chat-405693#y7zy' };
  const task = { number: 31, title: 'T1 Engine', body: 'Task: T1 · Agent: chat-405693#y7zy',
    base: { ref: integration.head.ref }, head: { sha: head }, merged_at: '2026-12-17', merge_commit_sha: integration.head.sha };
  const closed = [task, { ...task, number: 30, merge_commit_sha: 'old' }];
  const commits = [{ sha: integration.head.sha }];
  const ctx = { board: { T1: { repo: CONFIG.repo, done: true, scope: ['engine/**'] } } };
  let comments = [ready], filename = 'engine/test.js';
  const run = () => integrationGate(integration, ctx, async path => {
    if (path.endsWith('/commits')) return commits;
    if (path.includes('/pulls?state=closed&base=integration%2F')) return closed;
    if (path.endsWith('/files')) return [{ filename }];
    if (path.endsWith('/comments')) return comments;
    assert.fail(path);
  });
  const ok = await run();
  assert.deepEqual(ok.failures, []);
  assert.deepEqual(ok.tasks, ['#31 — T1 at ' + head]);
  for (const invalid of [[], [{ ...ready, body: ready.body.replace(head, integration.head.sha) }],
    [{ ...ready, author_association: 'NONE' }], [{ ...ready, body: ready.body + '\nrelay' }]]) {
    comments = invalid;
    assert.equal((await run()).failures[0].rule, 'INTEGRATION-READY');
  }
  comments = [ready];
  filename = 'outside.js';
  assert.ok((await run()).failures.some(f => f.rule === 'TASK-SCOPE'));
  filename = 'engine/test.js';
  commits.unshift({ sha: 'first' });
  assert.equal((await run()).failures[0].rule, 'INTEGRATION-HISTORY');
  integration.commits = 2;
  assert.equal((await run()).failures[0].rule, 'INTEGRATION-PR');
  closed.push({ ...task, number: 32, title: 'Unknown task', merge_commit_sha: 'first', head: { sha: 'c'.repeat(40) } });
  assert.deepEqual((await run()).failures.map(f => f.rule), ['TASK-ID', 'INTEGRATION-READY']);
});
