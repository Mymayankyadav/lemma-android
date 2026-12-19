// Run: node --test scripts/ci/test/gate-rules.mjs scripts/ci/test/merge-rules.mjs
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync, readdirSync } from 'node:fs';
import { evaluateGate, integrationGate, isIntegrationPR } from '../gate.mjs';
import { launch, selection } from '../parallel-focused.mjs';
import { stackSelection } from '../stack-count.mjs';
import { CONFIG, repoPath, matches, parseLine1, validAgentName, boardTaskFor, scopeFindings, dependencyChanges, loadBoard, BOARD_URL } from '../lib.mjs';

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

test('the hosted PR gate discovers every CI test module, including the observer, health and planner tests', () => {
  const workflow = readFileSync(new URL('../../../.github/workflows/pr-gate.yml', import.meta.url), 'utf8');
  const job = workflow.split(/^  ci-scripts:\s*$/m)[1]?.split(/^  \S/m)[0];
  assert.ok(job, 'missing ci-scripts job');
  assert.match(job, /^        run: node --test scripts\/ci\/test\/\*\.mjs$/m);
  const modules = readdirSync(new URL('./', import.meta.url), { withFileTypes: true })
    .filter(file => file.isFile() && file.name.endsWith('.mjs')).map(file => file.name);
  for (const name of ['a37-draw.mjs', 'browser-device-health.mjs', 'stack-planning.mjs',
    'a37-experiments.mjs', 'parallel-focused.mjs']) {
    assert.ok(modules.includes(name), `missing CI regression suite ${name}`);
  }
});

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

// Independent GitHub responses for the five task squashes and a single repair.
// The two unassigned PR numbers and all future commit IDs are synthetic.
function androidDelivery({ number = 900001, a38 = 900002 } = {}) {
  const oid = n => n.toString(16).padStart(40, '0');
  const root = '93424fb588f4892586b9e72662dbe7011165149a';
  const owner = { login: 'Mymayankyadav', id: 69465219 };
  const repo = { id: 1479538925, full_name: 'Mymayankyadav/lemma-android' };
  const branch = 'integration/lemma-android';
  const pr = { number, state: 'open', title: 'Integration: lemma-android', user: { ...owner }, commits: 6,
    base: { ref: 'main', sha: oid(40), repo: { ...repo } },
    head: { ref: branch, sha: oid(6), repo: { ...repo } } };
  const tasks = [
    ['A35', 68, 'task/A35-mini-browser'], ['A37', 82, 'task/A37-private-default-r'],
    ['A36', 81, 'task/A36-drive-r'], ['A41', 92, 'claude/project-thread-d78gi6'],
    ['A38', a38, 'task/A38-drive-tasks'],
  ];
  const board = {}, files = {}, comments = {}, closed = [], commits = [], requests = [];
  const responses = new Map();
  function add(id, message, changed, second) {
    const parents = [{ sha: commits.at(-1)?.sha ?? root }];
    if (second) parents.push({ sha: second });
    const detail = { sha: oid(id), parents, commit: { tree: { sha: oid(100 + id) }, message }, files: changed };
    responses.set('/commits/' + detail.sha, detail);
    commits.push(detail);
    return detail;
  }
  for (const [i, [id, taskNumber, ref]] of tasks.entries()) {
    const sha = oid(20 + i);
    board[id] = { repo: R, done: true, scope: [id + '/**'], scope_open: false };
    files[taskNumber] = [f(id + '/code.kt')];
    comments[taskNumber] = [{ author_association: 'OWNER', body: 'Ready · Head: ' + sha + '\nAgent: chat-2#k7q3' }];
    const squash = add(i + 1, id + ' component', files[taskNumber]);
    closed.push({ number: taskNumber, state: 'closed', merged: true, merged_at: '2026-12-18T00:00:00Z',
      merge_commit_sha: squash.sha, title: id + ' component', body: 'Task: ' + id + ' · Agent: chat-2#k7q3',
      user: { ...owner }, base: { ref: branch, repo: { ...repo } }, head: { ref, sha, repo: { ...repo } } });
  }
  const records = structuredClone(closed);
  for (const record of records) responses.set('/pulls/' + record.number, record);
  const anchor = commits.at(-1).sha;
  const patch = { ...f('A36/code.kt', 'modified'), sha: oid(200) };
  const repair = add(6, 'Preserve session ownership\n\nAgent: chat-912454#wnmf', [patch]);
  const app = { path: patch.filename, type: 'blob', mode: '100644', sha: patch.sha };
  const rule = { path: 'scripts/ci/gate.mjs', type: 'blob', mode: '100644', sha: oid(201) };
  function tree(sha, entries) {
    responses.set('/git/trees/' + sha + '?recursive=1', { sha, tree: entries, truncated: false });
  }
  tree(commits[4].commit.tree.sha, [{ ...app, sha: oid(199) }, rule]);
  tree(repair.commit.tree.sha, [app, rule]);
  const status = { id: 101, context: 'browser-device-focused', state: 'failure',
    description: 'run 2 of 3 failed: browser device failure, plan success',
    target_url: 'https://github.com/' + repo.full_name + '/actions/runs/101' };
  responses.set('/commits/' + anchor + '/status', { sha: anchor, statuses: [status] });
  responses.set('/actions/runs/101', { id: 101, repository: { ...repo }, workflow_id: 455331072,
    path: '.github/workflows/browser-device.yml', event: 'workflow_dispatch', head_branch: 'main',
    status: 'completed', conclusion: 'failure' });
  const open = [structuredClone(pr)];
  const list = async path => {
    if (path.endsWith('/pulls/' + pr.number + '/commits')) return commits;
    if (path.endsWith('/pulls?state=closed&base=' + encodeURIComponent(pr.head.ref))) return closed;
    if (path.endsWith('/pulls?state=open&base=main&head=Mymayankyadav%3Aintegration%2Flemma-android')) return open;
    const route = path.match(/\/(\d+)\/(files|comments)$/);
    assert.ok(route, 'Unexpected list ' + path);
    return (route[2] === 'files' ? files : comments)[route[1]] || [];
  };
  const read = async (method, path) => {
    assert.equal(method, 'GET');
    assert.ok(path.startsWith(repoPath('') + '/'));
    const key = path.slice(repoPath('').length)
      .replace(/\/status\?per_page=100$/, '/status');
    requests.push(key);
    if (!responses.has(key) && /^\/commits\/[0-9a-f]{40}\/statuses\?per_page=100&page=1$/.test(key)) return []; // Ordinary historical PR without stack receipts.
    assert.ok(responses.has(key), 'Unexpected read ' + key);
    return responses.get(key);
  };
  const run = () => integrationGate(pr, { board, number: pr.number, title: pr.title, openPrs: [pr] }, list, read);
  function sync() {
    const main = pr.base.sha, previous = commits.at(-1);
    const detail = add(7, 'Merge approved CI changes\n\nAgent: chat-912454#wnmf', [], main);
    pr.commits++;
    pr.head.sha = detail.sha;
    open[0] = structuredClone(pr);
    const updated = { ...rule, sha: oid(202) };
    tree(oid(42), [rule]);
    tree(oid(43), [updated]);
    const previousTree = responses.get('/git/trees/' + previous.commit.tree.sha + '?recursive=1');
    const merged = previousTree.tree.map(e => ({ ...(e.path === rule.path ? updated : e) }));
    tree(detail.commit.tree.sha, merged);
    responses.set('/git/ref/heads/main', { ref: 'refs/heads/main', object: { sha: main } });
    responses.set('/compare/' + previous.sha + '...' + main, { base_commit: { sha: previous.sha },
      merge_base_commit: { sha: oid(41), commit: { tree: { sha: oid(42) } } } });
    responses.set('/git/commits/' + main, { sha: main, tree: { sha: oid(43) } });
    return merged;
  }
  return { pr, open, board, closed, records, commits, files, comments, repair, requests, run, sync, status,
    oid, add, tree, responses, owner, repo };
}

