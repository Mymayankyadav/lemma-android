// Merge bot (review-merge.yml, lemma-control gate/SPEC.md). CI merges, agents do not. Squash-merges with CI_BOT_TOKEN
// when, on the current head H:
//   1. a `Ready · Head: H` comment (next line `Agent: <name>`) exists;
//   2. the required approvals exist: 2 for a task with lock: true, else 1. An approval is `Approve` then
//      `Order: <id> · Head: H · Agent: codex-<id>` (or `claude-<id>`), from an order-reviewer issue in lemma-control, by an agent with no
//      `Agent:` commit trailer in the PR, one per order; no standing Rework or Spec question on H;
//   3. `gate` and `pr-gate` are green on H, and the commit status `full-e2e` is success on H. When 1-2 hold and the
//      once-per-PR full run has not started for H, the bot dispatches full-e2e.yml for H;
//   4. the PR has the `ready` label and no `hold` label, is open, not a draft, targets the default branch from this repo
//      or an integration/* branch (rules/integration-branches: no approval and no full run there; the gate and the three
//      focused runs must pass on H unless this is a verified task documentation change; on an event, not the
//      schedule, a no-change merge of the current base may carry its first parent's passes: carried-focused.mjs);
//   5. it is a board task's PR, not a rules: PR (the Owner or Control merges those).
// Runs from the default branch only and never checks out or runs PR code. Without CI_BOT_TOKEN it refuses to merge.
import { DOCS_NOTE, docsCandidate, docsEvidence, docsCheck, verifiedDocs } from './docs-only.mjs';
import { experiment } from './a37-experiments.mjs';
import { readFileSync } from 'node:fs';
import {
  CONFIG, api, paginate, repoPath, appendSummary, REPO, GhError, parseLine1, validAgentName, signalsFor, orderApprovals,
  commitTrailers, loadBoard, boardTaskFor, reviewerOrderIds, renderFeedback, upsertFeedback, parseReady, parseVerdict,
} from './lib.mjs';
import { parseFocused, parseChain, isIntegrationBase, isStackedBase, FOCUSED, REPEATS } from './focused.mjs';
import { confirmed, history, selection } from './parallel-focused.mjs';
import { carried } from './carried-focused.mjs';

export const E2E = 'full-e2e';
const STALE_E2E_MS = 2 * 3600e3; // a full run still pending after 2 hours lost its runner: one retry

/**
 * Pure. ctx = { pr: {number,title,body,draft,state,baseRef,headSha,headRepo,labels}, defaultBranch, repo, comments,
 *   checks: {gate, 'pr-gate'}, e2e: {state, description, updated_at} | null, board, boardError, orders: Set, trailers: Set,
 *   now } -> { merge, dispatchE2e, retryE2e, reasons, approvals, ready, attempted, task }
 */
