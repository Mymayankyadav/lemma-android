// SPDX-License-Identifier: MPL-2.0
// Integration repairs require a verified task prefix; PR prose grants no authority.
import { CONFIG, dependencyChanges, matchesAny, orderSigned, repoPath, validAgentName } from './lib.mjs';
import { DOCS_NOTE, docsCheck, docsDelta, docsFile, docsTask } from './docs-only.mjs';
import { parseFocused } from './focused.mjs';
import { mergeMessage } from './approve.mjs';

const SHA = /^[0-9a-f]{40}$/;
const REPOSITORY = 'Mymayankyadav/lemma-android';
const REPOSITORY_ID = 1479538925;
const WORKFLOW_ID = 455331072;
const FOCUSED = 'browser-device-focused';
const FULL = 'browser-device';
const AGENT = 'Agent: chat-912454#wnmf';
const MAIN_CI = ['.github/**', 'scripts/ci/**', 'ci/**'];

// Preserve the published actor of this one main sync. Every other sync and every
// repair still requires the direct Agent. The merge itself must pass mainSync.
const PUBLISHED_SYNC = '5e2eb93030f285ee3ff9ef9dc53cabfbef82fe1c';
function publishedSync(detail, message) {
  return detail.commit?.tree?.sha === '10ec690cedfc3a559ce9c9bc82b64c64ebaa749c' &&
    detail.parents?.[0]?.sha === '32fb9c0479b67b4cd5eb309ccb14a2ba12e47f53' &&
    detail.parents?.[1]?.sha === 'c34c0b64aa1b592489202dab4fa3ecdea022fdc1' &&
    message === [
      'Merge approved Android CI updates from main into integration/lemma-android',
      '',
      'Brings in the rules changes already on main since 17 December: CI scripts, workflows, and the unit test that expects the approved browser biometric permission. No product file changes.',
      '',
      'Agent: claude-C-android-sync-1',
    ].join('\n');
}
function signed(detail) {
  const message = String(detail?.commit?.message || '').trimEnd();
  if (detail?.sha === PUBLISHED_SYNC) return publishedSync(detail, message);
  return message.split(/\r?\n/).at(-1) === AGENT && message.match(/^Agent:/gim)?.length === 1 &&
    !/^Co-Authored-By:.*\b(?:GPT|ChatGPT|Claude|Gemini|Astra|Terra|Luna)\b/im.test(message);
}
const entryKey = e => e ? e.mode + ' ' + e.type + ' ' + e.sha : '';
export async function treeEntries(sha, read, cache) {
  if (!SHA.test(sha || '')) throw new Error('Missing tree identity.');
  if (!cache.has(sha)) {
    const tree = await read('GET', repoPath('/git/trees/' + sha + '?recursive=1'));
    if (tree?.sha !== sha || tree.truncated !== false || !Array.isArray(tree.tree)) throw new Error('Incomplete tree.');
    const files = new Map();
    for (const e of tree.tree) {
      if (e.type === 'tree') continue;
      if (!['blob', 'commit'].includes(e.type) || !SHA.test(e.sha || '') || typeof e.path !== 'string' ||
          !e.path || e.path.startsWith('/') || e.path.split('/').some(p => !p || p === '.' || p === '..') ||
          files.has(e.path) || !/^(100644|100755|120000|160000)$/.test(e.mode || '')) throw new Error('Invalid tree entry.');
      files.set(e.path, e);
    }
    cache.set(sha, files);
  }
  return cache.get(sha);
}

function explicitScopes(board, componentIds) {
  const scopes = [];
  for (const id of componentIds) {
    const task = board[id];
    if (task?.repo !== CONFIG.repo || !Array.isArray(task.scope) || !task.scope.length ||
        task.scope.some(p => typeof p !== 'string' || !p)) return null;
    // scope_open never grants a wildcard; A41 has eight explicit allowed paths.
    scopes.push(...task.scope);
  }
  return scopes;
}
function specialRepairPath(path) {
  return /(^|\/)(?:kit\.sha|AndroidManifest\.xml|package(?:-lock)?\.json|gradle\.properties|gradle-wrapper\.properties|libs\.versions\.toml|verification-metadata\.xml)$/.test(path) ||
    /(?:^|\/)[^/]+\.gradle(?:\.kts)?$/.test(path);
}
async function repairScope(detail, previousTree, board, componentIds, read, cache) {
  const files = detail.files, scopes = explicitScopes(board, componentIds);
  if (!scopes || !Array.isArray(files) || !files.length || files.length >= 300 ||
      new Set(files.map(f => f.filename)).size !== files.length || dependencyChanges(files).length) return false;
  if (!files.every(f => typeof f.filename === 'string' && SHA.test(f.sha || '') &&
      ['added', 'modified', 'removed'].includes(f.status) && !f.previous_filename &&
      !matchesAny(f.filename, CONFIG.protected) && !specialRepairPath(f.filename) &&
      matchesAny(f.filename, scopes))) return false;
  const before = await treeEntries(previousTree, read, cache);
  const after = await treeEntries(detail.commit.tree.sha, read, cache);
  const changed = [...new Set([...before.keys(), ...after.keys()])].filter(p => entryKey(before.get(p)) !== entryKey(after.get(p)));
  if (changed.length !== files.length || changed.some(p => !files.some(f => f.filename === p))) return false;
  return files.every(f => {
    const old = before.get(f.filename), now = after.get(f.filename);
    const status = !old ? 'added' : !now ? 'removed' : 'modified';
    const regular = e => !e || e.type === 'blob' && /^(100644|100755)$/.test(e.mode);
    return f.status === status && f.sha === (now || old)?.sha && regular(old) && regular(now);
  });
}

