// SPDX-License-Identifier: MPL-2.0
// Only the default-branch evaluator writes the aggregate. Its per-PR concurrency group serializes
// reservations and reconciliation. Every evaluation reads all receipts, even after a coalesced wake.
import { landingSelection, stackMark } from './stack-count.mjs';
import { createHash } from 'node:crypto';
import { api, repoPath, REPO } from './lib.mjs';

export const FOCUSED = 'browser-device-focused';
export const SLOTS = [1, 2, 3];
const BOT = 'github-actions[bot]';
const WORKFLOW_ID = 455331072;
const MARK = /^parallel ([1-9]\d{0,6}) ([1-9]\d{0,16}) ([a-f0-9]{64})$/;
const hash = text => createHash('sha256').update(text).digest('hex');
const source = id => `https://github.com/${REPO}/actions/runs/${id}`;
const context = (b, n) => `${FOCUSED}/${b.pr}/${b.id}/${n}`;
const chain = (b, n) => `p${n}.${b.id}` + (b.experiment ? '.x' : '');
const requestLine = b => 'requested ' + (b.testDigest || hash(b.tests));
const marker = b => `parallel ${b.pr} ${b.id} ${b.key}`;
const validId = id => /^[1-9]\d{0,16}$/.test(String(id)) && Number.isSafeInteger(Number(id));
const current = (s, aggregate) => s?.state === aggregate.state && s.description === aggregate.description &&
  s.target_url === aggregate.target_url && s.creator?.login === BOT;

export function selection(pr, tests) {
  const lines = String(pr.body || '').split(/\r?\n/).filter(l => l.startsWith('Focused tests:'));
  if (lines.length !== 1 || !tests || !/^[a-f0-9]{40}$/.test(pr.head.sha) || !/^[1-9]\d{0,6}$/.test(pr.number)) return null;
  return { pr: pr.number, sha: pr.head.sha, tests, key: hash(JSON.stringify([pr.number, pr.head.sha, lines[0], tests])) };
}

// The combined status endpoint drops superseded failures. Status IDs are monotonic in this repository.
// Deduplicate page overlap, reject truncation and preserve all previous attempts of the same slot.
export async function history(sha, read = api) {
  const rows = new Map();
  for (let i = 1; i <= 30; i++) {
    const page = await read('GET', repoPath(`/commits/${sha}/statuses?per_page=100&page=${i}`));
    if (!Array.isArray(page) || page.length > 100) throw Error('invalid status page');
    for (const s of page) {
      if (!Number.isSafeInteger(s?.id) || s.id <= 0) throw Error('invalid status ID');
      if (rows.has(s.id) && JSON.stringify(rows.get(s.id)) !== JSON.stringify(s)) throw Error('ambiguous status history');
      rows.set(s.id, s);
    }
    if (page.length < 100) return [...rows.values()].sort((a, b) => b.id - a.id);
  }
  throw Error('incomplete focused status history');
}

export function reservation(rows, selected) {
  rows = rows.filter(s => s.creator?.login === BOT);
  const reservations = rows.filter(s => s.context === FOCUSED && s.description?.startsWith('parallel '));
  const newest = reservations.find(s => s.description.startsWith(`parallel ${selected?.pr} `));
  if (!newest) {
    if (rows.some(s => s.context === 'focused-line-changed/' + selected?.pr)) return { changed: true };
    if (reservations.some(s => !MARK.test(s.description)) ||
        rows.some(s => s.context.startsWith(`${FOCUSED}/${selected?.pr}/`))) return { blocked: 'missing reservation' };
    return reservations.length ? { changed: true } : null;
  }
  const m = MARK.exec(newest.description);
  if (!m || !validId(m[2]) || newest.state !== 'pending' || newest.creator?.login !== BOT ||
      newest.target_url !== source(m[2])) return { blocked: 'invalid reservation' };
  if (rows.some(s => s.context === 'focused-line-changed/' + selected?.pr && s.id > newest.id)) return { changed: true };
  if (!selected || Number(m[1]) !== selected.pr || m[3] !== selected.key) return { changed: true };
  return { ...selected, id: m[2], start: newest.id };
}

