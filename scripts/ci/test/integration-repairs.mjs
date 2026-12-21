// SPDX-License-Identifier: MPL-2.0
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { checkRepairSequence } from '../integration-repairs.mjs';
import { repoPath } from '../lib.mjs';

const sha = n => n.toString(16).padStart(40, '0');
const anchor = sha(1), anchorTree = sha(101);
const agent = 'Agent: chat-912454#wnmf';
const repo = 'Mymayankyadav/lemma-android';
const focused = 'browser-device-focused', full = 'browser-device';
const app = 'app/browser/src/main/java/Mini.java', rule = 'scripts/ci/gate.mjs';
const file = (path, n, mode = '100644') => ({ path, type: 'blob', mode, sha: sha(n) });
const clone = entries => entries.map(e => ({ ...e }));

// All SHA lookups are independent. Changing a child tree must not mutate a parent or its file report.
function fixture() {
  const commits = [], responses = new Map(), requests = [];
  const board = {
    A35: { repo: 'lemma-android', scope_open: false, scope: ['app/browser/**', 'walk/**'] },
    A41: { repo: 'lemma-android', scope_open: true, scope: ['docs/current/A41.md'] },
    OTHER: { repo: 'lemma-android', scope_open: false, scope: ['other/**'] },
    FOREIGN: { repo: 'lemma-browser', scope_open: false, scope: ['foreign/**'] },
  };
  const componentIds = ['A35', 'A41'];
  const put = (key, value) => { responses.set(key, value); return value; };
  const treeKey = id => `/git/trees/${id}?recursive=1`;
  const putTree = (id, tree) => put(treeKey(id), { sha: id, tree: clone(tree), truncated: false });
  const tree = id => responses.get(treeKey(id));
  const status = id => responses.get(`/commits/${id}/status`);
  const empty = id => put(`/commits/${id}/status`, { sha: id, statuses: [] });
  putTree(anchorTree, [file(app, 201), file(rule, 202), file('docs/current/A41.md', 203)]);
  empty(anchor);
  let tip = anchor, tipTree = anchorTree, statusId = 1000;
  function addCommit(entries, files, second) {
    const n = commits.length + 2;
    const id = sha(n), root = sha(n + 100);
    const parents = [{ sha: tip }];
    if (second) parents.push({ sha: second });
    const detail = put(`/commits/${id}`, { sha: id, parents, files,
      commit: { tree: { sha: root }, message: `Update Android integration\n\n${agent}` } });
    const after = putTree(root, entries);
    const before = tree(tipTree);
    commits.push({ sha: id });
    empty(id);
    tip = id; tipTree = root;
    return { id, detail, before, after };
  }
  function repair(path = app, operation = 'write') {
    const entries = clone(tree(tipTree).tree);
    const old = entries.find(e => e.path === path);
    const next = file(path, 301 + commits.length);
    const files = [{ filename: path, sha: operation === 'remove' ? old.sha : next.sha,
      status: operation === 'remove' ? 'removed' : old ? 'modified' : 'added', patch: '@@\n+adjusted' }];
    const retained = entries.filter(e => e.path !== path);
    if (operation !== 'remove') retained.push(next);
    return addCommit(retained, files);
  }
  function sync() {
    const main = sha(500), baseTree = sha(501), mainTree = sha(502);
    const base = putTree(baseTree, [file(rule, 202), file('ci/old.json', 205)]);
    // The main-only CI deletion is already absent on the integration side.
    const incoming = putTree(mainTree, [file(rule, 207, '100755'), file('.github/workflows/gate.yml', 208)]);
    const ref = put('/git/ref/heads/main', { ref: 'refs/heads/main', object: { sha: main } });
    const comparison = put(`/compare/${tip}...${main}`, { base_commit: { sha: tip },
      merge_base_commit: { sha: sha(503), commit: { tree: { sha: baseTree } } } });
    put(`/git/commits/${main}`, { sha: main, tree: { sha: mainTree } });
    const retained = tree(tipTree).tree.filter(e => e.path !== rule);
    return { ...addCommit([...retained, ...incoming.tree], [], main), main, base, incoming, comparison, ref };
  }
  function report(head = anchor, context = focused, state = 'failure') {
    const id = ++statusId;
    const description = context === focused
      ? state === 'success' ? '3 of 3 passed' : 'run 2 of 3 failed: browser device failure, plan success'
      : state === 'success' ? 'every step and runner passed' : 'browser device failure, plan success';
    const row = { id, context, state, description, target_url: `https://github.com/${repo}/actions/runs/${id}` };
    status(head).statuses.unshift(row);
    // The workflow is dispatched from main. The commit status, not run.head_sha, identifies the tested head.
    const run = put(`/actions/runs/${id}`, { id, repository: { id: 1479538925, full_name: repo },
      workflow_id: 455331072, path: '.github/workflows/browser-device.yml', event: 'workflow_dispatch',
      head_branch: 'main', head_sha: sha(500), status: 'completed', conclusion: state });
    return { row, run };
  }
  const read = async (method, url) => {
    assert.equal(method, 'GET');
    assert.ok(url.startsWith(repoPath('') + '/'));
    const key = url.slice(repoPath('').length).replace(/\/status\?per_page=100$/, '/status');
    requests.push(key);
    assert.ok(responses.has(key), `Unexpected read ${key}`);
    return responses.get(key);
  };
  const check = () => checkRepairSequence({ commits, board, componentIds, anchor, anchorTree, read });
  return { repair, sync, report, check, status, requests, responses, board };
}

