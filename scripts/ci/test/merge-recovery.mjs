// SPDX-License-Identifier: MPL-2.0
import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';

const repo = { id: 1479538925, full_name: 'Mymayankyadav/lemma-android' };
process.env.GITHUB_REPOSITORY = repo.full_name;
process.env.GITHUB_TOKEN = process.env.CI_BOT_TOKEN = 'fixture';
process.env.GITHUB_EVENT_NAME = 'schedule';
process.env.PR_NUMBER = '777'; // Must never override scheduled routing.
delete process.env.GITHUB_STEP_SUMMARY;
const { main } = await import('../approve.mjs');
const { selection, FOCUSED } = await import('../parallel-focused.mjs');
const sha = 'a'.repeat(40), other = 'b'.repeat(40), tests = 'One,Two';
const creator = { login: 'github-actions[bot]' };
const runUrl = id => 'https://github.com/' + repo.full_name + '/actions/runs/' + id;
const digest = createHash('sha256').update(tests).digest('hex');
const chain = id => FOCUSED + '/82/400/' + id;

function fixture() {
  const pr = { number: 82, user: { login: 'Mymayankyadav', id: 69465219 }, title: 'A37 Fixture',
    state: 'open', draft: false, body: 'Task: A37 · Agent: chat-2#k7q3\nFocused tests: One, Two',
    labels: [{ name: 'ready' }], base: { ref: 'integration/lemma-android', sha: other, repo },
    head: { ref: 'task/A37', sha, repo } };
  const ready = { author_association: 'COLLABORATOR', created_at: '2026-12-19T23:18:10Z',
    updated_at: '2026-12-19T23:18:10Z', body: 'Ready · Head: ' + sha + '\nAgent: chat-2#k7q3' };
  const comments = [ready, { id: 55, body: '<!-- ci-feedback:merge -->\npr-gate is skipped' }];
  const checks = ['gate', 'pr-gate'].map(name => ({ name, status: 'completed', conclusion: 'success' }));
  const rows = [], runs = {};
  const put = (context, description, state, id) => rows.unshift({ id: 1 + rows.length,
    creator, context, description, state, target_url: runUrl(id) });
  put(FOCUSED, 'parallel 82 400 ' + selection(pr, tests).key, 'pending', 400);
  for (const n of [1, 2, 3]) {
    put(chain(n), 'requested ' + digest, 'pending', 400);
    put(chain(n), digest, 'pending', 800 + n);
    put(chain(n), digest, 'success', 800 + n);
    runs[800 + n] = { id: 800 + n, actor: creator, repository: repo, path: '.github/workflows/browser-device.yml',
      workflow_id: 455331072, event: 'workflow_dispatch', head_branch: 'main', run_attempt: 1,
      display_title: 'focus-82-' + sha + '-p' + n + '.400', status: 'completed', conclusion: 'success' };
  }
  put(FOCUSED, '3 of 3 passed', 'success', 803);
  return { pr, list: [structuredClone(pr)], fresh: structuredClone(pr), comments, checks, rows, runs,
    tasks: { A37: { repo: 'lemma-android', pr: 82 } }, reads: [], writes: [], pulls: 0, merged: true };
}

// All requests, including board and receipt reads, terminate inside this test process.
function mockGitHub(t) {
  let f;
  t.mock.method(console, 'log', () => {});
  t.mock.method(globalThis, 'fetch', async (url, opts = {}) => {
    const u = new URL(url), path = u.pathname.replace('/repos/' + repo.full_name, '');
    const reply = v => Response.json(v);
    if (opts.method && opts.method !== 'GET') {
      f.writes.push({ method: opts.method, path, body: JSON.parse(opts.body) });
      return reply({ merged: f.merged });
    }
    f.reads.push(path);
    if (path === '/pulls') {
      assert.equal(u.search, '?state=open&base=integration%2Flemma-android&sort=created&direction=asc&per_page=100&page=1');
      return reply(f.list);
    }
    if (path === '/pulls/82') return reply(++f.pulls === 1 ? f.pr : f.fresh);
    if (path.endsWith('/board/tasks.json')) return reply({ tasks: f.tasks });
    if (path.endsWith('/status')) return reply({ statuses: [] });
    if (path === '') return reply({ default_branch: 'main' });
    if (path === '/issues/82/comments') return reply(f.comments);
    if (path.endsWith('/check-runs')) return reply({ check_runs: f.checks });
    if (path.endsWith('/statuses')) {
      const start = 100 * (Number(u.searchParams.get('page')) - 1);
      return reply(f.rows.slice(start, start + 100));
    }
    if (path.startsWith('/actions/runs/')) return reply(f.runs[path.split('/').at(-1)]);
    if (path.endsWith('/issues') || path === '/pulls/82/commits') return reply([]);
    assert.fail('unexpected read ' + path);
  });
  return () => (f = fixture());
}