function childOK(run, b, n, url) {
  return validId(run?.id) && url === source(run.id) && run.repository?.full_name === REPO &&
    run.workflow_id === WORKFLOW_ID && run.path === '.github/workflows/browser-device.yml' &&
    run.event === 'workflow_dispatch' && run.head_branch === 'main' && run.actor?.login === BOT &&
    run.run_attempt === 1 && run.display_title === `focus-${b.pr}-${b.sha}-${chain(b, n)}`;
}

// Each launch is reserved before its POST. A definite HTTP refusal may be retried on a later wake.
// A timeout or other ambiguous response is not evidence of rejection. Never duplicate a possibly live slot.
export async function launch(selected, rows, ref, id, request = api) {
  let b = reservation(rows, selected);
  if (b?.blocked || !selected || ref !== 'main' || !validId(id)) throw Error('invalid parallel launch');
  const post = body => request('POST', repoPath('/statuses/' + selected.sha), body);
  if (!b || b.changed) {
    b = { ...selected, id: String(id) };
    if (b.stack) await post(stackMark(b, source(b.id)));
    await post({ context: FOCUSED, state: 'pending', description: marker(b), target_url: source(b.id) });
  }
  const attempts = await Promise.allSettled(SLOTS.map(async n => {
    const slot = context(b, n);
    const prior = rows.filter(s => s.context === slot && s.creator?.login === BOT);
    if (prior.length && !(prior.length === 2 && prior[0].description === 'dispatch refused' &&
        prior[0].state === 'error' && prior[1].description === requestLine(b) && prior[1].state === 'pending' &&
        prior.every(s => s.creator?.login === BOT && s.target_url === source(b.id)))) return;
    const record = (state, description) => post({ context: slot, state, description, target_url: source(b.id) });
    await record('pending', requestLine(b));
    try {
      await request('POST', repoPath('/actions/workflows/browser-device.yml/dispatches'), {
        ref, inputs: { sha: b.sha, pr: String(b.pr), tests: b.tests, chain: chain(b, n), runners: 'none',
          devices: 'both', modes: 'both', suite: true, journey: 'none', shard_offset: '0' },
      });
    } catch (e) {
      if ([400, 403, 404, 422, 429].includes(e.status)) await record('error', 'dispatch refused');
      throw e;
    }
  }));
  if (attempts.some(a => a.status === 'rejected')) throw Error('incomplete parallel dispatch; check the reserved slots');
}

// The reservation already records the original coordinator run ID. Keep
// that identity across main updates. Do not use today's main for an old slot.
async function trialRevision(b,read) {
  const run=await read('GET',repoPath('/actions/runs/'+b.id));
  if(String(run?.id)!==String(b.id) || run.run_attempt!==1 || run.repository?.id!==1479538925 ||
    run.repository?.full_name!==REPO || run.path!=='.github/workflows/focused-device.yml' ||
    run.head_branch!=='main' || run.event!=='workflow_dispatch' || run.actor?.login!==BOT ||
    run.status!=='completed' || !/^[0-9a-f]{40}$/.test(run.head_sha)) return null;
  return run.head_sha;
}

// Independently check experiment completion at the native job boundary.
// A workflow success with a skipped leg must never select a winner.
async function trialJobs(run,read) {
  const reply=await read('GET',repoPath('/actions/runs/'+run.id+'/jobs?filter=latest&per_page=100'));
  const jobs=reply?.jobs;
  const ok=j=>j.status==='completed' && j.conclusion==='success' && j.run_id===run.id && j.run_attempt===1;
  const unique=name=>jobs.filter(j=>j.name===name);
  if (!Array.isArray(jobs) || reply.total_count!==jobs.length ||
      new Set(jobs.map(j=>j.id)).size!==jobs.length || jobs.some(j=>!validId(j.id)) ||
      jobs.filter(j=>j.name.startsWith('browser device (')).length!==4) return false;
  for(const name of ['plan','report','browser device']) {
    const found=unique(name);
    if(found.length!==1 || !ok(found[0])) return false;
  }
  for (const device of ['phone','tablet']) for(const mode of ['day','night']) {
    const found=unique('browser device ('+device+', '+mode+', shard 0)');
    if(found.length!==1 || !ok(found[0])) return false;
    const steps=found[0].steps?.filter(s=>s.name==="Run the browser host's device tests");
    if(steps?.length!==1 || steps[0].conclusion!=='success') return false;
  }
  return true;
}