export function evaluateMerge(ctx, cfg = CONFIG) {
  const { pr } = ctx;
  if (experiment(pr.headRef)) return {
    merge:false,dispatchE2e:false,retryE2e:false,ready:null,approvals:[],attempted:false,task:null,
    reasons:['Experiment branches can never be Ready, retargeted or merged.'],
  };
  const reasons = [];
  const labels = new Set(pr.labels || []);
  if (pr.state !== 'open') reasons.push('the PR is not open');
  if (pr.draft) reasons.push('the PR is a draft (mark it ready for review)');
  const intoIntegration = isIntegrationBase(pr.baseRef);
  if (pr.baseRef !== ctx.defaultBranch && !intoIntegration) reasons.push(`the base branch is ${pr.baseRef}, not ${ctx.defaultBranch}`);
  if (pr.headRepo && pr.headRepo !== ctx.repo) reasons.push('the head branch is in another repository');
  if (/^rules:/.test(String(pr.title))) reasons.push('a rules: PR is merged by the Owner or Control, not by CI');
  const found = boardTaskFor(pr.number, pr.title, ctx.board, cfg.repo);
  const task = found ? ctx.board[found.id] : null;
  if (!ctx.board) reasons.push(`the task board could not be read (${ctx.boardError || 'no board'}); the next event retries`);
  else if (!task) reasons.push('this PR is not a task on the board');
  const line1 = parseLine1(pr.body);
  if (line1 && !validAgentName(line1.agent)) reasons.push(`the PR's Agent name "${line1.agent}" is not valid`);
  if (!labels.has('ready')) reasons.push('the ready label is missing (the builder adds it with Ready)');
  if (labels.has('hold')) reasons.push('the hold label is on: the Owner or Control is holding this PR');

  const sig = signalsFor(ctx.comments, pr.headSha);
  const attempted = (ctx.comments || []).some((c) => parseReady(c.body) || parseVerdict(c.body));
  if (!sig.ready) reasons.push(`there is no "Ready · Head: ${pr.headSha}" comment (with "Agent: <name>" on the next line)`);
  const changes = sig.verdicts.filter((v) => v.kind === 'changes');
  const needed = intoIntegration ? 0 : task?.lock ? 2 : 1;
  const { ok: approvals, ignored } = orderApprovals({ verdicts: sig.verdicts, head: pr.headSha, orders: ctx.orders, trailers: ctx.trailers });
  if (changes.length) reasons.push(`${changes[0].agent} answered ${changes[0].verdict} on this head${changes[0].what ? `: ${changes[0].what.split('\n')[0]}` : ''}`);
  else if (approvals.length < needed) {
    reasons.push(`${approvals.length} of ${needed} order-signed approval(s) on ${pr.headSha.slice(0, 7)}${task?.lock ? ' (a 🔒 task needs 2, from different orders)' : ''}`);
    reasons.push(...ignored, ...sig.ignored);
  }
  for (const n of cfg.requiredChecks) if (ctx.checks?.[n] !== 'success') reasons.push(`${n} is ${ctx.checks?.[n] ?? 'missing'} on the current head (it must be green)`);

  // once-per-PR full run, only after everything else holds
  let dispatchE2e = false;
  let retryE2e = false;
  const docsOnly = intoIntegration && verifiedDocs(ctx);
  if (intoIntegration && !docsOnly) {
    const list = parseFocused(pr.body);
    const f = ctx.focused;
    const c = f && f.state === 'success' ? parseChain(f.description) : null;
    if (!list || list.problem) reasons.push(`a PR into ${pr.baseRef} needs a valid "Focused tests:" line: its focused runs are its only tests`);
    else if (!(c && c.phase === 'passed' && c.run >= REPEATS)) reasons.push(`${FOCUSED} must read "${REPEATS} of ${REPEATS} passed" on this head (status success)`);
  } else if (!intoIntegration && !reasons.length) {
    const e = ctx.e2e;
    if (!e) { dispatchE2e = true; reasons.push(`${E2E} has not run on this head: CI starts it now`); }
    else if (e.state === 'pending') {
      const stale = ctx.now - Date.parse(e.updated_at) > STALE_E2E_MS;
      if (stale && !/attempt 2/.test(e.description || '')) { retryE2e = true; reasons.push(`${E2E} has been pending for over 2 hours (lost runner): CI retries it once`); }
      else reasons.push(`${E2E} is running on this head`);
    } else if (e.state !== 'success') reasons.push(`${E2E} is ${e.state} on this head: ${e.description || 'see the run'}`);
  }
  return { merge: reasons.length === 0, docsOnly, dispatchE2e, retryE2e, reasons, approvals, ready: sig.ready, attempted, task: found?.id ?? null };
}