test('Android admits one verified repair after all five task squashes and discovers the open PR and A38 by API', async () => {
  for (const number of [900001, 900011]) {
    const x = androidDelivery({ number, a38: number + 1 });
    x.board.A41.scope_open = true; // A41 retains eight explicit paths on the live board.
    x.closed.push({ ...x.closed[0], number: 900003, merged: false, merged_at: null });
    const result = await x.run();
    assert.deepEqual(result.failures, []);
    assert.equal(result.tasks.length, 5);
    assert.deepEqual(result.repairs, [x.repair.sha]);
    assert.deepEqual(result.syncs, []);
    assert.equal(boardTaskFor(number, x.pr.title, x.board), null);
    for (const task of x.records) {
      assert.ok(x.requests.includes('/pulls/' + task.number));
      assert.ok(x.requests.includes('/commits/' + task.merge_commit_sha));
    }
    assert.ok(x.requests.includes('/commits/' + x.repair.sha));
    assert.ok(x.requests.includes('/actions/runs/101'));
  }
});

test('a pure main sync needs the same five verified tasks and changes no application blobs', async () => {
  const x = androidDelivery();
  x.commits.pop();
  x.pr.commits--;
  x.sync();
  const result = await x.run();
  assert.deepEqual(result.failures, []);
  assert.deepEqual(result.repairs, []);
  assert.deepEqual(result.syncs, [x.pr.head.sha]);
  assert.ok(x.requests.includes('/git/ref/heads/main'));
  assert.ok(!x.requests.includes('/actions/runs/101'));
});

test('the gate verifies both the repair and any subsequent approved main sync', async () => {
  const x = androidDelivery();
  const merged = x.sync();
  const result = await x.run();
  assert.deepEqual(result.failures, []);
  assert.deepEqual(result.repairs, [x.repair.sha]);
  assert.deepEqual(result.syncs, [x.pr.head.sha]);
  assert.ok(x.requests.includes('/git/ref/heads/main'));
  merged[0].sha = 'f'.repeat(40);
  assert.ok((await x.run()).failures.length, 'a sync changed an application blob');
  for (const change of [
    y => { y.status.state = 'pending'; },
    y => { y.repair.commit.message = 'unsigned'; },
    y => { y.repair.files[0].filename = 'other/code.kt'; },
    y => { y.repair.parents[0].sha = y.commits[2].sha; },
  ]) {
    const y = androidDelivery();
    change(y);
    assert.ok((await y.run()).failures.length, String(change));
  }
});