async function rejected(x, msg) {
  const result = await x.check();
  assert.ok(result.issue, String(msg));
  assert.doesNotMatch(result.issue, /Unexpected read|AssertionError/, String(msg));
}

test('empty suffix makes no reads, and a focused failure authorizes exactly one repair', async () => {
  const x = fixture();
  assert.deepEqual(await x.check(), { repairs: [], syncs: [] });
  assert.deepEqual(x.requests, []);
  x.report();
  const a = x.repair();
  assert.deepEqual(await x.check(), { repairs: [a.id], syncs: [] });
  const b = x.repair();
  await rejected(x, 'reused the failure from the task squash');
  x.report(a.id);
  assert.deepEqual(await x.check(), { repairs: [a.id, b.id], syncs: [] });
});

test('full failure or review rework needs an earlier 3/3 success on this same commit', async () => {
  for (const state of ['failure', 'success']) {
    const x = fixture(), a = x.repair();
    x.report(anchor, focused, 'success'); x.report(anchor, full, state);
    x.status(anchor).statuses.reverse();
    assert.deepEqual(await x.check(), { repairs: [a.id], syncs: [] });
  }
  const invalid = [
    (x, f) => x.status(anchor).statuses.pop(),
    (x, f) => f.row.description = '2 of 3 passed',
    (x, f) => f.row.state = 'pending',
    (x, f) => f.run.status = 'in_progress',
    (x, f) => f.run.conclusion = 'failure',
    (x, f) => f.run.workflow_id++,
    (x, f, all) => f.row.id = all.row.id,
    (x, f, all) => f.row.id = all.row.id + 1,
    (x, f, all) => all.row.state = 'pending',
    (x, f, all) => all.run.conclusion = 'cancelled',
    (x, f, all) => all.run.repository.id++,
    (x, f, all) => all.row.target_url = f.row.target_url,
    (x, f, all) => all.row.description = 'selected steps passed',
  ];
  for (const change of invalid) {
    const x = fixture(); x.repair();
    const f = x.report(anchor, focused, 'success'), all = x.report(anchor, full, 'success');
    change(x, f, all);
    await rejected(x, change);
  }
});

test('missing, incomplete, foreign and cancelled evidence cannot authorize a repair', async () => {
  const invalid = [
    x => x.status(anchor).sha = sha(999),
    x => x.status(anchor).statuses = [],
    (x, s) => s.id = 0, (x, s) => s.id = 'invalid',
    (x, s) => s.state = 'error',
    (x, s) => s.state = 'pending',
    (x, s, r) => { s.state = r.conclusion = 'success'; s.description = '3 of 3 passed'; },
    (x, s) => s.description = 'run 4 of 3 failed: browser device failure, plan success',
    (x, s) => s.description = '2 of 3 passed',
    (x, s) => s.context = 'browser-device-check',
    (x, s) => s.context = 'e2e-focused',
    (x, s) => s.context = 'full-e2e',
    (x, s) => s.context = 'phone-walk',
    (x, s) => s.target_url += '?another=run',
    (x, s) => s.target_url = s.target_url.replace('lemma-android', 'lemma-browser'),
    (x, s, r) => r.id++,
    (x, s, r) => r.repository.id++,
    (x, s, r) => r.repository.full_name = 'other/lemma-android',
    (x, s, r) => r.workflow_id++,
    (x, s, r) => r.path = '.github/workflows/gate.yml',
    (x, s, r) => r.event = 'pull_request',
    (x, s, r) => r.head_branch = 'task/fixture',
    (x, s, r) => r.status = 'in_progress',
    (x, s, r) => r.conclusion = 'cancelled',
    (x, s, r) => r.conclusion = 'success',
    x => x.report(anchor, full, 'pending'),
  ];
  for (const change of invalid) {
    const x = fixture(); x.repair();
    const { row, run } = x.report();
    change(x, row, run);
    await rejected(x, change);
  }
});

