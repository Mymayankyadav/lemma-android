// Run: node --test scripts/ci/test/gate-rules.mjs scripts/ci/test/merge-rules.mjs
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { evaluateMerge, mergeMessage } from '../approve.mjs';
import { CONFIG, parseReady, parseVerdict, signalsFor, orderApprovals, commitTrailers } from '../lib.mjs';

const R = CONFIG.repo;
const H = 'e'.repeat(40);
const BOARD = {
  T1: { repo: R, title: 'Engine', lane: 'roadmap', lock: false, done: false, scope: ['**'], scope_open: false, scope_unreadable: [], pr: null },
  T2: { repo: R, title: 'Locked', lane: 'roadmap', lock: true, done: false, scope: ['**'], scope_open: false, scope_unreadable: [], pr: 5 },
};
const at = (m) => `2026-12-04T10:${String(m).padStart(2, '0')}:00Z`;
const cm = (id, body, m, assoc = 'COLLABORATOR') => ({ id, body, created_at: at(m), updated_at: at(m), author_association: assoc });
const ready = (agent = 'chat-2#k7q3', head = H) => cm(1, `Ready · Head: ${head}\nAgent: ${agent}`, 5);
const appr = (order, m = 6, id = 2, head = H) => cm(id, `Approve\nOrder: ${order} · Head: ${head} · Agent: codex-${order}`, m);
const green = Object.fromEntries(CONFIG.requiredChecks.map((n) => [n, 'success']));
const ctx = (over = {}) => ({
  pr: { number: 20, title: 'T1 Engine', body: 'Task: T1 · Agent: chat-2#k7q3', draft: false, state: 'open', baseRef: 'main', headSha: H, headRepo: 'o/r', labels: ['ready'] },
  defaultBranch: 'main', repo: 'o/r', comments: [ready(), appr('R-T1-eeeeeee-1')], checks: green,
  e2e: { state: 'success', description: 'passed', updated_at: at(20) }, board: BOARD,
  orders: new Set(['R-T1-eeeeeee-1', 'R-T1-eeeeeee-2', 'R-T2-eeeeeee-1', 'R-T2-eeeeeee-2']), trailers: new Set(['chat-2#k7q3']),
  now: Date.parse(at(30)), ...over });
const withPr = (over) => ({ pr: { ...ctx().pr, ...over } });