async function rejectedBeforeRepair(change) {
  const x = androidDelivery();
  change(x);
  assert.ok((await x.run()).failures.length, String(change));
  assert.ok(!x.requests.includes('/commits/' + x.repair.sha), 'repair read before the task prefix passed: ' + change);
}

test('identity must match the owner, Android repository, title, refs and a single live unassigned PR', async () => {
  for (const change of [
    x => x.pr.user.login = 'other', x => x.pr.user.id++, x => x.pr.title += ' copy',
    x => x.pr.base.ref = 'release', x => x.pr.head.ref += '-preview', x => x.pr.state = 'closed',
    x => x.pr.base.repo.full_name = 'other/' + R, x => x.pr.head.repo.full_name = 'other/' + R,
    x => x.pr.base.repo.id++, x => x.pr.head.repo.id++, x => x.pr.head.repo.id = ++x.pr.base.repo.id,
    x => x.board.A36.pr = x.pr.number, x => x.open.pop(), x => x.open.push(structuredClone(x.pr)),
    x => x.open[0].number++, x => x.open[0].head.sha = x.commits[4].sha,
    x => x.open[0].head.ref += '-other', x => x.open[0].base.ref = 'dev',
  ]) await rejectedBeforeRepair(change);
});

test('a repair rejects incomplete or reordered history and interleaved or untrusted squashes', async () => {
  for (const change of [
    x => x.pr.commits++, x => x.commits.pop(), x => x.commits.splice(0),
    x => { x.commits.shift(); x.pr.commits--; }, x => x.commits.splice(1, 2, x.commits[2], x.commits[1]),
    x => x.commits[0].parents[0].sha = 'e'.repeat(40), x => x.commits[1].parents.push({ sha: x.commits[0].sha }),
    x => x.commits[3].parents[0].sha = x.commits[1].sha, x => x.commits[4].parents.pop(),
    x => x.closed.pop(), x => x.closed.push(structuredClone(x.closed[0])),
    x => x.closed[1].merged_at = null, x => x.closed[2].number++, x => x.closed[2].base.ref = 'main',
    x => x.closed[0].head.ref += '-other', x => x.closed[4].head.ref = 'task/A38-other',
    x => { x.closed[4].title = x.records[4].title = 'A36 Repeated component'; },
    x => { x.board.A36.pr = 81; x.closed[2].title = x.records[2].title = 'rules: renamed component'; },
    x => { x.commits.splice(3, 0, { ...x.repair, sha: 'e'.repeat(40) }); x.pr.commits++; },
    x => { x.sync(); x.closed.push({ ...x.closed[3], merge_commit_sha: x.commits.at(-1).sha }); },
  ]) await rejectedBeforeRepair(change);
});

test('component records from the API must confirm the merged branch, base, repository, head and squash', async () => {
  for (const change of [
    x => x.records[1].merged = false, x => x.records[1].merged_at = null, x => x.records[1].state = 'open',
    x => x.records[0].body += ' changed', x => x.records[0].title += ' changed',
    x => x.records[4].number++, x => x.records[1].merged_at = '2026-12-17T23:00:00Z',
    x => x.records[2].head.sha = x.commits[0].sha, x => x.records[2].merge_commit_sha = x.commits[0].sha,
    x => x.records[3].base.ref = 'main', x => x.records[3].base.repo.id++, x => x.records[3].head.repo.id++,
    x => { x.records[4].head.ref = x.closed[4].head.ref = 'task/A38-future'; },
    x => { x.records[1].head.ref = x.closed[1].head.ref = 'task/A37-future'; },
    x => x.commits[3].commit.tree.sha = 'incomplete',
  ]) await rejectedBeforeRepair(change);
});

test('each original task retains its own Scope, Agent line and trusted Ready for the exact task head', async () => {
  for (let i = 0; i < 5; i++) {
    await rejectedBeforeRepair(x => { x.comments[x.closed[i].number] = []; });
    await rejectedBeforeRepair(x => { x.comments[x.closed[i].number][0].author_association = 'NONE'; });
    await rejectedBeforeRepair(x => { x.closed[i].head.sha = x.records[i].head.sha = x.commits[i].sha; });
    await rejectedBeforeRepair(x => { x.closed[i].body = x.records[i].body = 'Missing task line'; });
    await rejectedBeforeRepair(x => { x.files[x.closed[i].number] = x.files[x.closed[(i + 1) % 5].number]; });
  }
});

test('a task-only sequence still uses the existing gate without a repair or a cycle', async () => {
  const x = androidDelivery();
  x.commits.pop();
  x.pr.commits--;
  x.pr.head.sha = x.commits.at(-1).sha;
  x.open.length = 0;
  assert.deepEqual((await x.run()).failures, []);
  assert.deepEqual(x.requests, []);
  const duplicate = x.commits.splice(1, 1, x.commits[0]);
  assert.deepEqual((await x.run()).failures.map(f => f.rule), ['INTEGRATION-HISTORY']);
  x.commits[1] = duplicate[0];
  x.comments[68].length = 0;
  assert.ok((await x.run()).failures.some(f => f.rule === 'INTEGRATION-READY'));
});