test('repair identity, first parent and exactly one final Agent are required', async () => {
  const invalid = [
    d => d.sha = sha(999), d => d.commit.tree.sha = 'invalid',
    d => d.parents = [], d => d.parents[0].sha = sha(999),
    d => d.parents.push({ sha: sha(4) }, { sha: sha(5) }),
    d => d.commit.message = 'Unsigned', d => d.commit.message += '\nextra line',
    d => d.commit.message = 'Agent: chat-2#abcd', d => d.commit.message += '\n' + agent,
    d => d.commit.message = 'Co-Authored-By: GPT Model <fixture@invalid>\n\n' + agent,
  ];
  for (const change of invalid) {
    const x = fixture(); x.report();
    change(x.repair().detail);
    await rejected(x, change);
  }
});

test('only explicit component globs count, including enumerated paths on a scope_open task', async () => {
  for (const path of ['docs/current/A41.md', 'app/browser/session/kit-shell.patch', 'walk/checks.json']) {
    const x = fixture(), a = x.repair(path); x.report();
    assert.deepEqual(await x.check(), { repairs: [a.id], syncs: [] });
  }
  for (const path of ['docs/current/A42.md', 'other/File.kt', 'foreign/File.kt', 'NEXT.md', 'unlisted/File.kt']) {
    const x = fixture(); x.report(); x.repair(path);
    await rejected(x, path);
  }
});

test('a malformed or foreign component cannot extend the repair scope', async () => {
  for (const task of [null, { repo: 'lemma-browser', scope: ['app/browser/**'] },
    { repo: 'lemma-android', scope_open: true, scope: [] },
    { repo: 'lemma-android', scope: ['app/browser/**', ''] }]) {
    const x = fixture(); x.board.A35 = task; x.report(); x.repair();
    await rejected(x, JSON.stringify(task));
  }
});

test('a removal names the original blob, and a failed status can represent a timed-out run', async () => {
  const x = fixture(), a = x.repair(app, 'remove');
  x.report().run.conclusion = 'timed_out';
  assert.deepEqual(await x.check(), { repairs: [a.id], syncs: [] });
  a.detail.files[0].sha = sha(999);
  await rejected(x, 'wrong original blob');
});

test('a complete two-file change must account for every added or modified path', async () => {
  const x = fixture(), a = x.repair(); x.report();
  const path = 'walk/extra.json';
  a.after.tree.push(file(path, 904));
  a.detail.files.push({ filename: path, status: 'added', sha: sha(904), patch: '@@\n+{}' });
  assert.deepEqual(await x.check(), { repairs: [a.id], syncs: [] });
  a.detail.files[1].filename = 'walk/unreported.json';
  await rejected(x, 'a different path cannot stand in for the added file');
});

test('a matching path cannot authorize protected files, dependency metadata, manifests or the Kit pin', async () => {
  for (const path of ['AGENTS.md', '.github/workflows/gate.yml', 'ci/gate.json', rule,
    'android/scripts/check-community-apk.mjs', 'app/browser/kit.sha', 'app/browser/src/main/AndroidManifest.xml',
    'app/browser/build.gradle', 'app/browser/build.gradle.kts', 'gradle/libs.versions.toml',
    'gradle/verification-metadata.xml', 'package-lock.json', 'package.json', 'app/browser/gradle.properties',
    'android/gradle/wrapper/gradle-wrapper.properties', 'android/variables.gradle']) {
    const x = fixture(); x.board.A35.scope.push(path);
    x.report(); x.repair(path);
    await rejected(x, path);
  }
});