async function completedRun(status, read) {
  if (!status || !['failure', 'success'].includes(status.state)) return null;
  const match = /^https:\/\/github\.com\/Mymayankyadav\/lemma-android\/actions\/runs\/(\d+)$/.exec(status.target_url || '');
  if (!match) return null;
  const run = await read('GET', repoPath('/actions/runs/' + match[1]));
  if (String(run?.id) !== match[1] || run.repository?.id !== REPOSITORY_ID ||
      run.repository?.full_name !== REPOSITORY || run.workflow_id !== WORKFLOW_ID ||
      run.path !== '.github/workflows/browser-device.yml' || run.event !== 'workflow_dispatch' ||
      run.head_branch !== 'main' || run.status !== 'completed' ||
      (status.state === 'success' ? run.conclusion !== 'success' : !['failure', 'timed_out'].includes(run.conclusion))) return null;
  return run;
}
async function completedCycle(heads, read) {
  let relevant;
  // Once a newer sync has any relevant activity it owns the cycle, even if pending.
  for (const head of [...heads].reverse()) {
    const data = await read('GET', repoPath('/commits/' + head + '/status'));
    if (data?.sha !== head || !Array.isArray(data.statuses)) return false;
    const found = data.statuses.filter(s => [FOCUSED, FULL].includes(s.context));
    if (!found.length) continue;
    if (found.some(s => !Number.isSafeInteger(Number(s.id)) || Number(s.id) <= 0) ||
        new Set(found.map(s => Number(s.id))).size !== found.length) return false;
    relevant = found.sort((a, b) => Number(b.id) - Number(a.id));
    break;
  }
  const latest = relevant?.[0];
  if (!latest || !['failure', 'success'].includes(latest.state)) return false;
  if (latest.context === FOCUSED) {
    return latest.state === 'failure' && /^run [1-3] of 3 failed:/.test(latest.description || '') &&
      !!await completedRun(latest, read);
  }
  const focused = relevant.find(s => s.context === FOCUSED);
  if (!focused || focused.state !== 'success' || focused.description !== '3 of 3 passed' ||
      Number(focused.id) >= Number(latest.id) ||
      latest.state === 'success' && latest.description !== 'every step and runner passed') return false;
  const focusedRun = await completedRun(focused, read);
  const fullRun = await completedRun(latest, read);
  return !!focusedRun && !!fullRun && String(focusedRun.id) !== String(fullRun.id);
}

// The sole non-CI path in the approved main delta through #116 is its
// one-line biometric assertion. Pin both full blobs, the original mode and
// the reviewed main merge. This cannot admit a change to any other test.
const A23 = 'android/app/src/test/java/io/github/mymayankyadav/lemma/A23EntryResourcesTest.java';
const REPAIR_116 = '70cc08a4942abd5f552d189041a49ece4b61d381';
async function approvedA23(main, base, before, incoming, read) {
  if (entryKey(base) !== '100644 blob 56e7c14dea2c6ee99e0674aebd0c1f5b50cf4d3d' ||
      entryKey(before) !== entryKey(base) ||
      entryKey(incoming) !== '100644 blob 79e7aa248c29111f0074c09388d0694ad4c7b571') return false;
  if (main === REPAIR_116) return true;
  const proof = await read('GET',repoPath('/compare/' + REPAIR_116 + '...' + main));
  return proof?.base_commit?.sha === REPAIR_116 && proof.merge_base_commit?.sha === REPAIR_116 &&
    proof.behind_by === 0 && proof.status === 'ahead' && proof.ahead_by > 0;
}