/** Pure: the squash commit message. */
export function mergeMessage(res, prBody) {
  const author = parseLine1(prBody)?.agent ?? 'unknown';
  return `Task: ${res.task}\nAgent: ${author}\nApproved by: ${res.docsOnly ? DOCS_NOTE : res.approvals.length ? res.approvals.map((a) => `${a.agent} (order ${a.order})`).join(', ') : 'no review (integration branch: gate and three focused runs passed)'}\nMerged by CI (scripts/ci/approve.mjs).`;
}

async function checkStates(sha, docs, list) {
  const runs = await list(repoPath(`/commits/${sha}/check-runs`));
  const out = {};
  for (const name of CONFIG.requiredChecks) {
    if (docs) {
      out[name] = docsCheck(runs, name, sha) ? 'success' : 'unconfirmed';
      continue;
    }
    const mine = runs.filter((r) => r.name === name).sort((a, b) => new Date(b.started_at) - new Date(a.started_at));
    out[name] = mine[0] ? (mine[0].status === 'completed' ? mine[0].conclusion : 'pending') : 'missing';
  }
  return out;
}

// A label-dispatched PR gate can finish after the Ready evaluation with no workflow_run wake.
// Recover one integration task per scheduled run. The list is a hint, never permission to merge.
const integration = 'integration/lemma-android';
function candidate(pr) {
  const native = r => r?.full_name === REPO && r.id === 1479538925;
  const labels = new Set(pr.labels?.map(l => l.name));
  return REPO === 'Mymayankyadav/lemma-android' && pr.state === 'open' && pr.draft === false &&
    pr.user?.login === CONFIG.owner && pr.user.id === 69465219 && !/^rules:/.test(pr.title) &&
    labels.has('ready') && !labels.has('hold') && pr.base?.ref === integration &&
    native(pr.base.repo) && native(pr.head?.repo) && /^[a-f0-9]{40}$/.test(pr.base.sha) &&
    isStackedBase(pr.head.ref) && (pr.head.ref.startsWith('task/') || pr.number === 92) &&
    (!!selection(pr, parseFocused(pr.body)?.tests) || docsCandidate(pr));
}

function sameCandidate(before, pr) {
  return candidate(pr) && pr.number === before.number && pr.title === before.title && pr.body === before.body &&
    pr.base.sha === before.base.sha && pr.head.ref === before.head.ref && pr.head.sha === before.head.sha;
}

async function recoveryCandidate() {
  // One page and one complete evaluation. Rotate by UTC quarter-hour so blocked tasks take turns.
  const list = await api('GET', repoPath('/pulls?state=open&base=' + encodeURIComponent(integration) +
    '&sort=created&direction=asc&per_page=100&page=1'));
  const pool = list.filter(candidate);
  return pool.length ? pool[Math.floor(Date.now() / 900000) % pool.length] : null;
}

async function loadContext(number, expected, read, list) {
  const pr = await api('GET', repoPath(`/pulls/${number}`));
  if (expected && !sameCandidate(expected, pr)) throw Error('PR changed before scheduled verification');
  let board = null;
  let boardError = null;
  try { board = await loadBoard(); } catch (e) { boardError = e.message; }
  const docs = docsCandidate(pr);
  const combined = await api('GET', repoPath(`/commits/${pr.head.sha}/status`));
  const e2e = (combined.statuses || []).find((s) => s.context === E2E) || null; // newest first
  return {
    pr: { number, title: pr.title, body: pr.body || '', draft: pr.draft, state: pr.state, baseRef: pr.base.ref, baseSha: pr.base.sha, headSha: pr.head.sha, headRef: pr.head.ref, headRepo: pr.head.repo?.full_name, labels: pr.labels.map((l) => l.name) },
    defaultBranch: process.env.DEFAULT_BRANCH || (await api('GET', repoPath(''))).default_branch, repo: REPO,
    comments: await list(repoPath(`/issues/${number}/comments`)), checks: await checkStates(pr.head.sha, docs, list), e2e,
    docs: await docsEvidence(pr,board,read),
    focused: isIntegrationBase(pr.base.ref) && !docs ?
      await confirmed(pr, parseFocused(pr.body)?.tests, await history(pr.head.sha, read), read) ||
      (expected ? null : await carried(pr, parseFocused(pr.body)?.tests, read)) : null,
    board, boardError,
    orders: boardTaskFor(number, pr.title, board) ? await reviewerOrderIds() : new Set(),
    trailers: commitTrailers(await list(repoPath(`/pulls/${number}/commits`))),
    now: Date.now(),
  };
}

