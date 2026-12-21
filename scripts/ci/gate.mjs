// Required check `gate` (gate.yml, lemma-control gate/SPEC.md). Runs from the BASE branch on pull_request_target and
// reads the PR only through the API, so a PR can never change the code that judges it. On failure it writes one PR
// comment (edited in place) naming each failing rule and how to comply.
import { docsTask } from './docs-only.mjs';
import { experiment, experimentContext } from './a37-experiments.mjs';
import { readFileSync } from 'node:fs';
import {
  CONFIG, CONTROL_REPO, OWNER, api, paginate, repoPath, appendSummary, matchesAny, validAgentName, NAME_FORMATS,
  parseLine1, signalsFor, loadBoard, boardTaskFor, scopeFindings, dependencyChanges, renderFeedback, upsertFeedback,
} from './lib.mjs';
import { checkRepairSequence, prefixSync } from './integration-repairs.mjs';
import { parseFocused } from './focused.mjs';
import { history } from './parallel-focused.mjs';
import { effectiveFiles } from './stack-count.mjs';

const fail = (rule, what, how) => ({ rule, msg: `[${rule}] ${what} To comply: ${how}` });

/**
 * Pure. ctx = { number, title, body, author (login), files: [{filename, status, patch, previous_filename}],
 *   board (tasks) | null, boardError, openPrs: [{number, title, body}] }. Returns { failures, warnings, task }.
 */
export function evaluateGate(ctx, cfg = CONFIG) {
  const failures = [];
  const warnings = [];
  const title = String(ctx.title || '').trim();
  const paths = (ctx.files || []).map((f) => f.filename);
  const touched = (ctx.files || []).flatMap((f) => [f.filename, f.previous_filename].filter(Boolean));

  // rules: PRs are Control's (rule 5): only the Owner's account opens them, and they skip the task rules
  if (/^rules:\s*\S/.test(title)) {
    if (ctx.author !== OWNER) failures.push(fail('RULES-AUTHOR', `A rules: PR must be opened by ${OWNER}; this one is by ${ctx.author}.`, 'retitle it with your task ID, or leave rules changes to Control.'));
    return { failures, warnings, task: null };
  }

  if (!ctx.board) {
    failures.push(fail('TASK-BOARD', `The task board could not be read (${ctx.boardError || 'no board'}).`, `nothing to change in the PR: push again or re-run gate later. If it persists, tell Control (${CONTROL_REPO}).`));
    return { failures, warnings, task: null };
  }
  const found = boardTaskFor(ctx.number, title, ctx.board, cfg.repo);
  const line1 = parseLine1(ctx.body);
  // rules 1-2: title `<ID> <title>`, line 1 `Task: <ID> · Agent: <name>`, a known open task of this repo
  if (!found) {
    const first = /^(\S+)/.exec(title)?.[1] ?? '';
    failures.push(fail('TASK-ID', `The title must start with a task ID of ${cfg.repo} on the board; "${first}" is not one.`,
      `title the PR "<ID> <spec title>" exactly as your prompt or order says (tasks: ${CONTROL_REPO} board/tasks.yaml).`));
    return { failures, warnings, task: null };
  }
  const task = ctx.board[found.id];
  if (task.done) failures.push(fail('TASK-DONE', `${found.id} is already done on the board.`, 'do not reopen finished work; tell Control if it is not really done.'));
  if (task.lane === 'control') failures.push(fail('TASK-CONTROL', `${found.id} is a Control-lane task.`, 'Control does it with the Owner as a rules: PR; take another prompt.'));
  if (found.via === 'title' && (!line1 || line1.legacy || line1.task !== found.id)) {
    failures.push(fail('BODY-LINE-1', `Line 1 of the PR body must be exactly "Task: ${found.id} · Agent: <your name>".`, `make the very first line "Task: ${found.id} · Agent: <your name>".`));
  }
  if (line1 && !validAgentName(line1.agent)) failures.push(fail('AGENT-NAME', `The Agent name "${line1.agent}" is not valid.`, `sign with ${NAME_FORMATS}.`));

  // rule 3: one open PR per task
  const dup = (ctx.openPrs || []).filter((p) => p.number !== ctx.number && boardTaskFor(p.number, p.title, ctx.board, cfg.repo)?.id === found.id);
  if (dup.length) failures.push(fail('ONE-PR-PER-TASK', `Task ${found.id} already has open PR(s): ${dup.map((p) => '#' + p.number).join(', ')}.`,
    'do not open a second PR for a task: close this one and continue the existing PR only if your prompt or order names it; otherwise take the next prompt.'));

  // rule 5: protected paths
  const hit = [...new Set(touched.filter((p) => matchesAny(p, cfg.protected)))];
  if (hit.length) failures.push(fail('PROTECTED-PATH', `This PR changes protected path(s): ${hit.join(', ')}.`,
    `remove those changes; only a rules: PR by ${OWNER} may change ${cfg.protected.join(', ')}. Put what you need in a "Notes for Control:" line in the PR body.`));

  // rule 4: Scope from the spec
  const sc = scopeFindings(task, found.id, ctx.effective?.map(f => f.filename) ?? paths);
  if (sc.outside.length && sc.hint) {
    warnings.push(`Outside ${found.id}'s Scope as parsed (its Scope line also says: ${task.scope_unreadable.join('; ')}): ${sc.outside.join(', ')}. Reviewer: check these belong to the task.`);
  } else if (sc.outside.length) {
    failures.push(fail('TASK-SCOPE', `This PR changes path(s) outside ${found.id}'s Scope (${(task.scope || []).join(', ') || 'none'}): ${sc.outside.join(', ')}.`,
      'remove those changes; if the task truly needs them, add one line "Notes for Control: <path> because <reason>" to the PR body and leave them out until Control widens the spec.'));
  }

  // rule 6: dependencies only when the spec names them under `Dependencies:`
  const deps = dependencyChanges(ctx.files, cfg);
  if (deps.length && !(task.dependencies || []).length) {
    failures.push(fail('DEPENDENCIES', `This PR changes dependencies in ${deps.join(', ')}, but ${found.id}'s spec lists none under "Dependencies:".`,
      'remove the dependency change; if the task needs it, write "Notes for Control: dependency <name> because <reason>" in the PR body.'));
  } else if (deps.length) {
    warnings.push(`Dependency change in ${deps.join(', ')}. The spec allows: ${task.dependencies.join(', ')}. Reviewer: check nothing else was added.`);
  }
  return { failures, warnings, task: found.id };
}

