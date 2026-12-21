// SPDX-License-Identifier: MPL-2.0
// Focused device runs before the full device run (focused-device.yml; Mayank, 17 Dec 2026: "Can ci bot not start it
// according to our rules rather than relying of us"). The rule it applies (lemma-control notes/control-lessons.md):
//   - a PR body line `Focused tests: BrowserStateInstrumentation, BrowserEntryInstrumentation#linksPreservePersonalTabs`
//     names BrowserEntry steps (A40's tests argument, comma-separated);
//   - once `gate` (which includes the task's Scope) is green on the PR's current head H, CI runs browser-device.yml with
//     just those steps (both devices, both modes, no registered runners) three times in parallel, and posts the combined
//     result as the commit status `browser-device-focused` on H;
//   - only when all three pass does CI start the whole browser-device run on H (status `browser-device`);
//     if one fails there is no whole run on H, and a new head starts again;
//   - nothing is cancelled or stopped early: every leg runs to the end;
//   - a PR with no such line gets nothing automatic from here. browser-device is not a merge check: the merge bot and
//     its full-e2e smoke are unchanged.
// New generations bind the exact line, PR and SHA. In-flight serial chains preserve their original protocol.
// Runs from the default branch only and never checks out or runs PR code.
// Each eligible stack level runs its own three tests on its exact head. A union preview
// cannot earn focused credit. A stacked head never starts full e2e or merges into its parent.
import { experiment, trialSelection } from './a37-experiments.mjs';
import { stackSelection, landingSelection } from './stack-count.mjs';
import { api, loadBoard, appendSummary, CONFIG, matchesAny, paginate, repoPath, REPO } from './lib.mjs';

import { FOCUSED, SLOTS, history, selection, trialFinished, reservation, inspect, launch, confirmed, legacyStatus } from './parallel-focused.mjs';
export { FOCUSED };
export const E2E = 'browser-device';
export const REPEATS = 3;
export const PREVIEW = 'browser-device-check';
export const STACK_MAX = 12;
export const UNION_MAX = 2000;
// D-16: A41 is the only task outside task/*. Match gate.mjs's A41 component even after a retarget.
const A41_BRANCH = 'claude/project-thread-d78gi6';
/** Pure. A candidate still needs a unique open parent in this repository at each level (stackFor). */
export function isStackedBase(baseRef) {
  return baseRef === A41_BRANCH || /^task\/[A-Za-z0-9._\/-]+$/.test(String(baseRef ?? ''));
}
/** Pure. A PR into integration/<name> (rules/integration-branches) gets the same three focused runs and no full run. */
export function isIntegrationBase(baseRef) {
  return /^integration\//.test(String(baseRef ?? ''));
}
// A run still queued or running after 3 hours lost its runner or was dropped from the queue: one restart (marked
// "again"), so a chain run is started at most twice.
const STALE_MS = 3 * 3600e3;