async function dispatchE2e(ctx, attempt) {
  await api('POST', repoPath(`/actions/workflows/full-e2e.yml/dispatches`), { ref: ctx.pr.headRef, inputs: { pr: String(ctx.pr.number), sha: ctx.pr.headSha, attempt: String(attempt) } });
  await api('POST', repoPath(`/statuses/${ctx.pr.headSha}`), { state: 'pending', context: E2E, description: `queued by the merge bot (attempt ${attempt})` });
  console.log(`#${ctx.pr.number}: ${E2E} dispatched for ${ctx.pr.headSha} (attempt ${attempt})`);
}

async function handle(number, expected) {
  // The extra documentation evaluation shares the existing 48 proof GETs.
  // Limit its six paginated lists to 80 pages total, keeping recovery below 180 requests.
  const scheduledDocs = expected && docsCandidate(expected);
  let remaining = 48, pages = 80;
  const list = scheduledDocs ? path => paginate(path, undefined, async (...args) => {
    if (--pages < 0) throw Error('Scheduled documentation page budget exceeded');
    return api(...args);
  }) : paginate;
  const immutable = new Map();
  const read = expected ? async (method, path) => {
    if (method !== 'GET') throw Error('Unexpected scheduled write');
    // Reuse only immutable objects by full Git SHA. PRs, files, checks and refs are always live.
    const reuse = scheduledDocs && /\/git\/(?:trees|commits)\/[0-9a-f]{40}(?:\?recursive=1)?$/.test(path);
    if (reuse && immutable.has(path)) return immutable.get(path);
    if (--remaining < 0) throw Error('Scheduled focused read budget exceeded');
    const data = await api(method, path);
    if (reuse) immutable.set(path,data);
    return data;
  } : api;
  const ctx = await loadContext(number, expected, read, list);
  const res = evaluateMerge(ctx);
  console.log(`#${number}: merge=${res.merge} ${JSON.stringify(res.reasons)}`);
  if (expected && !res.merge) return res; // No feedback, status writes or test launches on a blocked task.
  if (ctx.pr.state !== 'open') return res;
  if (res.dispatchE2e) await dispatchE2e(ctx, 1);
  if (res.retryE2e) await dispatchE2e(ctx, 2);
  if (!res.merge) {
    if (res.attempted) await upsertFeedback({ pr: number, gate: 'merge', text: renderFeedback({ gate: 'merge', sha: ctx.pr.headSha, ok: false, items: res.reasons }) });
    return res;
  }
  const token = process.env.CI_BOT_TOKEN;
  if (!token) {
    if (expected) throw Error('Scheduled merge unavailable without CI_BOT_TOKEN');
    await upsertFeedback({ pr: number, gate: 'merge', text: renderFeedback({ gate: 'merge', sha: ctx.pr.headSha, ok: false, items: ['CI_BOT_TOKEN is not configured, so CI will not merge. Ask the Owner.'] }) });
    return { ...res, merge: false };
  }
  if (res.docsOnly) {
    const fresh = await loadContext(number, expected, read, list);
    const result = evaluateMerge(fresh);
    const latest = await api('GET', repoPath('/pulls/' + number));
    if (!result.merge || !result.docsOnly || ctx.docs.key !== fresh.docs.key || !sameCandidate(fresh.docs.pr,latest) ||
        latest.mergeable !== true || latest.merge_commit_sha !== fresh.docs.pr.merge_commit_sha || latest.changed_files !== 1)
      throw Error('PR changed during documentation verification');
  } else if (isIntegrationBase(ctx.pr.baseRef)) {
    const fresh = await api('GET', repoPath('/pulls/' + number));
    if (expected && !sameCandidate(expected, fresh)) throw Error('PR changed during scheduled verification');
    const before = selection({ ...ctx.pr, head: { sha: ctx.pr.headSha } }, parseFocused(ctx.pr.body)?.tests);
    const now = selection(fresh, parseFocused(fresh.body)?.tests);
    if (!before || before.key !== now?.key || fresh.base.ref !== ctx.pr.baseRef ||
        fresh.base.sha !== ctx.pr.baseSha || !(await confirmed(fresh, now.tests, await history(fresh.head.sha, read), read) ||
          (!expected && await carried(fresh, now.tests, read))) ||
        fresh.state !== 'open' || fresh.draft || fresh.labels.some(l => l.name === 'hold') ||
        !fresh.labels.some(l => l.name === 'ready')) throw Error('PR changed during focused verification');
  }
  try {
    const result = await api('PUT', repoPath(`/pulls/${number}/merge`), { merge_method: 'squash', sha: ctx.pr.headSha, commit_title: `${ctx.pr.title} (#${number})`, commit_message: mergeMessage(res, ctx.pr.body) }, { token });
    if (expected && !result?.merged) throw Error('Scheduled merge was not confirmed');
    console.log(`#${number}: squash-merged`);
    await upsertFeedback({ pr: number, gate: 'merge', text: renderFeedback({ gate: 'merge', sha: ctx.pr.headSha, ok: true, note: `Merged by CI after ${res.docsOnly ? 'the gate and pr-gate for task documentation only' : res.approvals.length ? `the approval by ${res.approvals.map((a) => a.agent).join(', ')}` : 'the gate and three focused runs (integration branch, no review)'}.` }), createIfMissing: false });
  } catch (e) {
    if (expected) throw e; // A race or refusal must not overwrite normal event feedback.
    const why = e instanceof GhError && [405, 409].includes(e.status) ? `GitHub did not merge yet (${e.message.slice(0, 200)}); the next event retries` : `merge failed: ${e.message.slice(0, 200)}`;
    await upsertFeedback({ pr: number, gate: 'merge', text: renderFeedback({ gate: 'merge', sha: ctx.pr.headSha, ok: false, items: [why] }) });
    console.log(`::warning::#${number}: ${why}`);
    return { ...res, merge: false };
  }
  return res;
}