export function isIntegrationPR(pr) {
  return pr.base.ref === 'main' && pr.head.ref === 'integration/' + CONFIG.repo &&
    !!pr.base.repo?.id && pr.head.repo?.id === pr.base.repo.id;
}

// The first five squashes remain fixed. Subsequent tasks must be independently proven.
// Resolve A38's number from its actual merged PR and board entry.
const COMPONENTS = [
  ['A35', 68, 'task/A35-mini-browser'],
  ['A37', 82, 'task/A37-private-default-r'],
  ['A36', 81, 'task/A36-drive-r'],
  ['A41', 92, 'claude/project-thread-d78gi6'],
  ['A38', null, 'task/A38-drive-tasks'],
];
const ANDROID_BASE = '93424fb588f4892586b9e72662dbe7011165149a';
const ANDROID_BRANCH = 'integration/lemma-android';
const SHA = /^[0-9a-f]{40}$/;
const androidRepo = repo => repo?.id === 1479538925 && repo.full_name === 'Mymayankyadav/lemma-android';

function repairPR(p, board) {
  return Number.isSafeInteger(p?.number) && p.number > 0 && p.state === 'open' &&
    p.user?.login === OWNER && p.user.id === 69465219 && p.title === 'Integration: lemma-android' &&
    p.base?.ref === 'main' && p.head?.ref === ANDROID_BRANCH && SHA.test(p.head.sha || '') &&
    androidRepo(p.base.repo) && androidRepo(p.head.repo) && !boardTaskFor(p.number, p.title, board, CONFIG.repo);
}

function componentPR(p, board, [id, number, branch], squash) {
  return Number.isSafeInteger(p?.number) && p.number > 0 && (number === null || p.number === number) &&
    p.state === 'closed' && !!p.merged_at && p.merge_commit_sha === squash &&
    p.base?.ref === ANDROID_BRANCH && p.head?.ref === branch && SHA.test(p.head.sha || '') &&
    androidRepo(p.base.repo) && androidRepo(p.head.repo) &&
    !/^rules:/.test(String(p.title).trim()) && boardTaskFor(p.number, p.title, board, CONFIG.repo)?.id === id;
}