test('A41 open Scope still requires every listed source and destination path before a repair', async () => {
  function setA41(x, files) {
    // Bug tasks have scope_open on the board and still name specific permitted files.
    x.board.A41 = { ...x.board.A41, scope_open: true, scope: ['A41/code.kt', 'A41/display.kt'] };
    x.files[92] = files;
  }
  const allowed = androidDelivery();
  setA41(allowed, [{ ...f('A41/display.kt', 'renamed'), previous_filename: 'A41/code.kt' }]);
  assert.deepEqual((await allowed.run()).failures, []);
  for (const files of [
    [f('A41/unlisted.kt')],
    [{ ...f('A41/code.kt', 'renamed'), previous_filename: 'A41/unlisted.kt' }],
    [{ ...f('A41/unlisted.kt', 'renamed'), previous_filename: 'A41/code.kt' }],
  ]) {
    const x = androidDelivery();
    setA41(x, files);
    assert.ok((await x.run()).failures.length, JSON.stringify(files));
    assert.ok(!x.requests.includes('/commits/' + x.repair.sha));
    x.commits.pop();
    x.pr.commits--;
    x.pr.head.sha = x.commits.at(-1).sha;
    assert.deepEqual((await x.run()).failures, [], 'the existing task-only path still honours open Scope');
  }
  await rejectedBeforeRepair(x => { setA41(x, [f('A41/code.kt')]); x.board.A41.scope = []; });
  await rejectedBeforeRepair(x => { setA41(x, []); });
});

// A distinct task after the original five. The PR list, GET, committed tree,
// reviewed tree, files and focused status are independent API responses.
function laterDelivery({ afterRepair = true } = {}) {
  const x = androidDelivery();
  if (!afterRepair) x.commits.pop();
  const { oid, responses } = x;
  const entries = detail => responses.get('/git/trees/' + detail.commit.tree.sha + '?recursive=1').tree;
  function extend(n, message, files, update) {
    const previous = x.commits.at(-1);
    const detail = x.add(n, message, structuredClone(files));
    const actual = structuredClone(entries(previous));
    update(actual);
    x.tree(detail.commit.tree.sha, actual);
    x.pr.commits = x.commits.length;
    x.pr.head.sha = detail.sha;
    x.open[0] = structuredClone(x.pr);
    return { detail, actual, previous };
  }
  function task(n) {
    const id = 'A' + n, number = 800000 + n, head = oid(300 + n), title = id + ' feature';
    const agent = 'chat-3#n4k8';
    const path = id + '/feature.kt', file = { ...f(path), sha: oid(400 + n) };
    const message = title + ' (#' + number + ')\n\nTask: ' + id + '\nAgent: ' + agent +
      '\nApproved by: no review (integration branch: gate and three focused runs passed)\nMerged by CI (scripts/ci/approve.mjs).';
    const result = extend(n, message, [file], tree => tree.push({ path, mode: '100644', type: 'blob', sha: file.sha }));
    result.detail.commit.verification = { verified: true };
    result.detail.commit.committer = { name: 'GitHub' };
    const pr = { ...structuredClone(x.records[0]), number, title, body: 'Task: ' + id + ' · Agent: ' + agent +
      '\n\nFocused tests: BrowserStateInstrumentation', merge_commit_sha: result.detail.sha,
      head: { repo: { ...x.repo }, ref: 'task/' + id + '-feature', sha: head } };
    x.closed.push(pr);
    x.board[id] = { repo: R, scope: [id + '/**'], done: true, lane: 'roadmap', pr: null };
    const record = { ...structuredClone(pr), changed_files: 1, merged_by: { ...x.owner, type: 'User' } };
    responses.set('/pulls/' + number, record);
    x.files[number] = [file];
    const created_at = '2026-12-17T20:00:00Z';
    x.comments[number] = [{ created_at, author_association: 'OWNER', body: 'Ready · Head: ' + head + '\nAgent: chat-912454#wnmf' }];
    const reviewed = structuredClone(result.actual);
    x.tree(oid(500 + n), reviewed);
    responses.set('/git/commits/' + head, { sha: head, tree: { sha: oid(500 + n) } });
    const status = { ...x.status, created_at, id: 600 + n, state: 'success', description: '3 of 3 passed',
      target_url: 'https://github.com/' + x.repo.full_name + '/actions/runs/' + (600 + n) };
    const run = { ...structuredClone(responses.get('/actions/runs/101')), id: status.id, conclusion: 'success' };
    responses.set('/commits/' + head + '/status', { sha: head, statuses: [status] });
    responses.set('/actions/runs/' + status.id, run);
    return { ...result, id, pr, record, reviewed, file, status, focusedRun: run, ready: x.comments[number][0] };
  }
  const more = task(42);
  function fix(cycle = true) {
    const changed = { ...more.file, status: 'modified', sha: oid(700) };
    const result = extend(9, x.repair.commit.message, [changed], tree => {
      tree.find(e => e.path === changed.filename).sha = changed.sha;
    });
    const sha = more.detail.sha;
    responses.set('/commits/' + sha + '/status', { sha, statuses: cycle ? [x.status] : [] });
    return result.detail;
  }
  return { ...x, ...more, integration: x.pr, entries, task, fix };
}