// A CI-only main sync can carry the gate itself between original squashes.
// It cannot admit an ordinary repair or supply evidence of a completed cycle.
export async function prefixSync(entry, previous, previousTree, read) {
  if (!SHA.test(previousTree || '') || entry.parents?.length !== 2 ||
      entry.parents[0]?.sha !== previous || !SHA.test(entry.parents[1]?.sha || '')) return null;
  const detail = await read('GET',repoPath('/commits/' + entry.sha));
  if (detail?.sha !== entry.sha || !SHA.test(detail.commit?.tree?.sha || '') ||
      detail.parents?.length !== 2 || !signed(detail) ||
      !detail.parents.every((p,i) => p.sha === entry.parents[i].sha)) return null;
  return await mainSync(detail,previous,previousTree,read,new Map()) ? detail.commit.tree.sha : null;
}

async function mainSync(detail, previous, previousTree, read, cache) {
  const main = detail.parents[1]?.sha;
  if (!SHA.test(main || '') || main === previous) return false;
  const ref = await read('GET', repoPath('/git/ref/heads/main'));
  if (ref?.ref !== 'refs/heads/main' || !SHA.test(ref.object?.sha || '')) return false;
  if (ref.object.sha !== main) {
    const ancestry = await read('GET', repoPath('/compare/' + main + '...' + ref.object.sha));
    if (ancestry?.base_commit?.sha !== main || ancestry.merge_base_commit?.sha !== main ||
        ancestry.behind_by !== 0 || !['ahead', 'identical'].includes(ancestry.status)) return false;
  }
  const comparison = await read('GET', repoPath('/compare/' + previous + '...' + main));
  if (comparison?.base_commit?.sha !== previous || !SHA.test(comparison.merge_base_commit?.commit?.tree?.sha || '')) return false;
  const mainCommit = await read('GET', repoPath('/git/commits/' + main));
  if (mainCommit?.sha !== main) return false;
  const before = await treeEntries(previousTree, read, cache);
  const base = await treeEntries(comparison.merge_base_commit.commit.tree.sha, read, cache);
  const incoming = await treeEntries(mainCommit.tree?.sha, read, cache);
  const actual = await treeEntries(detail.commit.tree.sha, read, cache);
  const expected = new Map(before);
  let changed = 0;
  for (const path of new Set([...base.keys(), ...incoming.keys()])) {
    if (entryKey(base.get(path)) === entryKey(incoming.get(path))) continue;
    if (!matchesAny(path, MAIN_CI) && (path !== A23 ||
        !await approvedA23(main,base.get(path),before.get(path),incoming.get(path),read))) return false;
    if (entryKey(before.get(path)) !== entryKey(base.get(path)) &&
        entryKey(before.get(path)) !== entryKey(incoming.get(path))) return false;
    if (entryKey(before.get(path)) !== entryKey(incoming.get(path))) changed++;
    if (incoming.has(path)) expected.set(path, incoming.get(path));
    else expected.delete(path);
  }
  return changed > 0 && expected.size === actual.size &&
    [...expected].every(([path, e]) => entryKey(e) === entryKey(actual.get(path)));
}

// The real merge bot uses the owner's account. Its message, the merged PR,
// the reviewed head and the actual one-parent tree delta must all agree.
function botMessage(message, id, pr, docsOnly) {
  const body = String(message || '').replace(/\r\n/g, '\n').trimEnd();
  const approved = body.split('\n')[4]?.match(/^Approved by: (.+)$/)?.[1];
  const approvals = [];
  if (docsOnly && approved !== DOCS_NOTE) return false;
  if (!docsOnly && approved && approved !== 'no review (integration branch: gate and three focused runs passed)') {
    for (const row of approved.split(', ')) {
      const m = /^(\S+) \(order ([A-Za-z0-9][A-Za-z0-9.-]*)\)$/.exec(row);
      if (!m || !validAgentName(m[1]) || !orderSigned(m[1], m[2]) || approvals.some(a => a.order === m[2])) return false;
      approvals.push({ agent: m[1], order: m[2] });
    }
  }
  return body === `${pr.title} (#${pr.number})\n\n${mergeMessage({ task: id, approvals, docsOnly }, pr.body)}`;
}