// A later task has no hard-coded PR number or branch. Authenticate both the
// closed-list entry and the full merged PR; the board number cannot mask a
// different title, task line, repository or previously admitted task.
function laterComponent(entry, board) {
  const id = boardTaskFor(entry.number, entry.title, board, CONFIG.repo)?.id;
  const line = parseLine1(entry.body);
  const selected = parseFocused(entry.body);
  const ref = entry.head?.ref;
  if (!id || boardTaskFor(null, entry.title, board, CONFIG.repo)?.id !== id || !line || line.legacy || line.task !== id ||
      !validAgentName(line.agent) || (selected ? selected.problem : docsTask(entry,board,true) !== id) ||
      (board[id].pr != null && Number(board[id].pr) !== entry.number) ||
      Object.entries(board).some(([key, t]) => key !== id && t?.repo === CONFIG.repo && Number(t.pr) === entry.number) ||
      !Number.isFinite(Date.parse(entry.merged_at)) || !/^task\/.+/.test(ref) ||
      entry.user?.login !== OWNER || entry.user.id !== 69465219) return null;
  return [id, entry.number, ref];
}

async function repairPrefix(pr, board, commits, landed, list, read) {
  if (!repairPR(pr, board)) return { issue: 'Unexpected integration PR identity or board mapping.' };
  const open = await list(repoPath('/pulls?state=open&base=main&head=' + encodeURIComponent(OWNER + ':' + ANDROID_BRANCH)));
  if (open.length !== 1 || !repairPR(open[0], board) || open[0].number !== pr.number || open[0].head.sha !== pr.head.sha) {
    return { issue: 'Expected one current integration PR at the recorded head.' };
  }
  let anchor = ANDROID_BASE, anchorTree, fixedCount = 0, end = 0;
  const syncs = [];
  const components = new Map(), ids = new Set(), numbers = new Set([pr.number]);
  const heads = new Set(commits.map(c => c.sha));
  for (const [i, { sha }] of commits.entries()) {
    const matches = landed.filter(p => p.merge_commit_sha === sha);
    const fixed = COMPONENTS[fixedCount];
    if (!matches.length) {
      if (!fixed) continue; // Repairs remain eligible only after all five squashes.
      let tree;
      try {
        if (fixedCount > 0) tree = await prefixSync(commits[i],anchor,anchorTree,read);
      } catch { return { issue: 'Missing data for initial approved-main sync at ' + sha + '.' }; }
      if (!tree) return { issue: 'Unexpected commit before ' + fixed[0] + ' at ' + sha + '.' };
      syncs.push(sha);
      anchor = sha;
      anchorTree = tree;
      end = i+1;
      continue;
    }
    const entry = matches[0];
    const expected = fixed ?? laterComponent(entry, board);
    if (matches.length !== 1 || !expected || !componentPR(entry, board, expected, sha) ||
        ids.has(expected[0]) || numbers.has(entry.number) || heads.has(entry.head.sha)) {
      return { issue: `Expected a unique merged ${expected?.[0] ?? 'board task'} PR at ${sha}.` };
    }
    const task = await read('GET', repoPath('/pulls/' + entry.number));
    if (!componentPR(task, board, expected, sha) || task.merged !== true || task.number !== entry.number ||
        task.head.sha !== entry.head.sha || task.merged_at !== entry.merged_at ||
        task.title !== entry.title || task.body !== entry.body ||
        (!fixed && (task.user?.login !== OWNER || task.user.id !== 69465219 ||
          task.merged_by?.login !== OWNER || task.merged_by.id !== 69465219 ||
          task.merged_by.type !== 'User' || task.head.ref !== entry.head.ref))) {
      return { issue: `The recorded task PR #${entry.number} could not be confirmed.` };
    }
    ids.add(expected[0]);
    numbers.add(task.number);
    heads.add(task.head.sha);
    components.set(sha, task);
    if (!fixed) continue; // Check the parent and tree in order, including intervening repairs.
    const detail = await read('GET', repoPath('/commits/' + sha));
    if (detail?.sha !== sha || !SHA.test(detail.commit?.tree?.sha || '') ||
        detail.parents?.length !== 1 || detail.parents[0]?.sha !== anchor) {
      return { issue: `Expected the next single-parent task squash at ${sha}.` };
    }
    anchor = sha;
    anchorTree = detail.commit.tree.sha;
    fixedCount++;
    end = i+1;
  }
  return { components, anchor, anchorTree, fixedCount, end, syncs };
}