test('a sixth task is verified even without repairs, then adds its own Scope for a new cycle', async () => {
  const a = laterDelivery({ afterRepair: false });
  a.board.A42.done = false; // Foreman may not have recorded the merge yet.
  const r = await a.run();
  assert.deepEqual(r.failures, []);
  assert.deepEqual(r.repairs, []);
  assert.equal(r.tasks.length, 6);
  assert.ok(a.requests.includes('/pulls/' + a.record.number));
  assert.ok(a.requests.includes('/git/commits/' + a.record.head.sha));
  a.detail.commit.message = 'ordinary commit';
  assert.ok((await a.run()).failures.length);
  const x = laterDelivery();
  const second = x.fix();
  x.task(43);
  const all = await x.run();
  assert.deepEqual(all.failures, []);
  assert.equal(all.tasks.length, 7);
  assert.deepEqual(all.repairs, [x.repair.sha, second.sha]);
  assert.deepEqual(all.syncs, []);
});

test('a later task does not authorize an earlier repair or reuse old task, repair or sync statuses', async () => {
  const x = laterDelivery();
  x.fix(false);
  assert.match((await x.run()).failures[0].msg, /No completed CI cycle/);
  const y = laterDelivery();
  y.repair.files[0].filename = 'A42/early.kt';
  y.entries(y.repair)[0].path = 'A42/early.kt';
  assert.match((await y.run()).failures[0].msg, /outside explicit component Scope/);
  const z = laterDelivery();
  z.sync();
  const sync = z.commits.at(-1).sha;
  z.responses.set('/commits/' + sync + '/status', { sha: sync, statuses: [] });
  z.fix();
  const valid = await z.run();
  assert.deepEqual(valid.failures, []);
  assert.deepEqual(valid.syncs, [sync]);
  z.responses.get('/commits/' + sync + '/status').statuses = [{ ...z.status, state: 'pending' }];
  assert.match((await z.run()).failures[0].msg, /No completed CI cycle/);
});

test('later tasks require unique confirmed merges, exact board and branch identity, and a trusted matching Ready', async () => {
  for (const mutate of [
    x => x.closed.push(structuredClone(x.pr)), x => x.record.number++, x => x.record.merged = false,
    x => x.record.merged_by.id++, x => x.record.merged_by.login += '-other', x => x.record.merged_by.type = 'Bot',
    x => x.record.head.repo.id++, x => x.record.head.ref += '-other', x => x.record.base.ref = 'main',
    x => x.record.head.sha = x.pr.head.sha = x.closed[1].head.sha,
    x => x.board.A42.repo = 'other', x => x.board.A42.lane = 'control', x => x.board.A42.pr = 999999,
    x => { x.board.A42.pr = x.pr.number; x.record.title = x.pr.title = 'A36 alias'; },
    x => x.record.body = x.pr.body = x.pr.body.replace('Task: A42', 'Task: A36'),
    x => x.record.body = x.pr.body = x.pr.body.split('\n')[0],
    x => x.record.body += ' edited', x => x.record.merge_commit_sha = x.repair.sha,
    x => x.record.user.login = 'other', x => x.pr.user.id++, x => x.pr.head.ref = x.record.head.ref = 'integration/other',
    x => x.ready.author_association = 'NONE', x => x.ready.body = x.ready.body.replace('chat-912454', 'unsigned'),
    x => x.ready.created_at = '2026-12-18T01:00:00Z', x => delete x.ready.created_at,
    x => x.ready.body = x.ready.body.replace(x.record.head.sha, x.repair.sha),
    x => { x.ready.created_at = '2026-12-19T00:00:00Z'; x.ready.updated_at = '2026-12-19T00:00:01Z'; },
  ]) {
    const x = laterDelivery();
    mutate(x);
    assert.ok((await x.run()).failures.length, String(mutate));
  }
});

test('bot message, one ordered parent, exact focused 3/3 result and completed workflow must agree', async () => {
  const noReview = 'no review (integration branch: gate and three focused runs passed)';
  const withOrder = laterDelivery();
  withOrder.detail.commit.message = withOrder.detail.commit.message.replace(noReview, 'codex-R-A42-1 (order R-A42-1)');
  assert.deepEqual((await withOrder.run()).failures, []);
  for (const mutate of [
    x => x.detail.parents.pop(), x => x.detail.parents.push({ sha: x.oid(18) }),
    x => x.detail.parents[0].sha = x.commits[4].sha, x => x.detail.commit.message += '\nUnrelated',
    x => x.detail.commit.message = x.detail.commit.message.replace('Task: A42', 'Task: A43'),
    x => x.detail.commit.message = x.detail.commit.message.replace('chat-3', 'chat-4'),
    x => x.detail.commit.message = x.detail.commit.message.replace('#800042', '#800043'),
    x => x.detail.commit.message = x.detail.commit.message.replace(noReview, 'codex-R-A42-1 (order R-A42-2)'),
    x => x.detail.commit.message = x.repair.commit.message,
    x => x.detail.commit.committer.name = 'other', x => x.detail.commit.verification.verified = false,
    x => x.status.created_at = '2026-12-19T00:00:00Z', x => delete x.status.created_at,
    x => x.status.description = '2 of 3 passed', x => x.status.context = 'browser-device',
    x => x.status.state = 'pending', x => x.status.target_url += '/other',
    x => x.responses.get('/commits/' + x.pr.head.sha + '/status').sha = x.repair.sha,
    x => x.focusedRun.status = 'in_progress', x => x.focusedRun.conclusion = 'failure',
    x => x.focusedRun.workflow_id++, x => x.focusedRun.repository.id++,
  ]) {
    const x = laterDelivery();
    mutate(x);
    assert.ok((await x.run()).failures.length, String(mutate));
  }
});

