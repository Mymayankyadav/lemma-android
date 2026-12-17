// SPDX-License-Identifier: MPL-2.0
// Focused device runs before the full device run (focused-device.yml; Mayank, 17 Dec 2026: "Can ci bot not start it
// according to our rules rather than relying of us"). The rule it applies (lemma-control notes/control-lessons.md):
//   - a PR body line `Focused tests: BrowserStateInstrumentation, BrowserEntryInstrumentation#linksPreservePersonalTabs`
//     names BrowserEntry steps (A40's tests argument, comma-separated);
//   - once `gate` (which includes the task's Scope) is green on the PR's current head H, CI runs browser-device.yml with
//     just those steps (both devices, both modes, no registered runners) three times, one after another, and posts each
//     result as the commit status `browser-device-focused` on H;
//   - only when all three pass does CI start the whole browser-device run on H (status `browser-device`);
//     if one fails there is no whole run on H, and a new head starts again;
//   - nothing is cancelled or stopped early: every leg runs to the end;
//   - a PR with no such line gets nothing automatic from here. browser-device is not a merge check: the merge bot and
//     its full-e2e smoke are unchanged.
// One chain per head. Editing the line after the chain started changes nothing on that head.
// Runs from the default branch only and never checks out or runs PR code.
import { api, appendSummary, repoPath, REPO } from './lib.mjs';

export const FOCUSED = 'browser-device-focused';
export const E2E = 'browser-device';
export const REPEATS = 3;
/** Pure. A PR into integration/<name> (rules/integration-branches) gets the same three focused runs and no full run. */
export function isIntegrationBase(baseRef) {
  return /^integration\//.test(String(baseRef ?? ''));
}
// A run still queued or running after 3 hours lost its runner or was dropped from the queue: one restart (marked
// "again"), so a chain run is started at most twice.
const STALE_MS = 3 * 3600e3;

