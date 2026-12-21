// SPDX-License-Identifier: MPL-2.0
import test from 'node:test';
import assert from 'node:assert/strict';

const repo = { id: 1479538925, full_name: 'Mymayankyadav/lemma-android' };
process.env.GITHUB_REPOSITORY = repo.full_name;
const { handle, FOCUSED } = await import('../focused.mjs');
const sha = n => String(n).padStart(40, '0');
const branch = (ref, n) => ({ repo: { ...repo }, ref, sha: sha(n) });
const root = '/repos/' + repo.full_name;

function fixture() {
  const lower = {
    number: 111, state: 'open', head: branch('task/A44', 21),
    base: branch('integration/lemma-android', 10), body: 'Focused tests: Lower',
  };
  const middle = {
    number: 112, state: 'open', head: branch('task/A45', 30),
    base: branch('task/A44', 20), body: 'Focused tests: Middle',
  };
  const pr = {
    number: 114, state: 'open', draft: false, labels: [], changed_files: 1,
    head: branch('task/A47', 40), base: branch('task/A45', 30),
    body: 'Task: A47\nFocused tests: Upper',
  };
  const f = { lower, middle, pr, fresh: structuredClone(pr), posts: [], rows: [], checks: { gate: 'success' } };
  let reads = 0;
  f.io = {
    controller: '50500457815',
    states: async () => f.checks,
    list: async path => path.endsWith('/files') ? [{ filename: 'app/browser/Test.kt' }] : [pr, middle, lower],
    request: async (method, path, body) => {
      if (method === 'POST') {
        f.posts.push({ path, body });
        if (path === root + '/statuses/' + sha(40)) {
          if (f.refuse) throw Error('status refused');
          f.rows.unshift({ id: f.rows.length + 1, creator: { login: 'github-actions[bot]' }, ...body });
        }
        return;
      }
      assert.equal(method, 'GET');
      if (path === root) return { default_branch: 'main' };
      if (path === root + '/pulls/114') return structuredClone(reads++ ? f.fresh : pr);
      if (path === root + '/pulls/112') return middle;
      if (path.includes('/statuses?')) return structuredClone(f.rows);
      throw Error('unexpected GET ' + path);
    },
  };
  return f;
}

test('a stale ancestor fails the planner and reports one error on the exact upper head, without a reservation', async () => {
  const f = fixture();
  for (let i = 0; i < 2; i++) await assert.rejects(handle(114, f.io), /stack changed during planning/);
  assert.deepEqual(f.posts, [{
    path: root + '/statuses/' + sha(40),
    body: {
      context: 'stack-plan/114', state: 'error',
      description: 'Stack changed between #112 and #111. This planner started no device tests.',
      target_url: 'https://github.com/' + repo.full_name + '/actions/runs/50500457815',
    },
  }]);
});

test('a later ordinary wake can reserve exactly three slots and clear only the planner error', async () => {
  const f = fixture();
  await assert.rejects(handle(114, f.io), /stack changed during planning/);
  f.middle.base.sha = f.lower.head.sha;
  f.io.controller = '50500457816';
  assert.equal((await handle(114, f.io)).action, 'focused');
  const launches = f.posts.filter(p => p.path.endsWith('/dispatches'));
  assert.deepEqual(launches.map(p => p.body.inputs.chain).sort(), ['p1.50500457816', 'p2.50500457816', 'p3.50500457816']);
  assert.ok(launches.every(p => p.body.inputs.tests === 'Upper' && p.body.inputs.sha === sha(40)));
  assert.equal(f.rows.find(s => s.context === FOCUSED).state, 'pending');
  assert.equal(f.rows.find(s => s.context === 'stack-plan/114').state, 'success');
  assert.equal(f.rows.find(s => s.context === 'stack-plan/114').target_url,
    'https://github.com/' + repo.full_name + '/actions/runs/50500457816');
});

test('no report on an unsafe or changed target, a red gate, a failed parent check, or an active device head', async () => {
  for (const change of [
    f => { f.fresh.head.sha = sha(41); },
    f => { f.fresh.head.ref = 'task/another'; },
    f => { f.fresh.base.sha = sha(31); },
    f => { f.fresh.base.ref = 'task/another'; },
    f => { f.fresh.number = 999; },
    f => { f.fresh.head.repo.id++; },
    f => { f.pr.base.repo.id++; },
    f => { f.fresh.head.repo.full_name = 'unrelated/fork'; },
    f => { f.fresh.state = 'closed'; },
    f => { f.fresh.draft = true; },
    f => { f.fresh.labels.push({ name: 'hold' }); },
    f => { f.fresh.body += ',Changed'; },
    f => { f.io.controller = 'invalid'; },
    f => { f.lower.state = 'closed'; },
    f => { f.lower.base.repo.full_name = 'unrelated/fork'; },
    f => { f.middle.base.sha = undefined; },
    f => { f.lower.head.sha = 'bad'; },
    f => { f.checks.gate = 'pending'; },
    f => { f.checks['pr-gate'] = 'failure'; },
    ...[FOCUSED, FOCUSED + '/114/123/1', 'browser-device', 'browser-device-check', 'stacked-focused/114/123']
      .map(context => f => { f.rows.push({ id: 1, context, state: 'pending', creator: { login: 'github-actions[bot]' } }); }),
  ]) {
    const f = fixture();
    change(f);
    await assert.rejects(handle(114, f.io), /stack changed during planning/);
    assert.deepEqual(f.posts, [], String(change));
  }
});

test('failure to write a diagnostic does not hide the original error or start any tests', async () => {
  const f = fixture();
  f.refuse = true;
  await assert.rejects(handle(114, f.io), /stack changed during planning/);
  assert.equal(f.posts.length, 1);
  assert.equal(f.posts[0].body.context, 'stack-plan/114');
});