test('every later task file must be in its own explicit scope and match the reviewed blob, mode and squash delta', async () => {
  for (const mutate of [
    x => x.record.changed_files++, x => delete x.record.changed_files,
    x => x.files[x.pr.number].pop(), x => x.file.sha = x.oid(390), x => x.file.status = 'modified',
    x => x.file.previous_filename = 'A42/other', x => x.file.filename = 'A36/code.kt',
    x => { x.board.A42.scope_open = true; x.board.A42.scope = ['A42/only-here']; },
    x => { x.board.A42.scope = ['**']; x.file.previous_filename = '.github/workflows/gate.yml'; },
    x => x.reviewed.at(-1).mode = '100755', x => x.reviewed.pop(),
    x => x.actual.push({ ...x.actual[0], path: 'A42/undeclared.kt' }),
    x => x.actual[0].sha = x.oid(392), x => x.actual.at(-1).sha = x.oid(393),
    x => x.actual.at(-1).mode = x.reviewed.at(-1).mode = '120000',
    x => x.responses.get('/git/commits/' + x.record.head.sha).sha = x.oid(394),
    x => x.responses.get('/git/trees/' + x.detail.commit.tree.sha + '?recursive=1').truncated = true,
  ]) {
    const x = laterDelivery();
    mutate(x);
    assert.ok((await x.run()).failures.length, String(mutate));
  }
});

test('renamed and deleted files are checked at both ends of a later task', async () => {
  for (const status of ['renamed', 'removed', 'modified']) {
    const x = laterDelivery({ afterRepair: false });
    const original = x.entries(x.previous);
    const before = { ...original[0], path: status === 'renamed' ? 'A42/old.kt' : x.file.filename };
    original.push(before);
    x.file.status = status;
    if (status === 'renamed') x.file.previous_filename = before.path;
    if (status === 'removed') { x.file.sha = before.sha; x.actual.pop(); x.reviewed.pop(); }
    assert.deepEqual((await x.run()).failures, [], status);
    if (status === 'renamed') {
      x.file.previous_filename = before.path = 'A36/other.kt';
    } else {
      x.reviewed.push({ ...before });
    }
    assert.ok((await x.run()).failures.length, status);
  }
});

test('a later Android task cannot replace an original component in a short task-only draft', async () => {
  const x = laterDelivery({ afterRepair: false });
  x.commits.splice(4, 1);
  x.detail.parents[0].sha = x.commits[3].sha;
  x.integration.commits--;
  x.open[0].commits--;
  const draft = x.open[0];
  const integrationRecord = x.responses.get('/pulls/' + x.pr.number);
  assert.equal(integrationRecord.merge_commit_sha, x.detail.sha);
  // Keep the integration PR and all other counts internally consistent.
  const outcome = await x.run();
  assert.equal(draft.commits, 5);
  assert.equal(outcome.failures[0].rule, 'INTEGRATION-PR');
});

test('rename sources remain subject to dependencies as well as Scope and protected paths', async () => {
  const x = laterDelivery({ afterRepair: false });
  x.file.status = 'renamed';
  x.file.previous_filename = 'A42/build.gradle';
  x.entries(x.previous).push({ ...x.actual[0], path: x.file.previous_filename });
  assert.ok((await x.run()).failures.some(f => f.rule === 'DEPENDENCIES'));
});

// A stack whose task was tested on the lower source, then landed unchanged by
// squash. GitHub's three-dot file list also contains the lower task's source.
async function retargeted(index, repair=false) {
  const x=androidDelivery({a38:108});
  const {oid,records,files,commits,closed,responses}=x;
  const task=records[index], lower=records[index-1];
  const fork=commits[index-2], before=commits[index-1], after=commits[index];
  if (!repair) {
    commits.splice(index+1);
    x.pr.commits=commits.length;
    x.pr.head.sha=after.sha;
    x.open[0]=structuredClone(x.pr);
  }
  task.body=closed[index].body+='\nFocused tests: Upper';
  const source={...task,base:lower.head,state:'open',merged:false};
  const selected=stackSelection(source,selection(source,'Upper'),{...lower,state:'open'});
  const statuses=[];
  await launch(selected,[], 'main',200,async (_,path,body)=>{
    if (path.includes('/statuses/')) statuses.unshift({...body,target_url:'https://github.com/'+x.repo.full_name+'/actions/runs/200',id:statuses.length+1,creator:{login:'github-actions[bot]'}});
  });
  responses.set('/commits/'+task.head.sha+'/statuses?per_page=100&page=1',statuses);
  const raw=[{...files[lower.number][0],sha:oid(620)},{...files[task.number][0],sha:oid(621)}];
  files[task.number]=raw;
  task.changed_files=raw.length;
  function detail(sha,tree,parents) {
    responses.set('/git/commits/'+sha,{sha,tree,parents});
  }
  detail(lower.head.sha,before.commit.tree,fork.parents);
  detail(task.head.sha,after.commit.tree,[{sha:lower.head.sha}]);
  for (const c of [fork,before,after]) detail(c.sha,c.commit.tree,c.parents);
  for (const [i,c] of [fork,before,after].entries()) x.tree(c.commit.tree.sha,
    raw.slice(0,i).map(f=>({type:'blob',mode:'100644',path:f.filename,sha:f.sha})));
  function compare(sha,base,extra={}) {
    responses.set('/compare/'+sha+'...'+task.head.sha+'?per_page=1',
      {base_commit:{sha},merge_base_commit:{sha:base},...extra});
  }
  compare(before.sha,fork.sha);
  compare(lower.head.sha,lower.head.sha,{status:'ahead',ahead_by:1,behind_by:0,files:[{...raw[1]}]});
  return {...x,task,lower,raw,statuses};
}
test('authenticate the A36, A41 and A38 squash even in task-only draft prefixes', async () => {
  for (const index of [2,3,4]) {
    const x=await retargeted(index);
    assert.deepEqual((await x.run()).failures,[]);
    for (const t of [x.lower,x.task]) assert.ok(x.requests.includes('/pulls/'+t.number));
    for (const mutate of [
      y=>y.task.changed_files++, y=>y.task.merged=false, y=>y.task.head.sha=y.oid(95),
      y=>y.task.title+=' other', y=>y.lower.body+=' different', y=>y.statuses.splice(0),
      y=>y.raw[0].filename='ci/gate.json',
    ]) {
      const y=await retargeted(index);
      mutate(y);
      assert.ok((await y.run()).failures.length,String(mutate));
    }
  }
});
test('authenticate a stacked fixed component again in a full repair sequence',async()=>{
  const x=await retargeted(2,true);
  assert.deepEqual((await x.run()).failures,[]);
  x.statuses.length=0;
  assert.ok((await x.run()).failures.some(f=>f.rule==='TASK-SCOPE'));
});

