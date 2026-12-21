// SPDX-License-Identifier: MPL-2.0
import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';

const repo = { id: 1479538925, full_name: 'Mymayankyadav/lemma-android' };
process.env.GITHUB_REPOSITORY = repo.full_name;
process.env.GITHUB_TOKEN = process.env.CI_BOT_TOKEN = 'fixture';
delete process.env.GITHUB_STEP_SUMMARY;
const { main } = await import('../approve.mjs');
const { carried } = await import('../carried-focused.mjs');
const { selection, FOCUSED } = await import('../parallel-focused.mjs');

const P = 'a'.repeat(40), B = 'b'.repeat(40), H = 'c'.repeat(40), L = 'd'.repeat(40), OLD = 'e'.repeat(40);
const T1 = '1'.repeat(40), T2 = '2'.repeat(40), T3 = '3'.repeat(40);
const tests = 'One,Two';
const user = { login: 'Mymayankyadav', id: 69465219 };
const creator = { login: 'github-actions[bot]' };
const runUrl = id => 'https://github.com/' + repo.full_name + '/actions/runs/' + id;
const digest = createHash('sha256').update(tests).digest('hex');
const sha256 = x => createHash('sha256').update(JSON.stringify(x)).digest('hex');

// P is the old task head with three confirmed passes. H = merge(P, B) with P's tree. B is the squash of PR 81 (head L).
function fixture({ stacked = false } = {}) {
  const pr = { number: 82, user, title: 'A38 Fixture', state: 'open', draft: false,
    body: 'Task: A38 · Agent: claude-C-A38-1\nFocused tests: One, Two', labels: [{ name: 'ready' }],
    base: { ref: 'integration/lemma-android', sha: B, repo }, head: { ref: 'task/A38', sha: H, repo } };
  const earlier = { ...pr, head: { ...pr.head, sha: P } };
  const plain = selection(earlier, tests);
  const key = stacked ? sha256(['stack-v1', plain.key, 81, 'task/A36', L]) : plain.key;
  const rows = [], runs = {};
  const put = (context, description, state, id) => rows.unshift({ id: 1 + rows.length,
    creator, context, description, state, target_url: runUrl(id) });
  if (stacked) put('stacked-focused/82/400', '81 ' + L + ' ' + plain.key, 'success', 400);
  put(FOCUSED, 'parallel 82 400 ' + key, 'pending', 400);
  for (const n of [1, 2, 3]) {
    const chain = FOCUSED + '/82/400/' + n;
    put(chain, 'requested ' + digest, 'pending', 400);
    put(chain, digest, 'pending', 800 + n);
    put(chain, digest, 'success', 800 + n);
    runs[800 + n] = { id: 800 + n, actor: creator, repository: repo, path: '.github/workflows/browser-device.yml',
      workflow_id: 455331072, event: 'workflow_dispatch', head_branch: 'main', run_attempt: 1,
      display_title: 'focus-82-' + P + '-p' + n + '.400', status: 'completed', conclusion: 'success' };
  }
  put(FOCUSED, '3 of 3 passed', 'success', 803);
  const commits = {
    [H]: { sha: H, tree: { sha: T1 }, parents: [{ sha: P }, { sha: B }] },
    [P]: { sha: P, tree: { sha: T1 }, parents: [{ sha: L }] },
    [B]: { sha: B, tree: { sha: T2 }, parents: [{ sha: OLD }] },
    [L]: { sha: L, tree: { sha: T2 }, parents: [{ sha: OLD }] },
  };
  const lower = { number: 81, user, state: 'closed', merged: true, merged_at: '2026-12-20T12:24:00Z',
    merge_commit_sha: B, base: { ref: 'integration/lemma-android', repo }, head: { ref: 'task/A36', sha: L, repo } };
  const compare = { [L + '...' + P]: true, [B + '...' + H]: true };
  const ready = { author_association: 'OWNER', created_at: '2026-12-20T16:30:00Z',
    updated_at: '2026-12-20T16:30:00Z', body: 'Ready · Head: ' + H + '\nAgent: claude-C-A38-2' };
  return { pr, rows: { [P]: rows, [H]: [] }, runs, commits, lower, compare, pulls: [lower],
    comments: [ready], tasks: { A38: { repo: 'lemma-android', pr: 82 } }, reads: [], writes: [] };
}