test('default-branch recovery has an isolated schedule and retains the ordinary event routes', () => {
  const wf = readFileSync('.github/workflows/review-merge.yml', 'utf8');
  assert.match(wf, /on:\n  schedule:\n    - cron: '7,22,37,52 \* \* \* \*'/);
  for (const event of ['issue_comment', 'pull_request_target', 'workflow_dispatch', 'workflow_run', 'schedule']) {
    assert.ok(wf.includes("github.event_name == '" + event + "'"));
  }
  assert.ok(wf.includes('github.event.workflow_run.head_sha || github.event_name }}'));
  assert.ok(wf.includes('ref: ${{ github.event.repository.default_branch }}'));
  assert.match(wf, /timeout-minutes: 5\n/);
  assert.doesNotMatch(wf, /persist-credentials: true|pull_request\.head\.sha|\/dispatches\b/);
});

test('missed gate completion recovers one current task, rechecks all receipts and pins the squash SHA', async t => {
  const reset = mockGitHub(t), f = reset();
  t.mock.method(Date, 'now', () => 0);
  f.list.push({ ...f.pr, number: 83 });
  await main();
  assert.equal(f.pulls, 2);
  assert.equal(f.reads.filter(p => p.startsWith('/actions/runs/')).length, 6);
  assert.deepEqual(f.writes.map(w => [w.method, w.path]), [['PUT', '/pulls/82/merge'], ['PATCH', '/issues/comments/55']]);
  assert.equal(f.writes[0].body.sha, sha);
  assert.equal(f.writes[0].body.merge_method, 'squash');
  assert.match(f.writes[1].body.body, /merge: passes/);
});

test('recovery skips foreign, non-task, unready, held and wrongly based PRs without extra reads', async t => {
  const reset = mockGitHub(t), f = reset(), p = f.pr;
  f.list = [{ draft: true }, { state: 'closed' }, { labels: [] }, { labels: [...p.labels, { name: 'hold' }] },
    { title: 'rules: test' }, { user: { id: 1 } }, { body: 'no tests' }, { head: { ...p.head, repo: null } },
    ...['main', 'task/base', 'integration/other'].map(ref => ({ base: { ...p.base, ref } })),
    ...['rules/r', 'exp/test', 'claude/project-thread-d78gi6'].map(ref => ({ head: { ...p.head, ref } }))].map(c => ({ ...p, ...c }));
  await main();
  assert.deepEqual(f.reads, ['/pulls']);
  assert.deepEqual(f.writes, []);
});

test('one blocked task cannot exhaust a run or permanently hide another task', async t => {
  const reset = mockGitHub(t), f = reset();
  t.mock.method(Date, 'now', () => 900000);
  f.list.unshift({ ...f.pr, number: 81 });
  f.checks[1].conclusion = 'skipped';
  await main();
  assert.equal(f.pulls, 1);
  assert.deepEqual(f.writes, []);
});

test('scheduled focused proof budget spans both reads and fails closed on exhaustion', async t => {
  const reset = mockGitHub(t), f = reset();
  for (let id = 100; id < 2400; id++) f.rows.unshift({ id, creator, context: 'other' });
  await assert.rejects(main(), /focused read budget exceeded/);
  assert.equal(f.pulls, 2);
  assert.equal(f.reads.filter(p => p.endsWith('/statuses') || p.startsWith('/actions/runs/')).length, 48);
  assert.deepEqual(f.writes, []);
});

test('missing Ready, board, checks or matching first-attempt receipts cannot generate any writes', async t => {
  const reset = mockGitHub(t);
  for (const mutate of [f => f.comments.shift(), f => f.comments[0].body = f.comments[0].body.replace(sha, other),
    f => f.tasks = {}, f => f.checks[0].conclusion = 'failure', f => f.checks[1].conclusion = 'skipped',
    f => f.checks[1].status = 'in_progress', f => f.rows.splice(1, 1), f => f.runs[802].run_attempt = 2,
    f => f.runs[801].conclusion = 'failure', f => f.rows.at(-1).description += '0']) {
    const f = reset();
    mutate(f);
    await main();
    assert.deepEqual(f.writes, []);
  }
});

test('schedule rejects a moved head, base, edited body, hold or draft at either read, and a refused merge', async t => {
  const reset = mockGitHub(t);
  for (const key of ['pr', 'fresh']) for (const mutate of [p => p.head.sha = other, p => p.base.sha = sha,
    p => p.body += '\nchanged', p => p.labels.push({ name: 'hold' }), p => p.draft = true, p => p.base.ref = 'main']) {
    const f = reset();
    mutate(f[key]);
    await assert.rejects(main(), /PR changed/);
    assert.deepEqual(f.writes, []);
  }
  const f = reset();
  f.merged = false;
  await assert.rejects(main(), /not confirmed/);
  assert.deepEqual(f.writes.map(w => w.method), ['PUT']);
});
