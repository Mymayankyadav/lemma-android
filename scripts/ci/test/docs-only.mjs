// SPDX-License-Identifier: MPL-2.0
import test from 'node:test';
import assert from 'node:assert/strict';

const repo = { id: 1479538925, full_name: 'Mymayankyadav/lemma-android' };
process.env.GITHUB_REPOSITORY = repo.full_name;
process.env.GITHUB_TOKEN = process.env.CI_BOT_TOKEN = 'fixture';
process.env.PR_NUMBER = '801';
delete process.env.GITHUB_EVENT_PATH;
delete process.env.GITHUB_STEP_SUMMARY;
const { main } = await import('../approve.mjs');
const { handle } = await import('../focused.mjs');
const { docsTask, docsFile, docsDelta } = await import('../docs-only.mjs');

const branch = 'integration/lemma-android', path = 'docs/current/AB129.md';
const owner = { login: 'Mymayankyadav', id: 69465219 };
const oid = n => n.toString(16).padStart(40, '0');
const head = oid(40), merge = oid(41);

function fixture() {
  const pr = { number: 801, state: 'open', draft: false, title: 'AB129 Device loss', user: owner,
    body: 'Task: AB129 · Agent: chat-2#k7q3', labels: [{ name: 'ready' }], changed_files: 1,
    base: { ref: branch, sha: oid(5), repo }, head: { ref: 'task/AB129-note', sha: head, repo },
    mergeable: true, merge_commit_sha: merge };
  const board = { AB129: { repo: 'lemma-android', scope: [path], done: false, lane: 'bugs', scope_open: true } };
  const integration = { number: 802, state: 'open', title: 'Integration: lemma-android', user: owner,
    base: { ref: 'main', repo }, head: { ref: branch, sha: oid(5), repo } };
  const comments = [{ author_association: 'OWNER', created_at: '2026-12-19T21:00:00Z',
    body: 'Ready · Head: ' + head + '\nAgent: chat-2#k7q3' }];
  const checks = ['gate', 'pr-gate'].map(name => ({ name, app: { slug: 'github-actions' }, head_sha: head,
    status: 'completed', conclusion: 'success', started_at: '2026-12-19T20:20:00Z', completed_at: '2026-12-19T20:23:00Z' }));
  const files = [{ filename: path, status: 'added', sha: oid(42) }];
  const closed = [], commits = [], data = {};
  const sequence = [[68, 'task/A35-mini-browser'], [82, 'task/A37-private-default-r'], [81, 'task/A36-drive-r'],
    [92, 'claude/project-thread-d78gi6'], [803, 'task/A38-drive-tasks']];
  let previous = '93424fb588f4892586b9e72662dbe7011165149a';
  for (const [i,[number,ref]] of sequence.entries()) {
    const id = ['A35','A37','A36','A41','A38'][i], sha = oid(i + 1);
    board[id] = { repo: 'lemma-android', done: true };
    const merged = { number, title: id + ' fixture', state: 'closed', merged: true, merged_at: '2026-12-19T20:00:00Z',
      merge_commit_sha: sha, base: { ref: branch, repo }, head: { ref, repo, sha: oid(10 + i) } };
    closed.push(merged);
    commits.push({ sha });
    data['/pulls/' + number] = structuredClone(merged);
    data['/commits/' + sha] = { sha, commit: { tree: { sha: oid(20 + i) } }, parents: [{ sha: previous }] };
    previous = sha;
  }
  for (const [i,sha] of [pr.base.sha,head,merge].entries()) {
    const tree = oid(24 + i);
    data['/git/commits/' + sha] = { sha, tree: { sha: tree }, parents: [{ sha: pr.base.sha },{ sha: head }] };
    data['/git/trees/' + tree] = { sha: tree, truncated: false, tree: i === 0 ? [] :
      [{ path, mode: '100644', type: 'blob', sha: files[0].sha }] };
  }
  return { pr, board, integration, comments, checks, files, closed, commits, data, writes: [], reads: [], pulls: 0 };
}

// Simulate the schedule and ordinary events, including independent list, detail, files and tree responses.
function fakeGitHub(t) {
  let f;
  t.mock.method(console, 'log', () => {});
  t.mock.method(globalThis, 'fetch', async (url, opts = {}) => {
    const u = new URL(url), route = u.pathname.replace('/repos/' + repo.full_name, '');
    const reply = v => Response.json(v);
    if (opts.method && opts.method !== 'GET') {
      f.writes.push({ method: opts.method, route, body: JSON.parse(opts.body) });
      return reply({ merged: true });
    }
    f.reads.push(route);
    if (route === '/pulls') return reply(u.searchParams.get('state') === 'closed' ?
      f.closed : u.searchParams.get('base') === 'main' ? [f.integration] : [f.pr]);
    if (route === '/pulls/801') {
      if (++f.pulls === f.changeAt) f.change(f);
      return reply(f.pr);
    }
    if (route === '/pulls/802/commits') return reply(f.commits);
    if (route === '/pulls/801/files') return reply(f.files);
    if (f.longLists && Number(u.searchParams.get('page')) < 21 &&
        (route.endsWith('/check-runs') || route === '/pulls/801/commits' || route === '/issues/801/comments')) {
      return reply(Array.from({ length: 100 }, () => ({ name: 'other', body: 'ordinary comment', commit: {} })));
    }
    if (route === '/issues/801/comments') return reply(f.comments);
    if (route.endsWith('/board/tasks.json')) return reply({ tasks: f.board });
    if (route === '') return reply({ default_branch: 'main' });
    if (route.endsWith('/status')) return reply({ statuses: [] });
    if (route.endsWith('/check-runs')) return reply({ check_runs: f.checks });
    if (route.endsWith('/issues') || route === '/pulls/801/commits') return reply([]);
    assert.ok(route in f.data, 'unexpected read ' + route);
    return reply(f.data[route]);
  });
  return (event = 'schedule') => { process.env.GITHUB_EVENT_NAME = event; return f = fixture(); };
}