const biometricPath='android/app/src/test/java/io/github/mymayankyadav/lemma/A23EntryResourcesTest.java';
const main116='70cc08a4942abd5f552d189041a49ece4b61d381';
function prefixDelivery(count,{full=false,biometric=true}={}) {
  const x=androidDelivery({a38:108});
  const {oid,pr,commits,open,responses}=x;
  const suffix=commits.splice(count), anchor=commits.at(-1);
  const original={type:'blob',mode:'100644',path:biometricPath,sha:'56e7c14dea2c6ee99e0674aebd0c1f5b50cf4d3d'};
  const actual={...original,sha:'79e7aa248c29111f0074c09388d0694ad4c7b571'};
  const before=[
    {type:'blob',mode:'100644',path:'A35/code.kt',sha:oid(306)},
    {type:'blob',mode:'100644',path:'scripts/ci/gate.mjs',sha:oid(201)},
  ];
  if (biometric) before.push({...original});
  x.tree(anchor.commit.tree.sha,before);
  pr.commits=commits.length;
  const merged=x.sync(), sync=commits.at(-1);
  const data=h=>responses.get('/git/trees/'+h+'?recursive=1');
  const base=data(oid(42)).tree, incoming=data(oid(43)).tree;
  const proof={base_commit:{sha:main116},merge_base_commit:{sha:main116},behind_by:0,ahead_by:2,status:'ahead'};
  if (biometric) {
    base.push({...original});
    incoming.push({...actual});
    Object.assign(merged[2],actual);
    responses.set('/compare/'+main116+'...'+pr.base.sha,proof);
  }
  if (full) {
    suffix[0].parents[0].sha=sync.sha;
    commits.push(...suffix);
    pr.head.sha=commits.at(-1).sha;
    pr.commits=commits.length;
    open[0]=structuredClone(pr);
  }
  return {...x,merged,before,base,incoming,proof,sync,data};
}

test('a verified main sync preserves the next original component in every partial Android draft',async()=>{
  for(const count of [1,2,3,4]) {
    for(const biometric of [true,false]) {
      const x=prefixDelivery(count,{biometric});
      const result=await x.run();
      assert.deepEqual(result.failures,[]);
      assert.equal(result.tasks.length,count);
      assert.deepEqual(result.syncs,[x.sync.sha]);
      assert.deepEqual(result.repairs,[]);
      assert.ok(!x.requests.some(p=>p.includes('/actions/runs/')));
    }
    const y=prefixDelivery(count,{full:true});
    const result=await y.run();
    assert.deepEqual(result.failures,[]);
    assert.equal(result.tasks.length,5);
    assert.deepEqual(result.syncs,[y.sync.sha]);
    assert.deepEqual(result.repairs,[y.repair.sha]);
    y.status.state='pending';
    assert.ok((await y.run()).failures.length,'a sync cannot supply cycle credit');
  }
});

test('only #116’s exact assertion transition and approved ancestry can accompany the CI sync',async()=>{
  for (const mutate of [
    x=>x.proof.behind_by=1,x=>x.proof.status='diverged',x=>x.proof.ahead_by=0,
    x=>x.proof.base_commit.sha=x.oid(99),x=>x.proof.merge_base_commit.sha=x.oid(99),
    x=>x.responses.delete('/compare/'+main116+'...'+x.pr.base.sha),
    x=>x.before[2].sha=x.oid(20),x=>x.base[1].sha=x.oid(20),
    x=>x.incoming[1].sha=x.merged[2].sha=x.oid(75),
    x=>x.merged[2].sha=x.base[1].sha,x=>x.before[2].mode='100755',
    x=>x.incoming[1].mode=x.merged[2].mode='100755',
    x=>x.before[2].path=x.base[1].path=x.incoming[1].path=x.merged[2].path='android/app/src/test/java/OtherTest.java',
    x=>x.incoming.push({...x.incoming[1],path:'app/browser/src/main/AndroidManifest.xml'}),
    x=>x.merged.push({...x.merged[2],path:'app/browser/kit.sha'}),
    x=>x.incoming.splice(1), x=>x.merged.splice(2), x=>x.before.splice(2),
    x=>x.data(x.sync.commit.tree.sha).truncated=true, x=>delete x.data(x.oid(43)).truncated,
    x=>x.merged[0].sha=x.oid(44), x=>x.before[1].sha=x.oid(82),x=>x.merged[1].mode='100755',
  ]) {
    const x=prefixDelivery(1);
    mutate(x);
    assert.ok((await x.run()).failures.length,String(mutate));
  }
});