/** Pure. The PR body's `Focused tests:` line -> { tests } (comma-joined step names), { problem }, or null. */
export function parseFocused(body) {
  const lines = String(body ?? '').replace(/\r/g, '').split('\n').filter((l) => /^Focused tests:/.test(l));
  if (lines.length > 1) return { problem: 'expected a single Focused tests line' };
  const line = lines[0];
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

/**
 * Pure. self = {number, baseRef, headRepo, body}; open = the repository's open PRs as {number, headRef, headRepo, baseRef,
 * body}. Walks base branches down to the PR into integration/<name> -> { levels: [numbers, lowest first], tests, count }
 * or { problem }. tests = the union of every level's Focused tests steps, lowest level first, then this PR's own.
 */
export function stackFor(self, open, repo) {
  const below = [];
  const seen = new Set([self.number]);
  let base = self.baseRef;
  for (;;) {
    if (below.length >= STACK_MAX) return { problem: `the stack below is deeper than ${STACK_MAX} PRs` };
    const owners = open.filter((p) => p.headRef === base && p.headRepo === repo);
    if (owners.length !== 1) return { problem: `${owners.length ? 'more than one' : 'no'} open PR has ${base} as its head branch` };
    const p = owners[0];
    if (base === A41_BRANCH && p.number !== 92) return { problem: `${base} must belong to A41 PR #92` };
    if (seen.has(p.number)) return { problem: `the stack loops back to #${p.number}` };
    seen.add(p.number);
    below.push(p);
    if (isIntegrationBase(p.baseRef)) break;
    if (!isStackedBase(p.baseRef)) return { problem: `#${p.number} is into ${p.baseRef}: a stack must end at a PR into integration/*` };
    base = p.baseRef;
  }
  const tests = [];
  for (const p of [...below].reverse().concat([self])) {
    const list = parseFocused(p.body);
    if (list?.problem) return { problem: `#${p.number || self.number}: ${list.problem}` };
    for (const t of list ? list.tests.split(',') : []) if (!tests.includes(t)) tests.push(t);
  }
  if (!tests.length) return { problem: 'no level of the stack has a "Focused tests:" line' };
  const joined = tests.join(',');
  // A preview-size limit must never suppress this task's own three focused slots.
  return { levels: below.reverse().map((p) => p.number), tests: joined, count: tests.length };
}

/**
 * Pure. The stacked-PR half of evaluateFocused. ctx adds stack (stackFor's result), protectedHit (protected paths this PR
 * changes, from main's ci/gate.json) and preview ({state, description, updated_at} of browser-device-check) | null.
 */
function stackGuard(ctx) {
  const none = (...reasons) => ({ action: 'none', run: 0, again: false, tests: '', reasons });
  const s = ctx.stack;
  if (!s) return none('the stack below this PR could not be read');
  if (s.problem) return none(`no stacked preview: ${s.problem}`);
  if ((ctx.protectedHit || []).length) return none(`no stacked preview: this PR changes protected path(s) ${ctx.protectedHit.join(', ')}`);
  if (ctx.checks?.gate !== 'success') return none(`gate is ${ctx.checks?.gate ?? 'missing'} on this head: the stacked preview starts once it is green`);
  if (ctx.checks?.['pr-gate'] === 'failure') return none('pr-gate failed on this head: push a fix');
  return null;
}
export function evaluatePreview(ctx) {
  const blocked = stackGuard(ctx);
  if (blocked) return blocked;
  const s = ctx.stack;
  const none = (...reasons) => ({ action: 'none', run: 0, again: false, tests: '', reasons });
  if (s.tests.length > UNION_MAX) return none(`no stacked preview: tests together exceed ${UNION_MAX} characters`);
  if (ctx.preview) return none(`a stacked preview is already ${ctx.preview.state} on this head: a new head (a fix or a carry) starts the next`);
  return { action: 'preview', run: 0, again: false, tests: s.tests, levels: s.levels,
    reasons: [`stacked on ${s.levels.map((n) => '#' + n).join(' <- ')}: one preview run of ${s.count} test(s), lowest level first`] };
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
  const stacked = isStackedBase(pr.baseRef);
  if (stacked) {
    if ((pr.labels || []).includes('hold')) return none('the hold label is on');
    const guard = stackGuard(ctx);
    if (guard) return guard;
  }
  const integration = stacked || isIntegrationBase(pr.baseRef);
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
  if (f?.parallelWaiting) return none(f.description);
  if (!f) return { ...go('focused', 1, false, `parallel focused runs (${list.count} test(s))`), slots: SLOTS };
  // A dispatch made by the previous main branch can finish under the original serial protocol.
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
  // Old serial chains never supply stack credit or launch serial follow-ups.
  if (stacked) return none('waiting for the parallel stack generation');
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

// A stale stack can fail before the first reservation. Keep this diagnostic out of
// the device and stack proof contexts. A reporting error must never change dispatch.
async function reportPlan({ pr, number, controller, request, statuses, defaultBranch }, mismatch) {
  const native = repo => repo?.id === 1479538925 && repo.full_name === REPO;
  const context = 'stack-plan/' + number;
  const previous = statuses.find(s => s.context === context && s.creator?.login === 'github-actions[bot]');
  if (!mismatch && previous?.state !== 'error') return;
  if (REPO !== 'Mymayankyadav/lemma-android' || defaultBranch !== 'main' ||
      !/^[1-9]\d{0,16}$/.test(String(controller)) || !Number.isSafeInteger(Number(controller)) ||
      !selection(pr, parseFocused(pr.body)?.tests) || pr.number !== number ||
      !native(pr.head.repo) || !native(pr.base.repo) || !isStackedBase(pr.head.ref) ||
      (pr.head.ref === A41_BRANCH && number !== 92)) return;
  if (mismatch) {
    if (previous?.state === 'error' || statuses.some(s => s.context === FOCUSED || s.context === E2E ||
        s.context === PREVIEW || s.context?.startsWith(FOCUSED + '/') ||
        s.context?.startsWith('stacked-focused/'))) return;
  }

  const latest = await request('GET', repoPath('/pulls/' + number));
  if (latest.number !== number || latest.state !== 'open' || latest.draft ||
      latest.labels.some(l => l.name === 'hold') || latest.body !== pr.body ||
      !['head', 'base'].every(side => native(latest[side].repo) &&
        latest[side].ref === pr[side].ref && latest[side].sha === pr[side].sha)) return;
  await request('POST', repoPath('/statuses/' + pr.head.sha), {
    context, state: mismatch ? 'error' : 'success',
    description: mismatch
      ? `Stack changed between #${mismatch.child} and #${mismatch.parent}. This planner started no device tests.`
      : 'Stack planning recovered. Device results are reported separately.',
    target_url: `https://github.com/${REPO}/actions/runs/${controller}`,
  });
}

export async function handle(number, io = {}) {
  // Dependency injection lets local tests exercise the entire coordinator without credentials.
  const request = io.request ?? api, list = io.list ?? paginate;
  const states = io.states ?? checkStates, controller = io.controller ?? process.env.GITHUB_RUN_ID;
  const pr = await request('GET', repoPath(`/pulls/${number}`));
  const defaultBranch = (await request('GET', repoPath(''))).default_branch;
  const sha = pr.head.sha;
  const statuses = await history(sha, request);
  const ctx = {
    pr: { number, body: pr.body || '', draft: pr.draft, state: pr.state, baseRef: pr.base.ref, headSha: sha, headRef: pr.head.ref, headRepo: pr.head.repo?.full_name, labels: pr.labels.map((l) => l.name) },
    defaultBranch, repo: REPO, checks: await states(sha),
    focused: statuses.find((s) => s.context === FOCUSED && s.creator?.login === 'github-actions[bot]') || null, e2e: statuses.find((s) => s.context === E2E) || null,
    now: Date.now(),
  };
  const trial=experiment(pr.head.ref);
  const stacked = isStackedBase(pr.base.ref);
  const report = mismatch => reportPlan({ pr, number, controller, request, statuses, defaultBranch }, mismatch)
    .catch(() => console.warn('Could not publish the stack planning diagnostic'));
  if(trial && (!stacked || defaultBranch!=='main' || REPO!=='Mymayankyadav/lemma-android')) {
    return {action:'none',reasons:['ineligible experiment base']};
  }
  let lower;
  if (stacked) {
    const live = await list(repoPath('/pulls?state=open'));
    const open = live.map((p) => ({
      number: p.number, headRef: p.head.ref, headRepo: p.head.repo?.full_name, baseRef: p.base.ref, body: p.body || '' }));
    ctx.stack = stackFor({ number, baseRef: pr.base.ref, headRepo: pr.head.repo?.full_name, body: pr.body || '' }, open, REPO);
    const files = await list(repoPath(`/pulls/${number}/files`));
    ctx.protectedHit = [...new Set(files.flatMap((f) => [f.filename, f.previous_filename].filter(Boolean))
      .filter((p) => matchesAny(p, CONFIG.protected)))];
    if (ctx.stack.problem || !files.length || files.length !== pr.changed_files || new Set(files.map(f => f.filename)).size !== files.length || ctx.protectedHit.length ||
        pr.head.repo?.full_name !== REPO || pr.state !== 'open' || pr.draft ||
        pr.labels.some(l => l.name === 'hold') || !parseFocused(pr.body)?.tests) {
      return { action:'none', reasons:[ctx.stack.problem || 'ineligible stack or incomplete files'] };
    }
    lower = live.find(p => p.number === ctx.stack.levels.at(-1));
    const bottom = live.find(p => p.number === ctx.stack.levels[0]);
    if (bottom?.base.ref !== 'integration/lemma-android') throw Error('invalid stack root');
    let child = pr;
    for (const n of [...ctx.stack.levels].reverse()) {
      const parent = live.find(p => p.number === n);
      if (parent?.state !== 'open' || parent.head.repo?.full_name !== REPO ||
          parent.base.repo?.full_name !== REPO) throw Error('stack changed during planning');
      if (parent.head.sha !== child.base.sha) {
        if (!trial && ctx.checks.gate === 'success' && ctx.checks['pr-gate'] !== 'failure' &&
            [parent.head.sha, child.base.sha].every(sha => /^[0-9a-f]{40}$/.test(sha))) {
          await report({ child: child.number, parent: n });
        }
        throw Error('stack changed during planning');
      }
      child = parent;
    }
  }
  const selectedFor = async (p, parent) => {
    const plain = selection(p, parseFocused(p.body)?.tests);
    if(trial) {
      const {experimentGate}=await import('./gate.mjs');
      const result=await experimentGate(p,{
        board:await (io.board??loadBoard)(), files:await list(repoPath('/pulls/'+number+'/files')),
        openPrs:await list(repoPath('/pulls?state=open')),
      },request,list);
      if(result.failures.length || p.number!==number || !result.spec || parent?.number!==result.spec.anchor ||
         parent?.head?.sha!==result.spec.parent) throw Error('invalid experiment');
      const current=trialSelection(p,plain,result.spec);
      for(const sha of result.earlier) {
        const prior={...p,head:{...p.head,sha}};
        if (!await trialFinished(trialSelection(prior,selection(prior,plain.tests),result.spec),request)) {
          throw Error('earlier experiment slots are not complete');
        }
      }
      return current;
    }
    if(experiment(p.head.ref)) throw Error('unexpected experiment branch');
    return stacked ? stackSelection(p, plain, parent) : landingSelection(p, plain, statuses, request);
  };
  const selected = await selectedFor(pr, lower);
  const freshSelection = p => stacked ?
    request('GET', repoPath('/pulls/' + lower.number)).then(parent => selectedFor(p,parent)) :
    selectedFor(p,null);
  const batch = reservation(statuses, selected);
  if(trial && (batch?.changed || (!batch && ctx.focused) ||
      statuses.filter(s=>s.context===FOCUSED && s.description?.startsWith('parallel ')).length>1)) {
    throw Error('experiment head or focused line already used');
  }
  const pause = ms => new Promise(resolve => setTimeout(resolve, ms));
  if (stacked && !batch) ctx.focused = null;
  if (!batch && !stacked && ctx.focused) {
    const old = await legacyStatus(statuses, request, pause);
    if (old?.state === 'failure' && ctx.focused.state !== 'failure') {
      await request('POST', repoPath('/statuses/' + sha), old);
    }
    ctx.focused = old;
  }
  if (batch) {
    if (batch.blocked) throw Error(batch.blocked);
    if (batch.changed) ctx.focused = null;
    else {
      const result = await inspect(batch, statuses, request, pause);
      const f = ctx.focused;
      if (result.state === 'pending') {
        if (f?.state === 'success') {
          await request('POST', repoPath('/statuses/' + sha), { state: 'pending', context: FOCUSED, description: result.reason });
        }
        // No child or a definitively refused dispatch can be recovered on the next wake.
        if (result.missing) ctx.focused = null;
        else ctx.focused = { state: 'pending', description: result.reason, parallelWaiting: true };
      } else {
        if (f?.state !== result.state || f.description !== result.description || f.target_url !== result.target_url) {
          const latest = await request('GET', repoPath('/pulls/' + number));
          if ((await freshSelection(latest))?.key !== batch.key ||
              latest.base.ref !== pr.base.ref || latest.base.sha !== pr.base.sha || latest.state !== 'open' ||
              latest.draft || latest.labels.some(l => l.name === 'hold')) throw Error('PR changed during evaluation');
          await request('POST', repoPath('/statuses/' + sha), result);
        }
        ctx.focused = result;
      }
    }
  }
  const res = evaluateFocused(ctx);
  console.log(`#${number} ${sha}: ${res.action} ${JSON.stringify(res.reasons)}`);
  if (res.action === 'focused' || res.action === 'full') {
    const fresh = await request('GET', repoPath('/pulls/' + number));
    const current = await freshSelection(fresh);
    if (!current || current.key !== selected?.key || fresh.base.ref !== pr.base.ref || fresh.base.sha !== pr.base.sha ||
        fresh.state !== 'open' || fresh.draft || fresh.labels.some(l => l.name === 'hold')) {
      throw Error('PR changed before dispatch');
    }
    if (res.action === 'full') {
      const proof = await confirmed(fresh, current.tests, await history(sha, request), request);
      const c = parseChain(proof?.description);
      if (proof?.state !== 'success' || c?.phase !== 'passed' || c.run !== REPEATS) {
        throw Error('focused evidence changed before full dispatch');
      }
    }
  }
  if (res.action === 'focused' && res.slots) {
    await launch(selected, statuses, defaultBranch, controller, request);
    if (!trial) await report(null);
  } else if (res.action === 'focused') {
    const again = res.again ? ' again' : '';
    await request('POST', repoPath(`/statuses/${sha}`), { state: 'pending', context: FOCUSED, description: `run ${res.run} of ${REPEATS} queued${again}` });
    await request('POST', repoPath('/actions/workflows/browser-device.yml/dispatches'), {
      ref: defaultBranch,
      inputs: { sha, pr: String(number), tests: res.tests, chain: `${res.run}${again}`, runners: 'none', devices: 'both', modes: 'both' },
    });
  } else if (res.action === 'full') {
    // The whole suite and every registered runner, both devices and modes: the run Control starts by hand today.
    await request('POST', repoPath(`/statuses/${sha}`), { state: 'pending', context: E2E, description: `queued after ${REPEATS} passing focused runs` });
    await request('POST', repoPath('/actions/workflows/browser-device.yml/dispatches'), { ref: defaultBranch, inputs: { sha, pr: String(number) } });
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