// The exception cannot move a task ahead of the original five squashes.
// Reuse that same ordered history check on the live integration head.
export async function docsPrefixReady(base, board, read) {
  const get = path => read('GET',repoPath(path));
  const open = await get('/pulls?state=open&base=main&head=' + encodeURIComponent(OWNER + ':' + ANDROID_BRANCH));
  if (open?.length !== 1 || open[0].head?.sha !== base || !repairPR(open[0],board)) return false;
  const commits = await get('/pulls/' + open[0].number + '/commits?per_page=100');
  const closed = await get('/pulls?state=closed&base=' + encodeURIComponent(ANDROID_BRANCH) + '&sort=created&direction=asc&per_page=100');
  if (!Array.isArray(commits) || commits.at(-1)?.sha !== base ||
      commits.some(c => !SHA.test(c.sha || '')) || new Set(commits.map(c => c.sha)).size !== commits.length ||
      !Array.isArray(closed) || closed.length >= 100) return false;
  const landed = closed.filter(p => p.merged_at && p.base?.ref === ANDROID_BRANCH);
  const last = commits.findIndex(c => landed.some(p => componentPR(p,board,COMPONENTS.at(-1),c.sha)));
  if (last < COMPONENTS.length - 1) return false;
  const result = await repairPrefix(open[0],board,commits.slice(0,last+1),landed,async () => open,read);
  return !result.issue && result.fixedCount === COMPONENTS.length;
}