async function assess(b, rows, read, pause) {
  const pending = reason => ({ state: 'pending', reason });
  if (!b || b.blocked || b.changed) return pending('no matching generation');
  const checked = await Promise.allSettled(SLOTS.map(async n => {
    const records = rows.filter(s => s.context === context(b, n));
    if (!records.length) return { missing: true };
    if (records.some(s => s.creator?.login !== BOT || s.id <= b.start)) return {};
    const claims = records.filter(s => s.target_url === source(b.id)).reverse();
    const events = records.filter(s => s.target_url !== source(b.id)).reverse();
    const requested = s => s?.state === 'pending' && s.description === requestLine(b);
    const refused = s => s?.state === 'error' && s.description === 'dispatch refused';
    if (!requested(claims[0])) return {};
    if (claims.length === 2 && refused(claims[1]) && !events.length) return { missing: true };
    if (claims.length !== 1 && !(claims.length === 3 && refused(claims[1]) && requested(claims[2]))) return {};
    if (!events.length) return {};
    const url = events[0].target_url;
    const id = url?.split('/').at(-1);
    if (!validId(id) || source(id) !== url) return {};
    const load = () => read('GET', repoPath('/actions/runs/' + id));
    let run = await load();
    // The report wakes us just before the child completes. Completion order is arbitrary.
    // Re-read the run before granting credit, including when earlier wakes were coalesced.
    if (!childOK(run, b, n, url) || events[0].id <= claims.at(-1).id ||
        events.some(s => s.target_url !== url || s.description !== (b.testDigest || hash(b.tests)))) return {};
    const terminal = events.at(-1).state;
    if (terminal === 'pending') return {};
    for (let i = 0; pause && run.status !== 'completed' && i < 12; i++) {
      await pause(5000);
      run = await load();
    }
    if (!childOK(run, b, n, url) || run.status !== 'completed') return {};
    if (events.some(s => s.state === 'failure' || s.state === 'error') || run.conclusion !== 'success') {
      return { failure: { context: FOCUSED, state: 'failure', target_url: url,
        description: `run ${n} of 3 failed: browser device ${run.conclusion}` } };
    }
    if (events.length !== 2 || events[0].state !== 'pending' || terminal !== 'success') return {};
    if (b.experiment && (!/^[0-9a-f]{40}$/.test(run.head_sha) || run.repository?.id!==1479538925 ||
        !await trialJobs(run,read))) return {};
    return { url,main:run.head_sha };
  }));
  // An outage reading one sibling must not hide an independently confirmed failure.
  const receipts = checked.filter(r => r.status === 'fulfilled').map(r => r.value);
  const failure = receipts.find(r => r.failure);
  if (failure) return failure.failure;
  const unavailable = checked.find(r => r.status === 'rejected');
  if (unavailable) throw unavailable.reason;
  if (receipts.some(r => r.missing)) return { ...pending('recover reserved dispatch'), missing: true };
  if (receipts.some(r => !r.url) || new Set(receipts.map(r => r.url)).size !== SLOTS.length) {
    return pending('waiting for three distinct completed first attempts and matching receipts');
  }
  if(b.experiment) {
    const revision=await trialRevision(b,read);
    if(!revision || receipts.some(r=>r.main!==revision)) return pending('unverified experiment controller revision');
  }
  return { context: FOCUSED, state: 'success', description: '3 of 3 passed', target_url: receipts[2].url };
}