test('an exact file report is insufficient when a recursive tree is missing, incomplete or inconsistent', async () => {
  const invalid = [
    a => a.detail.files = [],
    a => a.detail.files.push({ ...a.detail.files[0] }),
    a => a.detail.files[0].sha = sha(999),
    a => a.detail.files[0].status = 'added',
    a => a.detail.files[0].previous_filename = 'app/browser/Old.java',
    a => a.detail.files[0].status = 'renamed',
    a => a.before.truncated = true, a => a.after.truncated = true,
    a => a.before.sha = sha(999), a => a.after.sha = sha(999),
    a => a.after.tree = clone(a.before.tree),
    a => a.after.tree.push(file('walk/unreported.json', 902)),
    a => a.after.tree.push(file('../outside', 903)),
    a => a.after.tree.push({ ...a.after.tree[0] }),
    a => a.after.tree.find(e => e.path === rule).mode = '100755',
    a => a.after.tree.find(e => e.path === rule).sha = sha(999),
    a => a.after.tree = a.after.tree.filter(e => e.path !== rule),
    a => a.after.tree.find(e => e.path === app).sha = sha(999),
    a => a.after.tree.find(e => e.path === app).type = 'tag',
    a => a.after.tree.find(e => e.path === app).mode = '120000',
    a => Object.assign(a.after.tree.find(e => e.path === app), { type: 'commit', mode: '160000' }),
  ];
  for (const change of invalid) {
    const x = fixture(); x.report(); change(x.repair());
    await rejected(x, change);
  }
});

test('the commit file-list limit is checked even if every reported item matches a tree entry', async () => {
  const x = fixture(), a = x.repair(); x.report();
  const add = n => {
    const entry = file(`walk/file-${n}.json`, 2000 + n);
    a.after.tree.push(entry);
    a.detail.files.push({ filename: entry.path, sha: entry.sha, status: 'added', patch: '@@\n+{}' });
  };
  for (let n = 1; n < 299; n++) add(n);
  assert.equal(a.detail.files.length, 299);
  assert.deepEqual(await x.check(), { repairs: [a.id], syncs: [] });
  add(299);
  await rejected(x, '300-file response may be truncated');
});

test('a sync preserves the repair cycle only until a newer sync has relevant activity', async () => {
  const x = fixture(), a = x.repair(), sync = x.sync(); x.report();
  assert.deepEqual(await x.check(), { repairs: [a.id], syncs: [sync.id] });
  const b = x.repair();
  await rejected(x, 'a bare sync cannot replace a missing cycle');
  x.report(a.id);
  const ok = { repairs: [a.id, b.id], syncs: [sync.id] };
  assert.deepEqual(await x.check(), ok);
  x.report(sync.id, 'browser-device-check');
  assert.deepEqual(await x.check(), ok);
  const f = x.report(sync.id, focused, 'pending');
  await rejected(x, 'a newer pending chain cannot fall back to an old failure');
  f.row.state = f.run.conclusion = 'success'; f.row.description = '3 of 3 passed';
  await rejected(x, 'a newer focused success must await the full result');
  x.report(sync.id, full, 'failure');
  assert.deepEqual(await x.check(), ok);
  x.repair();
  await rejected(x, 'the completed sync cycle was already consumed');
});

test('a new sync cannot borrow three focused passes from the previous SHA', async () => {
  const x = fixture(), sync = x.sync(); x.repair();
  x.report(anchor, focused, 'success'); x.report(sync.id, full, 'failure');
  await rejected(x, 'focused evidence belongs to the anchor');
});

test('main sync inherits the exact protected CI delta, including additions, removals and mode changes', async () => {
  const x = fixture(), s = x.sync();
  s.before.tree.push(file('ci/old.json', 205));
  assert.deepEqual(await x.check(), { repairs: [], syncs: [s.id] });
  const newer = sha(901);
  s.ref.object.sha = newer;
  x.responses.set(`/compare/${s.main}...${newer}`, { base_commit: { sha: s.main },
    merge_base_commit: { sha: s.main }, behind_by: 0, status: 'ahead' });
  assert.deepEqual(await x.check(), { repairs: [], syncs: [s.id] });
  x.responses.get(`/compare/${s.main}...${newer}`).behind_by = 1;
  await rejected(x, 'sync parent is not on main');
});