// Normal task-only PRs, including partial drafts, keep their existing checks.
// Verify CI-only syncs at their exact position. A repair still requires all five squashes.
export async function integrationGate(pr, ctx, list = paginate, read = api) {
  const failures = [], warnings = [], tasks = [];
  const commits = await list(repoPath(`/pulls/${pr.number}/commits`));
  if (!commits.length || commits.length !== pr.commits || commits.at(-1).sha !== pr.head.sha ||
      new Set(commits.map(c => c.sha)).size !== commits.length) {
    failures.push(fail('INTEGRATION-HISTORY', 'Empty, incomplete or changed integration history.', 'verify the PR head and commit list.'));
    return { failures, warnings, tasks };
  }
  const closed = await list(repoPath('/pulls?state=closed&base=' + encodeURIComponent(pr.head.ref)));
  const landed = closed.filter(p => p.merged_at && p.base.ref === pr.head.ref);
  const merged = new Map(landed.map(p => [p.merge_commit_sha, p]));
  const needsHistory = commits.length > COMPONENTS.length || commits.some(c => !merged.has(c.sha));
  const laterTasks = new Map();
  let prefix;
  // Keep ordinary draft prefixes cheap, but a later task cannot displace an
  // original component merely because the first five have not all landed.
  if (!needsHistory && androidRepo(pr.base.repo) && commits.some(({ sha }, i) =>
      landed.filter(p => p.merge_commit_sha === sha).length !== 1 ||
      !componentPR(merged.get(sha), ctx.board, COMPONENTS[i], sha))) {
    failures.push(fail('INTEGRATION-PR', 'Unexpected task in the initial Android sequence.',
      'keep A35, A37, A36, A41 and A38 in order before adding later tasks.'));
    return { failures, warnings, tasks };
  }
  if (needsHistory) {
    if (!androidRepo(pr.base.repo) || commits.some(c => !SHA.test(c.sha || ''))) {
      failures.push(fail('INTEGRATION-PR', 'Unexpected integration commit outside the five task squashes.',
        'verify the task history and the ordered parents of any approved main sync.'));
      return { failures, warnings, tasks };
    }
    prefix = await repairPrefix(pr, ctx.board, commits, landed, list, read);
    if (prefix.issue) {
      failures.push(fail('INTEGRATION-PR', prefix.issue, 'verify each task in order and each approved main sync.'));
      return { failures, warnings, tasks };
    }
  }
  for (const [index, { sha }] of commits.entries()) {
    if (prefix?.syncs.includes(sha)) continue;
    const later = index >= (prefix?.end ?? COMPONENTS.length);
    const p = (prefix?.components ?? merged).get(sha);
    if (later && !p) continue; // Never treat an unmatched suffix commit as a task.
    if (!p) {
      failures.push(fail('INTEGRATION-PR', `No merged task PR for ${sha}.`, 'use the task PR merge bot.'));
      continue;
    }
    const task = boardTaskFor(p.number, p.title, ctx.board, CONFIG.repo);
    tasks.push(`#${p.number} — ${task?.id ?? 'unknown task'} at ${p.head.sha}`);
    if (!task) {
      failures.push(fail('TASK-ID', `#${p.number} has no matching board task for ${CONFIG.repo}.`, 'check the task board and PR title.'));
    } else {
      // The foreman marks tasks done after their merge. Apply the original
      // task checks to each component, never a union of everyone's scope.
      const board = { ...ctx.board, [task.id]: { ...ctx.board[task.id], done: false } };
      const files = await list(repoPath(`/pulls/${p.number}/files`));
      // A renamed dependency manifest can disappear from a rename-only patch.
      // Check both names as removal and addition, including protected paths.
      const checked = later ? files.flatMap(f => f.previous_filename ?
        [{ filename: f.previous_filename, status: 'removed' }, { filename: f.filename, status: 'added' }] : [f]) : files;
      // Only an authenticated, already landed stack may have duplicate inherited
      // paths on GitHub's three-dot diff. Keep raw path and dependency checks.
      // Short, task-only drafts have no repairPrefix. Before narrowing any of
      // their raw paths, authenticate the full merged PR against the fixed list.
      const allowed = board[task.id].scope;
      const needReplay = index > 0 && androidRepo(pr.base.repo) && (prefix ||
        files.some(f => !matchesAny(f.filename, Array.isArray(allowed) ? allowed : [])));
      let effective = null;
      if (needReplay) {
        const rows = await history(p.head.sha,read);
        if (rows.some(s => s.context?.startsWith('stacked-focused/' + p.number + '/'))) {
          const detail = prefix ? p : await read('GET',repoPath('/pulls/' + p.number));
          const previous = (prefix?.components ?? merged).get(commits[index-1].sha);
          if (!prefix && (!componentPR(detail, ctx.board, COMPONENTS[index], sha) ||
              detail.merged !== true || detail.number !== p.number || detail.head.sha !== p.head.sha ||
              detail.merged_at !== p.merged_at || detail.title !== p.title || detail.body !== p.body)) {
            failures.push(fail('INTEGRATION-PR', `#${p.number} no longer matches its merged record.`,
              'verify the original merged task identity and head.'));
          } else if (previous) {
            effective = await effectiveFiles(detail,files,rows,read,previous);
          }
        }
      }
      const result = evaluateGate({ ...ctx, board, number: p.number, title: p.title,
        body: p.body, author: p.user?.login, files: checked, effective });
      // A repair or sync also needs explicit proof for every original path.
      // A41's scope_open flag cannot turn its eight listed paths into a wildcard.
      if (prefix || effective) {
        const paths = (effective ?? files).flatMap(f => f.previous_filename ? [f.previous_filename, f.filename] : [f.filename]);
        if (!files.length || ((later || p.changed_files != null) && files.length !== p.changed_files) ||
            new Set(files.map(f => f.filename)).size !== files.length ||
            !Array.isArray(allowed) || !allowed.length || allowed.some(g => typeof g !== 'string' || !g) ||
            paths.some(path => typeof path !== 'string' || !path || !matchesAny(path, allowed))) {
          failures.push(fail('TASK-SCOPE', `#${p.number} lacks a complete file list inside ${task.id}'s explicit Scope.`,
            'verify each original task file, including both paths of any rename.'));
        }
        if (later) laterTasks.set(sha, { id: task.id, pr: p, files:effective ?? files, raw:files });
      }
      for (const f of result.failures) failures.push({ ...f, msg: `#${p.number}: ${f.msg}` });
      warnings.push(...result.warnings.map(w => `#${p.number}: ${w}`));
    }
    const comments = await list(repoPath(`/issues/${p.number}/comments`));
    // A trusted coordinator can post Ready on behalf of a different builder.
    const eligible = later ? comments.filter(c => Date.parse(c.created_at) <= Date.parse(p.merged_at)) : comments;
    if (!signalsFor(eligible, p.head.sha).ready) {
      failures.push(fail('INTEGRATION-READY', `#${p.number} lacks Ready for ${p.head.sha}.`, 'provide the signed Ready comment on that task PR.'));
    }
  }
  if (prefix && !failures.length) {
    if (prefix.fixedCount !== COMPONENTS.length) {
      return { failures, warnings, tasks, repairs: [], syncs: prefix.syncs };
    }
    const verified = await checkRepairSequence({ commits: commits.slice(prefix.end), laterTasks, board: ctx.board,
      componentIds: COMPONENTS.map(([id]) => id), anchor: prefix.anchor, anchorTree: prefix.anchorTree, read });
    if (verified.issue) {
      failures.push(fail('INTEGRATION-REPAIR', verified.issue,
        'preserve the ordered history and verify the preceding CI cycle and repair scope.'));
    } else {
      return { failures, warnings, tasks, repairs: verified.repairs, syncs: [...prefix.syncs, ...verified.syncs] };
    }
  }
  return { failures, warnings, tasks };
}