// The aggregate can turn red before its siblings finish. A later trial
// head may launch only after all three old first attempts have stopped.
export async function trialFinished(selected,read) {
  const rows=await history(selected.sha,read);
  const b=reservation(rows,selected);
  if (!b?.experiment || b.blocked || b.changed || rows.filter(s=>s.creator?.login===BOT &&
      s.context===FOCUSED && s.description?.startsWith('parallel ')).length!==1) return false;
  const revision=await trialRevision(b,read);
  if(!revision) return false;
  const ids=new Set();
  for (const n of SLOTS) {
    const slot=rows.filter(s=>s.context===context(b,n));
    if(slot.some(s=>s.creator?.login!==BOT || s.id<=b.start)) return false;
    const claims=slot.filter(s=>s.target_url===source(b.id));
    const requested=s=>s?.state==='pending' && s.description===requestLine(b);
    if(!requested(claims[0]) || !(claims.length===1 || (claims.length===3 && requested(claims[2]) &&
       claims[1].state==='error' && claims[1].description==='dispatch refused'))) return false;
    const events=slot.filter(s=>s.target_url!==source(b.id));
    if(events.length!==2 || events[1].state!=='pending' || !['failure','success'].includes(events[0].state) ||
       events.some(s=>s.id<=claims[0].id || s.description!==hash(b.tests) || s.target_url!==events[0].target_url)) return false;
    const url=events[0].target_url,id=url?.split('/').at(-1);
    if(!validId(id) || url!==source(id)) return false;
    const run=await read('GET',repoPath('/actions/runs/'+id));
    if(!childOK(run,b,n,url) || run.repository.id!==1479538925 || run.head_sha!==revision ||
       run.status!=='completed' || !['failure','success','timed_out'].includes(run.conclusion)) return false;
    ids.add(id);
  }
  return ids.size===3;
}

// Serial status writes predate reservations. A queued/running slot must finish, but a later
// selector edit must not start the next serial slot. Parallel aggregate URLs are child URLs,
// so exclude those from the set of actual old serial executions.
async function serialEvidence(rows, read, pause, final = null) {
  const childUrls = new Set(rows.filter(s => s.context.startsWith(FOCUSED + '/')).map(s => s.target_url));
  const old = rows.filter(s => s.context === FOCUSED && !childUrls.has(s.target_url) &&
    /^(?:run [1-3] of 3 (?:queued|running|retrying|failed:)|[1-3] of 3 passed)/.test(s.description));
  const pending = { state: 'pending', reason: 'waiting for previous serial results' };
  const queued = old.filter(s => s.state === 'pending' && /^run [1-3] of 3 (queued|retrying)/.test(s.description));
  const urls = [...new Set(old.map(s => s.target_url).filter(Boolean))];
  const checks = await Promise.allSettled(urls.map(async url => {
    const id = url.split('/').at(-1);
    if (!validId(id) || url !== source(id)) return null;
    const load = () => read('GET', repoPath('/actions/runs/' + id));
    const trusted = run => run?.path === '.github/workflows/browser-device.yml' && run.workflow_id === WORKFLOW_ID &&
      run.repository?.full_name === REPO && run.event === 'workflow_dispatch' && run.head_branch === 'main' &&
      run.actor?.login === BOT && String(run.id) === id && run.display_title === 'browser-device';
    let run = await load();
    if (!run) return pending;
    if (!trusted(run)) return null;
    const byRun = old.filter(s => s.target_url === url);
    const failure = byRun.find(s => s.state === 'failure' && /^run [1-3] of 3 failed:/.test(s.description));
    const passes = byRun.filter(s => /^[123] of 3 passed$/.test(s.description) &&
      s.state === (s.description.startsWith('3') ? 'success' : 'pending'));
    for (let i = 0; pause && (passes.length || failure) && run.status !== 'completed' && i < 12; i++) {
      await pause(5000);
      run = await load();
    }
    if (!trusted(run) || run.status !== 'completed' || run.run_attempt !== 1) return pending;
    if (failure && ['failure', 'timed_out'].includes(run.conclusion)) {
      return { state: 'failure', context: FOCUSED, description: failure.description, target_url: url };
    }
    if (!passes.length || passes.some(s => s.description !== passes[0].description) ||
        failure || run.conclusion !== 'success') return pending;
    return { state: 'success', pass: passes[0] };
  }));
  const outcomes = checks.filter(r => r.status === 'fulfilled' && r.value).map(r => r.value);
  const failure = outcomes.find(r => r.state === 'failure');
  if (failure) return failure;
  if (checks.some(r => r.status === 'rejected') || outcomes.some(r => r.state !== 'success')) return pending;
  const passed = outcomes.map(r => r.pass).sort((a, b) => a.id - b.id);
  if (queued.some(q => !passed.some(s => s.id > q.id && s.description[0] === q.description[4]))) return pending;
  // A late successful restart cannot stand in for the other two slots or erase an older failure.
  // A replacement parallel list only waits for actual earlier work and receives no serial credit.
  if (final) {
    const one = passed.find(s => s.description[0] === '1');
    const two = passed.find(s => s.description[0] === '2' && s.id > one?.id);
    if (!two || !passed.includes(final) || final.description !== '3 of 3 passed' || final.id <= two.id) return pending;
  }
  return { state: 'success' };
}