test('merges with Ready, one order approval, green checks, full-e2e success and the ready label', () => {
  const r = evaluateMerge(ctx());
  assert.deepEqual(r.reasons, []);
  assert.equal(r.merge, true);
  assert.equal(r.task, 'T1');
  assert.match(mergeMessage(r, ctx().pr.body), /Approved by: codex-R-T1-eeeeeee-1 \(order R-T1-eeeeeee-1\)/);
});
test('rule 4: ready label, no hold, open, not draft, default branch, same repo', () => {
  assert.equal(evaluateMerge(ctx(withPr({ labels: [] }))).merge, false);
  assert.match(evaluateMerge(ctx(withPr({ labels: ['ready', 'hold'] }))).reasons.join(' '), /hold label/);
  assert.match(evaluateMerge(ctx(withPr({ draft: true }))).reasons.join(' '), /draft/);
  assert.equal(evaluateMerge(ctx(withPr({ baseRef: 'dev' }))).merge, false);
  assert.equal(evaluateMerge(ctx(withPr({ headRepo: 'fork/r' }))).merge, false);
});
test('rule 5: rules: PRs and PRs that are not board tasks are never merged here', () => {
  assert.match(evaluateMerge(ctx(withPr({ title: 'rules: v4' }))).reasons.join(' '), /rules: PR is merged by the Owner or Control/);
  assert.match(evaluateMerge(ctx(withPr({ title: 'Something else' }))).reasons.join(' '), /not a task on the board/);
  assert.match(evaluateMerge(ctx({ board: null, boardError: 'HTTP 404' })).reasons.join(' '), /could not be read/);
});
test('rule 1: Ready must name the current head; a continuation builder may post it', () => {
  assert.equal(evaluateMerge(ctx({ comments: [ready('codex-C-T1-1'), appr('R-T1-eeeeeee-1')] })).merge, true);
  assert.equal(evaluateMerge(ctx({ comments: [ready('chat-2#k7q3', 'f'.repeat(40)), appr('R-T1-eeeeeee-1')] })).merge, false);
  const edited = { ...ready(), updated_at: at(9) };
  assert.equal(evaluateMerge(ctx({ comments: [edited, appr('R-T1-eeeeeee-1')] })).merge, false);
  const outsider = { ...ready(), author_association: 'NONE' };
  assert.equal(evaluateMerge(ctx({ comments: [outsider, appr('R-T1-eeeeeee-1')] })).merge, false);
});
test('rule 2: a Claude-crew reviewer signs claude-<order>; another order\'s name is refused', () => {
  const claude = (order, agent = `claude-${order}`) => cm(2, `Approve\nOrder: ${order} · Head: ${H} · Agent: ${agent}`, 6);
  assert.equal(evaluateMerge(ctx({ comments: [ready(), claude('R-T1-eeeeeee-1')] })).merge, true);
  const wrong = evaluateMerge(ctx({ comments: [ready(), claude('R-T1-eeeeeee-1', 'claude-R-T1-eeeeeee-2')] }));
  assert.equal(wrong.merge, false);
  assert.match(wrong.reasons.join(' '), /not signed codex-R-T1-eeeeeee-1 \(or claude-R-T1-eeeeeee-1\)/);
  assert.match(evaluateMerge(ctx({ comments: [ready(), claude('R-T1-eeeeeee-1')], trailers: new Set(['claude-R-T1-eeeeeee-1']) })).reasons.join(' '), /has a commit in this PR/);
});
test('rule 2: approvals are order-signed, from known orders, by non-committers, on this head', () => {
  const r = (comments, over = {}) => evaluateMerge(ctx({ comments, ...over }));
  assert.match(r([ready(), appr('R-T1-eeeeeee-9')]).reasons.join(' '), /not a reviewer order/);
  assert.match(r([ready(), cm(2, `Approve\nOrder: R-T1-eeeeeee-1 · Head: ${H} · Agent: codex-R-T1-eeeeeee-2`, 6)]).reasons.join(' '), /not signed codex-R-T1-eeeeeee-1/);
  assert.match(r([ready(), appr('R-T1-eeeeeee-1')], { trailers: new Set(['codex-R-T1-eeeeeee-1']) }).reasons.join(' '), /has a commit in this PR/);
  assert.equal(r([ready(), appr('R-T1-eeeeeee-1', 6, 2, 'f'.repeat(40))]).merge, false);
  assert.equal(r([ready(), cm(2, 'Approve · Agent: lemma-2', 6)]).merge, false);
});
test('rule 2: a locked task needs two approvals from different orders', () => {
  const pr = { ...ctx().pr, number: 5, title: 'T2 · old in-flight title', body: '## Scope' };
  const one = evaluateMerge(ctx({ pr, comments: [ready(), appr('R-T2-eeeeeee-1')] }));
  assert.match(one.reasons.join(' '), /1 of 2 order-signed approval/);
  assert.equal(evaluateMerge(ctx({ pr, comments: [ready(), appr('R-T2-eeeeeee-1'), appr('R-T2-eeeeeee-2', 7, 3)] })).merge, true);
});
test('Rework and Spec question on this head block the merge', () => {
  const rework = cm(4, `Rework\nOrder: R-T1-eeeeeee-2 · Head: ${H} · Agent: codex-R-T1-eeeeeee-2\n1. wrong layer`, 8);
  const r = evaluateMerge(ctx({ comments: [ready(), appr('R-T1-eeeeeee-1'), rework] }));
  assert.equal(r.merge, false);
  assert.match(r.reasons.join(' '), /rework on this head: 1\. wrong layer/);
});
test('rule 3: gate and pr-gate green; full-e2e is dispatched once, then must succeed', () => {
  for (const n of CONFIG.requiredChecks) assert.equal(evaluateMerge(ctx({ checks: { ...green, [n]: 'skipped' } })).merge, false, n);
  const none = evaluateMerge(ctx({ e2e: null }));
  assert.equal(none.merge, false);
  assert.equal(none.dispatchE2e, true);
  assert.equal(evaluateMerge(ctx({ e2e: null, checks: { ...green, [CONFIG.requiredChecks[0]]: 'pending' } })).dispatchE2e, false);
  const running = evaluateMerge(ctx({ e2e: { state: 'pending', description: 'running (attempt 1)', updated_at: at(25) } }));
  assert.equal(running.dispatchE2e || running.retryE2e, false);
  const lost = evaluateMerge(ctx({ e2e: { state: 'pending', description: 'running (attempt 1)', updated_at: '2026-12-04T07:00:00Z' } }));
  assert.equal(lost.retryE2e, true);
  const lost2 = evaluateMerge(ctx({ e2e: { state: 'pending', description: 'running (attempt 2)', updated_at: '2026-12-04T07:00:00Z' } }));
  assert.equal(lost2.retryE2e, false);
  assert.match(evaluateMerge(ctx({ e2e: { state: 'failure', description: 'instrumentation failed', updated_at: at(25) } })).reasons.join(' '), /failure on this head: instrumentation failed/);
});
test('verdict and Ready formats', () => {
  const l2 = `Order: R-B11-b08f629-2 · Head: ${H} · Agent: codex-R-B11-b08f629-2`;
  assert.deepEqual(parseVerdict(`Approve\n${l2}`), { kind: 'approve', verdict: 'approve', order: 'R-B11-b08f629-2', head: H, agent: 'codex-R-B11-b08f629-2', what: '' });
  assert.equal(parseVerdict(`Fixed, re-review\n${l2}`).kind, 'fixed');
  assert.equal(parseVerdict(`Spec question\n${l2}\nDone 2 contradicts Not`).kind, 'changes');
  assert.equal(parseVerdict(`Approve · Agent: x\n${l2}`), null);
  assert.deepEqual(parseReady(`Ready · Head: ${H}\nAgent: chat-2#k7q3`), { head: H, agent: 'chat-2#k7q3' });
  assert.equal(parseReady(`Ready · Head: ${H}\nAgent: chat-2#k7q3\nthanks`), null);
  const s = signalsFor([cm(1, `Ready · Head: ${H}\nAgent: nobody`, 1), appr('R-1', 2), appr('R-1', 3, 3)], H);
  assert.equal(s.ready, null);
  assert.equal(s.verdicts.length, 1);
  assert.match(s.ignored[0], /not a valid agent name/);
  assert.deepEqual(orderApprovals({ verdicts: s.verdicts, head: H, orders: new Set(['R-1']), trailers: new Set() }).ok.map((v) => v.order), ['R-1']);
  assert.deepEqual([...commitTrailers([{ commit: { message: 'x\n\nAgent: chat-2#k7q3' } }])], ['chat-2#k7q3']);
});
