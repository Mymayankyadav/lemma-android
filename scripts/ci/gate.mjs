// Required check `gate` (gate.yml, lemma-control gate/SPEC.md). Runs from the BASE branch on pull_request_target and
// reads the PR only through the API, so a PR can never change the code that judges it. On failure it writes one PR
// comment (edited in place) naming each failing rule and how to comply.
import { readFileSync } from 'node:fs';
import {
  CONFIG, CONTROL_REPO, OWNER, api, paginate, repoPath, appendSummary, matchesAny, validAgentName, NAME_FORMATS,
  parseLine1, signalsFor, loadBoard, boardTaskFor, scopeFindings, dependencyChanges, renderFeedback, upsertFeedback,
} from './lib.mjs';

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
  const sc = scopeFindings(task, found.id, paths);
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

// Task PRs are squash-merged by approve.mjs. Match only commits in this PR,
// excluding previous integrations and closed PRs that were never merged.
export async function integrationGate(pr, ctx, list = paginate) {
  const failures = [], warnings = [], tasks = [];
  const commits = await list(repoPath(`/pulls/${pr.number}/commits`));
  if (!commits.length || commits.length !== pr.commits || commits.at(-1).sha !== pr.head.sha) {
    failures.push(fail('INTEGRATION-HISTORY', 'Empty, incomplete or changed integration history.', 'verify the PR head and commit list.'));
    return { failures, warnings, tasks };
  }
  const closed = await list(repoPath('/pulls?state=closed&base=' + encodeURIComponent(pr.head.ref)));
  const merged = new Map(closed.filter(p => p.merged_at && p.base.ref === pr.head.ref)
    .map(p => [p.merge_commit_sha, p]));
  for (const { sha } of commits) {
    const p = merged.get(sha);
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
      const result = evaluateGate({ ...ctx, board, number: p.number, title: p.title,
        body: p.body, author: p.user?.login, files: await list(repoPath(`/pulls/${p.number}/files`)) });
      for (const f of result.failures) failures.push({ ...f, msg: `#${p.number}: ${f.msg}` });
      warnings.push(...result.warnings.map(w => `#${p.number}: ${w}`));
    }
    const comments = await list(repoPath(`/issues/${p.number}/comments`));
    if (!signalsFor(comments, p.head.sha).ready) {
      failures.push(fail('INTEGRATION-READY', `#${p.number} lacks Ready for ${p.head.sha}.`, 'provide the signed Ready comment on that task PR.'));
    }
  }
  return { failures, warnings, tasks };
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
    openPrs: (await paginate(repoPath('/pulls?state=open'))).map((p) => ({ number: p.number, title: p.title, body: p.body || '' })),
  };
  const res = board && isIntegrationPR(pr) ? await integrationGate(pr, ctx) : evaluateGate(ctx);
  const ok = res.failures.length === 0;
  const lines = [`## gate: ${ok ? 'passed' : 'FAILED'}`, '', `PR #${number} "${pr.title}" (task: ${res.task ?? '-'})`, ''];
  for (const task of res.tasks || []) { lines.push(`- ${task}`); console.log(`Integration task ${task}`); }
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