test('main sync rejects changed application files, stale or missing trees, conflicts and omitted CI paths', async () => {
  const invalid = [
    s => s.ref.ref = 'refs/heads/other',
    s => s.comparison.base_commit.sha = sha(999),
    s => s.comparison.merge_base_commit.commit.tree.sha = 'missing',
    s => s.before.tree.find(e => e.path === rule).sha = sha(999),
    s => s.after.tree.find(e => e.path === app).sha = sha(999),
    s => s.after.tree.find(e => e.path === rule).mode = '100644',
    s => s.after.tree = s.after.tree.filter(e => e.path !== rule),
    s => s.after.tree.push(file('walk/extra.json', 209)),
    s => s.after.tree.push(file('ci/old.json', 205)),
    s => s.incoming.truncated = true,
    s => s.base.truncated = true,
    s => s.after.truncated = true,
    s => s.base.sha = sha(999),
    s => s.incoming.tree.push(file('app/browser/App.kt', 209)),
    s => { s.incoming.tree.push(file('AGENTS.md', 210)); s.after.tree.push(file('AGENTS.md', 210)); },
    s => { s.incoming.tree = clone(s.base.tree); s.after.tree = clone(s.before.tree); },
  ];
  for (const change of invalid) {
    const x = fixture(); change(x.sync());
    await rejected(x, change);
  }
});

// The published commit metadata. The fixture models the trees around it.
const published = {
  sha: '5e2eb93030f285ee3ff9ef9dc53cabfbef82fe1c',
  tree: '10ec690cedfc3a559ce9c9bc82b64c64ebaa749c',
  parents: ['32fb9c0479b67b4cd5eb309ccb14a2ba12e47f53', 'c34c0b64aa1b592489202dab4fa3ecdea022fdc1'],
  message: 'Merge approved Android CI updates from main into integration/lemma-android\n\n' +
    'Brings in the rules changes already on main since 17 December: CI scripts, workflows, and the unit test ' +
    'that expects the approved browser biometric permission. No product file changes.\n\n' +
    'Agent: claude-C-android-sync-1',
};
function publishedSync(change = () => {}, record = structuredClone(published)) {
  change(record);
  const { sha: id, tree: root, parents: [before, main], message } = record;
  const x = fixture(), s = x.sync();
  const replace = (from, to) => {
    const value = x.responses.get(from);
    x.responses.delete(from);
    x.responses.set(to, value);
    return value;
  };
  // Give the modeled sync, its two parents and its tree the published identities.
  Object.assign(replace(`/commits/${s.id}`, `/commits/${id}`), { sha: id, parents: record.parents.map(p => ({ sha: p })),
    commit: { tree: { sha: root }, message } });
  replace(`/git/trees/${s.after.sha}?recursive=1`, `/git/trees/${root}?recursive=1`).sha = root;
  replace(`/compare/${anchor}...${s.main}`, `/compare/${before}...${main}`).base_commit.sha = before;
  replace(`/git/commits/${s.main}`, `/git/commits/${main}`).sha = main;
  s.ref.object.sha = main;
  const read = async (method, url) => {
    assert.equal(method, 'GET');
    const key = url.slice(repoPath('').length);
    assert.ok(x.responses.has(key), `Unexpected read ${key}`);
    return x.responses.get(key);
  };
  const check = () => checkRepairSequence({ commits: [{ sha: id }], board: x.board, componentIds: ['A35', 'A41'],
    anchor: before, anchorTree, read });
  return { ...s, id, check };
}

test('the published 5e2eb930 sync keeps its original actor, and no other commit can use it', async () => {
  assert.deepEqual(await publishedSync().check(), { repairs: [], syncs: [published.sha] });
  for (const change of [
    r => r.sha = sha(999), r => r.tree = sha(999), r => r.parents[0] = sha(999), r => r.parents[1] = sha(999),
    r => r.parents.pop(), r => r.message = agent, r => r.message += '\nAgent: claude-C-android-sync-1',
    r => r.message = r.message.replace('sync-1', 'sync-2'), r => r.message = 'Co-Authored-By: GPT\n' + r.message,
  ]) {
    const result = await publishedSync(change).check();
    assert.match(result.issue ?? '', /Agent trailer/, String(change));
  }
});

test('the published sync must still carry the exact approved main changes', async () => {
  for (const change of [
    s => s.after.tree.find(e => e.path === app).sha = sha(999),
    s => s.after.tree.push(file('walk/extra.json', 209)),
    s => s.incoming.tree.push(file('app/browser/App.kt', 209)),
    s => s.ref.object.sha = sha(998),
  ]) {
    const x = publishedSync();
    change(x);
    assert.match((await x.check()).issue ?? '', /approved-main sync/, String(change));
  }
});