test('an intervening main sync cannot replace any task, authorize an early repair or bypass Ready',async()=>{
  for(const mutate of [
    x=>x.sync.parents.reverse(), x=>x.sync.parents.pop(),x=>x.sync.parents.push({sha:x.oid(80)}),
    x=>x.sync.commit.message='missing trailer', x=>x.sync.commit.message+='\nAgent: chat-912454#wnmf',
    x=>x.open[0].head.sha=x.oid(80),x=>x.open.splice(0),
    x=>x.files[68][0].filename='outside.txt', x=>x.comments[68].splice(0),
    x=>x.records[0].head.sha=x.oid(97), x=>x.closed[0].merged_at=null,
    x=>x.responses.delete('/git/ref/heads/main'),
    x=>x.responses.set('/commits/'+x.sync.sha,{...x.sync,parents:[x.sync.parents[0],{sha:x.oid(46)}]}),
    x=>{x.repair.parents[0].sha=x.sync.sha;x.commits.push(x.repair);x.pr.head.sha=x.repair.sha;
      x.pr.commits++;x.open[0]=structuredClone(x.pr);},
  ]) {
    const x=prefixDelivery(1);
    mutate(x);
    assert.ok((await x.run()).failures.length,String(mutate));
  }
  const x=prefixDelivery(1,{full:true});
  x.commits[2].parents[0].sha=x.commits[0].sha;
  assert.ok((await x.run()).failures.length);
});

function docsDelivery(afterTask = false) {
  const x = laterDelivery({ afterRepair: false });
  const doc = afterTask ? x.task(43) : x;
  const { id, pr, record, detail, reviewed, actual, file } = doc;
  const path = 'docs/current/' + id + '.md';
  x.board[id].scope = [path];
  pr.body = record.body = pr.body.split('\n')[0];
  file.filename = detail.files[0].filename = actual.at(-1).path = reviewed.at(-1).path = path;
  detail.commit.message = detail.commit.message.replace('gate and three focused runs passed',
    'gate and pr-gate passed for task documentation only');
  const checks = ['gate','pr-gate'].map(name => ({ name, head_sha: pr.head.sha, app: { slug: 'github-actions' },
    status: 'completed', conclusion: 'success', started_at: '2026-12-17T19:58:00Z', completed_at: '2026-12-17T19:59:00Z' }));
  x.responses.delete('/commits/' + pr.head.sha + '/status');
  x.responses.set('/commits/' + pr.head.sha + '/check-runs?filter=all&per_page=100', { total_count: 2, check_runs: checks });
  return { ...x, checks };
}

test('replay verifies documentation at either side of an ordinary later task with its own focused proof', async () => {
  for (const after of [false,true]) {
    const x = docsDelivery(after);
    if (!after) x.task(43);
    const result = await x.run();
    assert.deepEqual(result.failures, []);
    assert.equal(result.tasks.length, 7);
    assert.ok(x.requests.includes('/commits/' + x.checks[0].head_sha + '/check-runs?filter=all&per_page=100'));
    assert.equal(x.requests.filter(path => path.endsWith('/status')).length, 1);
  }
});

test('replay refuses forged documentation, timing, checks, files, scope or a substituted reviewed tree', async () => {
  for (const change of [
    x => x.detail.commit.message = x.detail.commit.message.replace('gate and pr-gate passed for task documentation only',
      'gate and three focused runs passed'),
    x => x.checks[0].conclusion = 'failure', x => x.checks[1].status = 'in_progress',
    x => x.checks[0].app.slug = 'other', x => x.checks[1].head_sha = x.oid(400),
    x => x.checks[0].completed_at = '2026-12-19T00:00:00Z', x => x.checks.pop(),
    x => x.actual.at(-1).mode = '120000', x => x.reviewed.at(-1).sha = x.oid(404),
    x => x.actual[0].sha = x.oid(701), x => x.file.previous_filename = 'old.md',
    x => x.board.A42.scope = ['A42/**'], x => x.ready.created_at = '2026-12-19T01:00:00Z',
    x => x.pr.body = x.record.body += '\nFocused tests:',
  ]) {
    const x = docsDelivery();
    change(x);
    assert.ok((await x.run()).failures.length, String(change));
  }
  const ordinary = laterDelivery();
  ordinary.pr.body = ordinary.record.body = ordinary.pr.body.split('\n')[0];
  ordinary.board.A42.scope.push('docs/current/A42.md');
  assert.ok((await ordinary.run()).failures.length); // prior 3/3 cannot replace an omitted selector on code
});