test('eligible documentation uses the two current gates on Ready or recovery without dispatch or focused status', async t => {
  const reset = fakeGitHub(t);
  for (const event of ['issue_comment', 'schedule']) {
    const f = reset(event);
    await main();
    assert.equal(f.pulls, 3);
    assert.deepEqual(f.writes.map(w => [w.method,w.route]), [['PUT','/pulls/801/merge']]);
    assert.equal(f.writes[0].body.sha, head);
    assert.match(f.writes[0].body.commit_message, /gate and pr-gate passed for task documentation only/);
    assert.equal(f.reads.filter(r => r === '/pulls/801/files').length, 2);
    assert.ok(!f.reads.some(r => r.endsWith('/statuses') || r.includes('/actions/runs/')));
  }
});

test('automatic planner starts no devices and writes no status without a selector', async () => {
  const { pr } = fixture();
  const result = await handle(pr.number, { request: async (method,route) => {
    assert.equal(method,'GET');
    if (route.endsWith('/pulls/801')) return pr;
    if (route.includes('/statuses?')) return [];
    return { default_branch: 'main' };
  }, states: async () => ({ gate: 'success', 'pr-gate': 'success' }) });
  assert.equal(result.action,'none');
});

test('only the exact task document is eligible, including a real edit to an existing regular file', () => {
  const { pr,board,files } = fixture();
  assert.equal(docsTask(pr,board), 'AB129');
  const map = (sha,mode = '100644') => new Map([[path,{ type: 'blob',mode,sha }]]);
  const next = map(files[0].sha), edit = { ...files[0],status: 'modified' };
  assert.ok(docsDelta(edit,map(oid(50)),next,next));
  assert.ok(!docsDelta(edit,next,next,next));
  assert.ok(!docsDelta(edit,map(oid(50),'120000'),next,next));
  for (const change of [{ previous_filename: 'old.md' },{ status: 'removed' },{ status: 'renamed' },
    { filename: 'docs/current/AB128.md' },{ filename: 'NEXT.md' },{ filename: 'docs/current/AB129.md.bak' }]) {
    assert.ok(!docsFile('AB129',pr,[{ ...files[0],...change }]));
  }
  for (const suffix of ['\nFocused tests:', '\nFocused tests: Links', '\nfocused tests: Links', '\nFo\rcused tests: Links']) {
    assert.equal(docsTask({ ...pr,body: pr.body + suffix },board),null);
  }
  for (const ref of ['main','task/A35','integration/other']) {
    assert.equal(docsTask({ ...pr,base: { ...pr.base,ref } },board),null);
  }
});

test('a stale identity, omitted gate, incomplete prefix or hidden change cannot qualify', async t => {
  const reset = fakeGitHub(t);
  for (const change of [f => f.comments = [], f => f.checks[1].conclusion = 'skipped', f => f.checks[0].head_sha = oid(18),
    f => f.checks[1].app.slug = 'other', f => f.board.AB129.scope = [], f => f.board.AB129.done = true,
    f => f.board.AB129.pr = 802, f => f.pr.user = { ...owner,id: 1 }, f => f.pr.body = 'Task: AB130 · Agent: chat-2#k7q3',
    f => f.pr.changed_files++, f => f.pr.mergeable = null, f => f.files.push({ filename: '.github/workflows/test.yml' }),
    f => f.files[0].filename = 'src/main.kt', f => f.commits.splice(1,1), f => f.closed.pop(),
    f => f.commits.reverse(), f => f.data['/commits/' + oid(4)].parents[0].sha = oid(1),
    f => f.data['/git/commits/' + merge].parents.reverse(), f => f.data['/git/trees/' + oid(26)].tree[0].mode = '100755',
    f => f.data['/git/trees/' + oid(25)].tree[0].sha = oid(18),
    f => f.data['/git/trees/' + oid(26)].tree.push({ path: 'code.kt',mode: '100644',type: 'blob',sha: oid(29) })]) {
    const f = reset();
    change(f);
    await main();
    assert.deepEqual(f.writes, [], String(change));
  }
});

test('fresh evidence and final PR state are mandatory even after an initially eligible evaluation', async t => {
  const reset = fakeGitHub(t);
  for (const [at,change] of [[2,f => f.checks[1].conclusion = 'failure'], [2,f => f.board.AB129.done = true],
    [2,f => f.files[0].sha = oid(71)], [2,f => f.comments = []], [2,f => f.closed.pop()],
    [3,f => f.pr.body += '\nFocused tests: Links'], [3,f => f.pr.labels.push({ name: 'hold' })],
    [3,f => f.pr.head.sha = oid(15)], [3,f => f.pr.base.sha = oid(10)], [3,f => f.pr.merge_commit_sha = oid(18)]]) {
    const f = reset();
    f.changeAt = at;
    f.change = change;
    await assert.rejects(main(), /PR changed/);
    assert.deepEqual(f.writes, []);
  }
});

test('documentation recovery shares its page limit across both evaluations', async t => {
  const f = fakeGitHub(t)();
  f.longLists = true;
  await assert.rejects(main(), /documentation page budget exceeded/);
  assert.equal(f.pulls, 2);
  assert.equal(f.reads.filter(r => r.endsWith('/check-runs') ||
    r === '/pulls/801/commits' || r === '/issues/801/comments').length, 80);
  assert.deepEqual(f.writes, []);
});