/** Pure. The PR body's `Focused tests:` line -> { tests } (comma-joined step names), { problem }, or null. */
export function parseFocused(body) {
  const line = String(body ?? '').replace(/\r/g, '').split('\n').find((l) => /^Focused tests:/.test(l));
  if (line === undefined) return null;
  const raw = line.replace(/^Focused tests:/, '').replace(/[\s`]/g, '');
  if (!raw) return null;
  if (!/^[A-Za-z0-9_.#,]{1,500}$/.test(raw)) {
    return { problem: "the 'Focused tests:' line may hold only BrowserEntry step names (and #) separated by commas (at most 500 characters)" };
  }
  const tests = raw.split(',').filter(Boolean);
  if (!tests.length) return null;
  return { tests: tests.join(','), count: tests.length };
}

/** Pure. A status description written by this bot or by browser-device.yml for the chain -> { run, phase } or null. */
export function parseChain(description) {
  const d = String(description ?? '');
  let m = /^run ([1-9]) of \d+ (queued|running|retrying)/.exec(d);
  if (m) return { run: Number(m[1]), phase: m[2] === 'queued' ? 'queued' : 'running', again: /\bagain\b/.test(d) };
  m = /^([1-9]) of \d+ passed/.exec(d);
  if (m) return { run: Number(m[1]), phase: 'passed' };
  m = /^run ([1-9]) of \d+ failed/.exec(d);
  if (m) return { run: Number(m[1]), phase: 'failed' };
  return null;
}

/**
 * Pure. ctx = { pr: {number, body, draft, state, baseRef, headSha, headRepo, labels}, defaultBranch, repo,
 *   checks: {gate, 'pr-gate'}, focused: {state, description, updated_at} | null, e2e: {state} | null, now }
 *   -> { action: 'none' | 'focused' | 'full', run, again, tests, reasons }
 * checks values: 'success', 'failure', 'pending', 'skipped', 'missing', ... (the newest check run's state).
 */
export function evaluateFocused(ctx) {
  const { pr } = ctx;
  const none = (...reasons) => ({ action: 'none', run: 0, again: false, tests: '', reasons });
  if (pr.state !== 'open') return none('the PR is not open');
  if (pr.draft) return none('the PR is a draft');
  if (pr.headRepo && pr.headRepo !== ctx.repo) return none('the head branch is in another repository');
  const integration = isIntegrationBase(pr.baseRef);
  if (pr.baseRef !== ctx.defaultBranch && !integration) return none(`the base branch is ${pr.baseRef}, not ${ctx.defaultBranch}`);
  if ((pr.labels || []).includes('hold')) return none('the hold label is on');
  const list = parseFocused(pr.body);
  if (!list) return none('no "Focused tests:" line in the PR body: nothing runs automatically');
  if (list.problem) return none(list.problem);
  if (ctx.e2e) return none(`${E2E} has already started on this head`);
  if (ctx.checks?.gate !== 'success') return none(`gate is ${ctx.checks?.gate ?? 'missing'} on this head: focused runs start once it is green`);
  if (ctx.checks?.['pr-gate'] === 'failure') return none('pr-gate failed on this head: push a fix');

  const f = ctx.focused;
  const go = (action, run, again, reason) => ({ action, run, again, tests: list.tests, reasons: [reason] });
  if (!f) return go('focused', 1, false, `starting focused run 1 of ${REPEATS} (${list.count} test(s))`);
  const c = parseChain(f.description);
  if (!c) return none(`${FOCUSED} on this head has a description this bot does not know (${f.description}); Control decides`);
  if (f.state === 'failure' || f.state === 'error' || c.phase === 'failed') {
    return none(`focused run ${c.run} of ${REPEATS} failed on this head: no whole run on it (a new head starts again)`);
  }
  if (f.state === 'success') {
    if (c.phase === 'passed' && c.run >= REPEATS) {
      if (integration) return none(`all ${REPEATS} focused runs passed: a PR into ${pr.baseRef} gets no full run`);
      return go('full', 0, false, `all ${REPEATS} focused runs passed: starting ${E2E}`);
    }
    return none(`${FOCUSED} is success with an unexpected description (${f.description}); Control decides`);
  }
  // pending
  if (c.phase === 'passed') {
    if (c.run >= REPEATS) return none(`${FOCUSED} says ${c.run} passed but is still pending; Control decides`);
    return go('focused', c.run + 1, false, `focused run ${c.run} of ${REPEATS} passed: starting run ${c.run + 1}`);
  }
  const stale = ctx.now - Date.parse(f.updated_at) > STALE_MS;
  if (stale && !c.again) return go('focused', c.run, true, `focused run ${c.run} of ${REPEATS} has been ${c.phase} for over 3 hours: starting it again, once`);
  if (stale) return none(`focused run ${c.run} of ${REPEATS} is stuck after one restart; Control decides`);
  return none(`focused run ${c.run} of ${REPEATS} is ${c.phase}`);
}

async function checkStates(sha) {
  const runs = [];
  for (let page = 1; page <= 10; page++) {
    const r = await api('GET', repoPath(`/commits/${sha}/check-runs?per_page=100&page=${page}`));
    runs.push(...(r.check_runs || []));
    if ((r.check_runs || []).length < 100) break;
  }
  const out = {};
  for (const name of ['gate', 'pr-gate']) {
    const mine = runs.filter((r) => r.name === name).sort((a, b) => new Date(b.started_at) - new Date(a.started_at));
    out[name] = mine[0] ? (mine[0].status === 'completed' ? mine[0].conclusion : 'pending') : 'missing';
  }
  return out;
}

async function handle(number) {
  const pr = await api('GET', repoPath(`/pulls/${number}`));
  const defaultBranch = (await api('GET', repoPath(''))).default_branch;
  const sha = pr.head.sha;
  const combined = await api('GET', repoPath(`/commits/${sha}/status?per_page=100`));
  const statuses = combined.statuses || [];
  const ctx = {
    pr: { number, body: pr.body || '', draft: pr.draft, state: pr.state, baseRef: pr.base.ref, headSha: sha, headRef: pr.head.ref, headRepo: pr.head.repo?.full_name, labels: pr.labels.map((l) => l.name) },
    defaultBranch, repo: REPO, checks: await checkStates(sha),
    focused: statuses.find((s) => s.context === FOCUSED) || null, e2e: statuses.find((s) => s.context === E2E) || null,
    now: Date.now(),
  };
  const res = evaluateFocused(ctx);
  console.log(`#${number} ${sha}: ${res.action} ${JSON.stringify(res.reasons)}`);
  if (res.action === 'focused') {
    const again = res.again ? ' again' : '';
    await api('POST', repoPath(`/statuses/${sha}`), { state: 'pending', context: FOCUSED, description: `run ${res.run} of ${REPEATS} queued${again}` });
    await api('POST', repoPath('/actions/workflows/browser-device.yml/dispatches'), {
      ref: defaultBranch,
      inputs: { sha, pr: String(number), tests: res.tests, chain: `${res.run}${again}`, runners: 'none', devices: 'both', modes: 'both' },
    });
  } else if (res.action === 'full') {
    // The whole suite and every registered runner, both devices and modes: the run Control starts by hand today.
    await api('POST', repoPath(`/statuses/${sha}`), { state: 'pending', context: E2E, description: `queued after ${REPEATS} passing focused runs` });
    await api('POST', repoPath('/actions/workflows/browser-device.yml/dispatches'), { ref: defaultBranch, inputs: { sha, pr: String(number) } });
  }
  return res;
}

async function main() {
  const number = Number(process.env.PR_NUMBER);
  if (!Number.isInteger(number) || number <= 0) throw new Error('PR_NUMBER must be a pull request number');
  const r = await handle(number);
  appendSummary(`## focused-device\n\n- #${number}: ${r.action}${r.run ? ` (run ${r.run})` : ''} — ${r.reasons.join('; ')}`);
}

if (import.meta.url === `file://${process.argv[1]}`) main().catch((e) => { console.error(e); process.exit(1); });