async function prNumbers() {
  const event = process.env.GITHUB_EVENT_PATH ? JSON.parse(readFileSync(process.env.GITHUB_EVENT_PATH, 'utf8')) : {};
  if (process.env.PR_NUMBER) return [Number(process.env.PR_NUMBER)];
  if (event.issue?.pull_request) return [event.issue.number];
  if (event.pull_request) return [event.pull_request.number];
  const sha = event.workflow_run?.head_sha;
  if (sha) return (await api('GET', repoPath(`/commits/${sha}/pulls`))).filter((p) => p.state === 'open').map((p) => p.number);
  return [];
}

export async function main() {
  const scheduled = process.env.GITHUB_EVENT_NAME === 'schedule';
  const expected = scheduled ? await recoveryCandidate() : null;
  const numbers = scheduled ? (expected ? [expected.number] : []) : await prNumbers();
  const lines = ['## review-merge', ''];
  for (const n of numbers) {
    const r = await handle(n, expected);
    lines.push(`- #${n}: ${r.merge ? 'merged' : 'not merged'}${r.reasons.length ? ' — ' + r.reasons.join('; ') : ''}`);
  }
  if (!numbers.length) lines.push('- no pull request for this event');
  appendSummary(lines.join('\n'));
}

if (import.meta.url === `file://${process.argv[1]}`) main().catch((e) => { console.error(e); process.exit(1); });