async function taskSquash(detail, previousTree, { id, pr, files, raw }, read, cache, board) {
  const docsOnly = docsTask(pr,board,true) === id && docsFile(id,pr,raw) && files === raw;
  if ((!docsOnly && !parseFocused(pr.body)?.tests) || detail.parents.length !== 1 || detail.commit.tree.sha === previousTree ||
      detail.commit.verification?.verified !== true || detail.commit.committer?.name !== 'GitHub' ||
      !botMessage(detail.commit.message, id, pr, docsOnly)) return false;
  if (docsOnly) {
    const data = await read('GET',repoPath('/commits/' + pr.head.sha + '/check-runs?filter=all&per_page=100'));
    if (!Array.isArray(data?.check_runs) || data.total_count !== data.check_runs.length) return false;
    if (!CONFIG.requiredChecks.every(name =>
      docsCheck(data.check_runs,name,pr.head.sha,Date.parse(pr.merged_at)))) return false;
  } else {
    const status = await read('GET', repoPath('/commits/' + pr.head.sha + '/status'));
    const focused = status?.statuses?.filter(s => s.context === FOCUSED);
    if (status?.sha !== pr.head.sha || focused?.length !== 1 || focused[0].state !== 'success' ||
        !(Date.parse(focused[0].created_at) <= Date.parse(pr.merged_at)) ||
        focused[0].description !== '3 of 3 passed' || !await completedRun(focused[0], read)) return false;
  }
  const reviewed = await read('GET', repoPath('/git/commits/' + pr.head.sha));
  if (reviewed?.sha !== pr.head.sha) return false;
  const head = await treeEntries(reviewed.tree?.sha, read, cache);
  const before = await treeEntries(previousTree, read, cache);
  const after = await treeEntries(detail.commit.tree.sha, read, cache);
  if (docsOnly) return docsDelta(files[0],before,after,head);
  const changed = new Set([...before.keys(), ...after.keys()]);
  for (const path of changed) if (entryKey(before.get(path)) === entryKey(after.get(path))) changed.delete(path);
  const regular = e => !e || e.type === 'blob' && /^(100644|100755)$/.test(e.mode);
  for (const f of files) {
    const path = f.filename, old = before.get(path), now = after.get(path);
    if (!changed.delete(path) || !regular(old) || !regular(now) ||
        entryKey(now) !== entryKey(head.get(path)) || f.sha !== (now || old)?.sha) return false;
    if (f.status === 'renamed') {
      const from = f.previous_filename;
      if (old || !now || !changed.delete(from) || !regular(before.get(from)) ||
          !before.has(from) || head.has(from) || after.has(from)) return false;
    } else if (f.previous_filename || f.status !== (!old ? 'added' : !now ? 'removed' : 'modified')) return false;
  }
  return !changed.size;
}

/** Only call after the five original component tasks have passed the existing gate. */
export async function checkRepairSequence({ commits, board, componentIds, anchor, anchorTree, read, laterTasks = new Map() }) {
  const repairs = [], syncs = [], cache = new Map(), admitted = [...componentIds];
  let previous = anchor, previousTree = anchorTree, cycleHeads = [anchor];
  for (const { sha } of commits) {
    const detail = await read('GET', repoPath('/commits/' + sha));
    const task = laterTasks.get(sha);
    if (!SHA.test(sha || '') || detail?.sha !== sha || !SHA.test(detail.commit?.tree?.sha || '') ||
        (!task && !signed(detail)) || ![1, 2].includes(detail.parents?.length) || detail.parents[0]?.sha !== previous) {
      return { issue: 'Invalid repair identity, ordered parents, tree or Agent trailer at ' + sha + '.' };
    }
    if (task) {
      try {
        if (admitted.includes(task.id) || !await taskSquash(detail, previousTree, task, read, cache, board)) {
          return { issue: 'Invalid merged task, focused check or reviewed tree at ' + sha + '.' };
        }
      } catch (e) { return { issue: 'Incomplete merged task evidence at ' + sha + ': ' + e.message }; }
      // A later task authorizes only subsequent repairs, and its own focused
      // result cannot replace a completed integration cycle on its squash.
      admitted.push(task.id);
      cycleHeads = [sha];
    } else if (detail.parents.length === 2) {
      try {
        if (!await mainSync(detail, previous, previousTree, read, cache)) return { issue: 'Invalid approved-main sync at ' + sha + '.' };
      } catch (e) { return { issue: 'Incomplete approved-main sync at ' + sha + ': ' + e.message }; }
      syncs.push(sha);
      cycleHeads.push(sha);
    } else {
      try {
        if (!await repairScope(detail, previousTree, board, admitted, read, cache)) return { issue: 'Repair files are incomplete, protected, dependencies, pins or outside explicit component Scope at ' + sha + '.' };
        if (!await completedCycle(cycleHeads, read)) return { issue: 'No completed CI cycle on preceding repair or main-sync heads ' + cycleHeads.join(', ') + '.' };
      } catch (e) { return { issue: 'Incomplete repair evidence at ' + sha + ': ' + e.message }; }
      repairs.push(sha);
      cycleHeads = [sha];
    }
    previous = sha;
    previousTree = detail.commit.tree.sha;
  }
  return { repairs, syncs };
}