function mockGitHub(t, f) {
  t.mock.method(console, 'log', () => {});
  t.mock.method(globalThis, 'fetch', async (url, opts = {}) => {
    const u = new URL(url), path = u.pathname.replace('/repos/' + repo.full_name, '');
    const reply = v => Response.json(v);
    if (opts.method && opts.method !== 'GET') {
      f.writes.push({ method: opts.method, path, body: JSON.parse(opts.body) });
      return reply({ merged: true });
    }
    f.reads.push(path);
    let m;
    if (path === '/pulls/82') return reply(f.pr);
    if (path === '/pulls/81') return reply(f.lower);
    if (path.endsWith('/board/tasks.json')) return reply({ tasks: f.tasks });
    if ((m = /^\/commits\/([0-9a-f]{40})\/statuses$/.exec(path))) {
      const start = 100 * (Number(u.searchParams.get('page')) - 1);
      return reply((f.rows[m[1]] || []).slice(start, start + 100));
    }
    if ((m = /^\/commits\/([0-9a-f]{40})\/pulls$/.exec(path))) return reply(m[1] === B ? f.pulls : []);
    if (path.endsWith('/status')) return reply({ statuses: [] });
    if (path === '') return reply({ default_branch: 'main' });
    if (path === '/issues/82/comments') return reply(f.comments);
    if (path.endsWith('/check-runs')) return reply({ check_runs: ['gate', 'pr-gate'].map(name =>
      ({ name, status: 'completed', conclusion: 'success' })) });
    if ((m = /^\/git\/commits\/([0-9a-f]{40})$/.exec(path))) return reply(f.commits[m[1]] || null);
    if ((m = /^\/compare\/([0-9a-f]{40})\.\.\.([0-9a-f]{40})$/.exec(path))) {
      const ok = f.compare[m[1] + '...' + m[2]];
      return reply({ base_commit: { sha: m[1] }, merge_base_commit: { sha: ok ? m[1] : OLD },
        status: ok ? 'ahead' : 'diverged', ahead_by: 1, behind_by: ok ? 0 : 1 });
    }
    if (path.startsWith('/actions/runs/')) return reply(f.runs[path.split('/').at(-1)]);
    if (path.endsWith('/issues') || path === '/pulls/82/commits') return reply([]);
    assert.fail('unexpected read ' + path);
  });
}

const event = () => {
  process.env.GITHUB_EVENT_NAME = 'issue_comment';
  process.env.PR_NUMBER = '82';
  delete process.env.GITHUB_EVENT_PATH;
};

test('a no-change merge of the current base carries its parent\'s three passes and merges at the new head', async t => {
  const f = fixture();
  mockGitHub(t, f);
  event();
  await main();
  const put = f.writes.find(w => w.method === 'PUT');
  assert.ok(put, 'expected a merge');
  assert.equal(put.path, '/pulls/82/merge');
  assert.equal(put.body.sha, H);
  assert.equal(put.body.merge_method, 'squash');
});

test('a stacked generation carries only when its recorded lower level is the landed PR at its tested head', async t => {
  const f = fixture({ stacked: true });
  mockGitHub(t, f);
  assert.equal((await carried(f.pr, tests)).description, '3 of 3 passed');
  f.lower.head.sha = OLD;
  assert.equal(await carried(f.pr, tests), null);
});

test('nothing carries unless the landing is exactly the tested tree', async t => {
  const cases = [
    f => f.commits[H].tree.sha = T3,                         // the merge changed code
    f => f.commits[H].parents = [{ sha: P }],                 // not a merge
    f => f.commits[H].parents = [{ sha: P }, { sha: OLD }],   // merged something other than the current base
    f => f.commits[H].parents = [{ sha: B }, { sha: P }],     // base first
    f => f.commits[B].parents.push({ sha: L }),               // base is not a squash
    f => f.commits[L].tree.sha = T3,                          // squash is not the lower head's tree
    f => f.compare[L + '...' + P] = false,                    // parent does not contain the landed lower level
    f => f.compare[B + '...' + H] = false,                    // head does not sit on the current base
    f => f.pulls = [],                                        // base is no merged integration PR
    f => f.pulls = [f.lower, { ...f.lower, number: 80 }],     // ambiguous
    f => f.lower.user = { login: 'someone', id: 1 },
    f => f.pr.head.ref = 'exp/A38-1',
    f => f.pr.state = 'closed',
    f => f.rows[P].pop(),                                     // incomplete evidence on the parent
    f => f.rows[P][0].description = '2 of 3 passed',
    f => f.runs[802].conclusion = 'failure',
    f => f.pr.body = f.pr.body.replace('One, Two', 'One, Two, Three'),   // different Focused line
  ];
  for (const mutate of [() => {}, ...cases]) {
    const f = fixture();
    mutate(f);
    mockGitHub(t, f);
    const list = f.pr.body.split('Focused tests: ')[1].split(', ').join(',');
    const got = await carried(f.pr, list);
    if (mutate.length) assert.equal(got, null, String(mutate));
    else assert.equal(got?.description, '3 of 3 passed', 'the unmutated fixture carries');
    t.mock.restoreAll();
  }
});

test('the scheduled recovery never uses carried passes', async t => {
  const f = fixture();
  mockGitHub(t, f);
  process.env.GITHUB_EVENT_NAME = 'schedule';
  f.pr.title = 'A38 Fixture';
  f.list = [f.pr];
  t.mock.method(globalThis, 'fetch', async (url, opts = {}) => {
    const path = new URL(url).pathname.replace('/repos/' + repo.full_name, '');
    if (path === '/pulls') return Response.json([f.pr]);
    if (/^\/(git|compare)\//.test(path) || /\/commits\/[0-9a-f]{40}\/pulls$/.test(path)) assert.fail('carry read on schedule: ' + path);
    if (opts.method && opts.method !== 'GET') { f.writes.push(path); return Response.json({}); }
    if (path === '/pulls/82') return Response.json(f.pr);
    if (path.endsWith('/board/tasks.json')) return Response.json({ tasks: f.tasks });
    if (path.endsWith('/statuses')) return Response.json([]);
    if (path.endsWith('/status')) return Response.json({ statuses: [] });
    if (path === '') return Response.json({ default_branch: 'main' });
    if (path === '/issues/82/comments') return Response.json(f.comments);
    if (path.endsWith('/check-runs')) return Response.json({ check_runs: [] });
    return Response.json([]);
  });
  await main();
  assert.deepEqual(f.writes, []);
});