// This path runs on the default branch for exp/*, including attempted
// retargets. A rules: title cannot bypass its source or identity checks.
// The rule id stays A37-EXPERIMENT for any task so existing comments and receipts still match.
export async function experimentGate(pr,ctx,read=api,list=paginate) {
  try {
    const {files,earlier,spec,openPrs}=await experimentContext(pr,ctx,read,list);
    const res=evaluateGate({...ctx,number:pr.number,title:pr.title,body:pr.body,author:pr.user.login,files,openPrs});
    if (res.task!==spec.task || res.warnings.length) throw Error('not an explicit task Scope');
    return {...res,earlier,spec};
  } catch {
    return {task:null,warnings:[],failures:[fail('A37-EXPERIMENT','Unverified experiment.',
      'Build exp/<TASK>-<n> on the task PR\'s current head with its exact Focused line, inside its Scope, with no Ready or retarget.')]};
  }
}
async function main() {
  const event = process.env.GITHUB_EVENT_PATH ? JSON.parse(readFileSync(process.env.GITHUB_EVENT_PATH, 'utf8')) : {};
  const number = Number(process.env.PR_NUMBER || event.pull_request?.number);
  if (!number) throw new Error('PR_NUMBER missing');
  const pr = await api('GET', repoPath(`/pulls/${number}`));
  let board = null;
  let boardError = null;
  try { board = await loadBoard(); } catch (e) { boardError = e.message; console.log(`::warning::${e.message}`); }
  const ctx = {
    number, title: pr.title, body: pr.body || '', author: pr.user?.login, board, boardError,
    files: await paginate(repoPath(`/pulls/${number}/files`)),
    openPrs: await paginate(repoPath('/pulls?state=open')),
  };
  const trial=experiment(pr.head.ref);
  if (trial && (event.pull_request?.head?.sha!==pr.head.sha || event.pull_request.head.ref!==pr.head.ref ||
      event.pull_request.base.ref!==pr.base.ref || event.pull_request.base.sha!==pr.base.sha ||
      event.repository?.default_branch!=='main')) throw Error('Experiment event is stale');
  let res = trial ? await experimentGate(pr,ctx) :
    board && isIntegrationPR(pr) ? await integrationGate(pr, ctx) : evaluateGate(ctx);
  if (!trial && board && pr.base.ref === ANDROID_BRANCH && !/^rules:/.test(pr.title.trim())) {
    const effective = await effectiveFiles(pr,ctx.files,await history(pr.head.sha));
    if (effective) res = evaluateGate({ ...ctx,effective });
  }
  const ok = res.failures.length === 0;
  const lines = [`## gate: ${ok ? 'passed' : 'FAILED'}`, '', `PR #${number} "${pr.title}" (task: ${res.task ?? '-'})`, ''];
  for (const task of res.tasks || []) { lines.push(`- ${task}`); console.log(`Integration task ${task}`); }
  for (const sha of res.repairs || []) lines.push(`- Verified repair after completed CI cycle ${sha}`);
  for (const sha of res.syncs || []) lines.push(`- Verified approved main CI sync ${sha}`);
  for (const f of res.failures) { lines.push(`- ❌ ${f.msg}`); console.log(`::error title=gate ${f.rule}::${f.msg}`); }
  for (const w of res.warnings) { lines.push(`- ⚠️ ${w}`); console.log(`::warning title=gate review hint::${w}`); }
  if (ok && !res.warnings.length) lines.push('- ✅ all gate rules satisfied');
  appendSummary(lines.join('\n'));
  try {
    const text = renderFeedback({ gate: 'gate', sha: pr.head.sha, ok, items: res.failures.map((f) => f.msg), note: res.warnings.length ? `Reviewer hints: ${res.warnings.join(' ')}` : 'Nothing to do.' });
    await upsertFeedback({ pr: number, gate: 'gate', text, createIfMissing: !ok });
  } catch (e) { console.log(`feedback not written: ${e.message}`); }
  if (!ok) process.exit(1);
}

if (import.meta.url === `file://${process.argv[1]}`) main().catch((e) => { console.error(e); process.exit(1); });