export async function legacyStatus(rows, read = api, pause = null) {
  const trusted = rows.filter(s => s.creator?.login === BOT);
  const f = trusted.find(s => s.context === FOCUSED);
  if (!f || (f.state !== 'success' && !trusted.some(s => s.context === FOCUSED && s.state === 'failure'))) return f;
  const result = await serialEvidence(trusted, read, pause, f.state === 'success' ? f : null);
  if (result.state === 'failure') return result;
  if (result.state !== 'success') return { ...result, description: result.reason, parallelWaiting: true };
  return f;
}

// A line edit creates new runs. It cannot delete evidence belonging to this same PR and SHA.
// Each earlier cohort must have three completed first attempts. A valid red always wins, even
// when its final callback arrived after the replacement line had already earned three passes.
export async function inspect(b, rows, read = api, pause = null) {
  if (!b || b.blocked || b.changed) return { state: 'pending', reason: 'no matching generation' };
  rows = rows.filter(s => s.creator?.login === BOT);
  const previous = rows.flatMap(row => {
    const m = MARK.exec(row.description);
    if (row.id >= b.start || row.context !== FOCUSED || row.state !== 'pending' || !m ||
        Number(m[1]) !== b.pr || row.target_url !== source(m[2]) || !validId(m[2])) return [];
    const old = { pr: b.pr, sha: b.sha, id: m[2], start: row.id };
    const claim = rows.find(s => SLOTS.some(n => s.context === context(old, n)) && s.target_url === row.target_url &&
      s.state === 'pending' && /^requested [0-9a-f]{64}$/.test(s.description));
    if (!claim) return [Promise.resolve({ state: 'pending' })];
    return [assess({ ...old, testDigest: claim.description.slice(10) }, rows, read, pause)];
  });
  const proofs = await Promise.allSettled([assess(b, rows, read, pause), ...previous, serialEvidence(rows, read, pause)]);
  const failed = proofs.find(p => p.status === 'fulfilled' && p.value.state === 'failure');
  if (failed) return failed.value;
  const unavailable = proofs.find(p => p.status === 'rejected');
  if (unavailable) throw unavailable.reason;
  if (proofs[0].value.state === 'success' && proofs.some(p => p.value.state !== 'success')) {
    return { state: 'pending', reason: 'waiting for earlier focused evidence on this head' };
  }
  return proofs[0].value;
}

// Keep existing serial runs readable. Once a parallel reservation exists, an old aggregate alone
// cannot grant a merge or start a full run, even on the same commit after a body edit.
// `chosen` is only for carried-focused.mjs, which has already proved that the head lands the
// tested tree of its first parent and passes that parent's own selection or stacked selection.
export async function confirmed(pr, tests, rows, read = api, chosen = null) {
  const f = rows.find(s => s.context === FOCUSED && s.creator?.login === BOT);
  const expected = chosen || await landingSelection(pr, selection(pr, tests), rows, read);
  if (!expected) return null;
  const b = reservation(rows, expected);
  if (!b) {
    const old = await legacyStatus(rows, read);
    return old?.state === 'success' ? old : null;
  }
  if (!f || b.changed || b.blocked || f.state !== 'success' || f.id <= b.start) return null;
  const result = await inspect(b, rows, read);
  return result.state === 'success' && current(f, result) ? f : null;
}
