// SPDX-License-Identifier: MPL-2.0
// An omitted test list is not proof. Only authenticated GitHub data can establish this exception.
import { CONFIG, boardTaskFor, matchesAny, parseLine1, repoPath, validAgentName } from './lib.mjs';

export const DOCS_NOTE = 'no review (integration branch: gate and pr-gate passed for task documentation only)';
const native = r => r?.id === 1479538925 && r.full_name === 'Mymayankyadav/lemma-android';
const sha = value => /^[0-9a-f]{40}$/.test(value || '');
export function docsCandidate(p) {
  const line = parseLine1(p.body);
  return Number.isSafeInteger(p.number) && p.number > 0 && p.base?.ref === 'integration/lemma-android' &&
    native(p.base.repo) && native(p.head?.repo) && sha(p.head.sha) && /^task\/[A-Za-z0-9._/-]+$/.test(p.head.ref) &&
    p.user?.login === CONFIG.owner && p.user.id === 69465219 && !!line && !line.legacy &&
    validAgentName(line.agent) && /^[A-Za-z0-9][A-Za-z0-9.-]*$/.test(line.task) &&
    p.title?.split(/\s+/)[0] === line.task && !/^\s*Focused\s+tests\s*:/im.test(p.body.replace(/\r/g, ''));
}

export function docsTask(p, board, historical = false) {
  if (!docsCandidate(p)) return null;
  const id = boardTaskFor(null, p.title, board)?.id, task = board?.[id];
  if (!task || parseLine1(p.body).task !== id || task.lane === 'control' || (!historical && task.done !== false) ||
      (task.pr != null && Number(task.pr) !== p.number) ||
      Object.entries(board).some(([k,t]) => k !== id && t?.repo === CONFIG.repo && Number(t.pr) === p.number) ||
      !Array.isArray(task.scope) || !matchesAny('docs/current/' + id + '.md', task.scope)) return null;
  return id;
}

export function docsFile(id, p, files) {
  const f = files?.[0];
  return !!id && p.changed_files === 1 && Array.isArray(files) && files.length === 1 &&
    f?.filename === 'docs/current/' + id + '.md' && !('previous_filename' in f) &&
    ['added','modified'].includes(f.status) && sha(f.sha);
}

// Compare the whole candidate merge with the actual base. No inherited-path discount,
// executable bit, symlink, rename, delete, missing file or other change is eligible.
export function docsDelta(file, base, merged, head) {
  const path = file.filename, prior = base.get(path), result = merged.get(path);
  const plain = e => e?.type === 'blob' && e.mode === '100644';
  const same = (a,b) => a && b && a.type === b.type && a.mode === b.mode && a.sha === b.sha;
  return plain(result) && result.sha === file.sha && same(result,head.get(path)) &&
    (prior ? plain(prior) && prior.sha !== result.sha && file.status === 'modified' : file.status === 'added') &&
    merged.size === base.size + (prior ? 0 : 1) &&
    [...base].every(([name,entry]) => name === path || same(entry,merged.get(name)));
}

// A replay uses the last result on that exact head before the actual squash.
export function docsCheck(runs, name, sha, before = Infinity) {
  const relevant = runs.filter(c => c.name === name);
  if (relevant.some(c => !Number.isFinite(Date.parse(c.started_at)))) return false;
  const [last, other] = relevant.filter(c => Date.parse(c.started_at) <= before)
    .sort((a,b) => Date.parse(b.started_at) - Date.parse(a.started_at));
  return !!last && last.started_at !== other?.started_at && last.app?.slug === 'github-actions' &&
    last.head_sha === sha && last.status === 'completed' && last.conclusion === 'success' &&
    Date.parse(last.started_at) <= Date.parse(last.completed_at) && Date.parse(last.completed_at) <= before;
}

export async function docsEvidence(pr, board, read) {
  const id = docsTask(pr,board);
  if (!id || pr.state !== 'open' || pr.draft !== false || pr.changed_files !== 1 ||
      !sha(pr.base.sha) || pr.mergeable !== true || !sha(pr.merge_commit_sha)) return null;
  const files = await read('GET',repoPath('/pulls/' + pr.number + '/files?per_page=2'));
  if (!docsFile(id,pr,files)) return null;
  const { docsPrefixReady } = await import('./gate.mjs');
  if (!await docsPrefixReady(pr.base.sha,board,read)) return null;
  const { treeEntries } = await import('./integration-repairs.mjs');
  const cache = new Map(), trees = [];
  for (const hash of [pr.base.sha,pr.head.sha,pr.merge_commit_sha]) {
    const obj = await read('GET',repoPath('/git/commits/' + hash));
    if (obj?.sha !== hash || !sha(obj.tree?.sha)) return null;
    if (hash === pr.merge_commit_sha && (obj.parents?.length !== 2 ||
        obj.parents[0].sha !== pr.base.sha || obj.parents[1].sha !== pr.head.sha)) return null;
    trees.push(await treeEntries(obj.tree.sha,read,cache));
  }
  return { pr, files, base: trees[0], merged: trees[2], head: trees[1], key: JSON.stringify([pr.number,pr.head.ref,pr.head.sha,pr.base.sha,pr.merge_commit_sha,
    pr.title,pr.body,files[0].sha,files[0].status]) };
}

export function verifiedDocs({ pr, repo, board, docs }) {
  const p = docs?.pr;
  return !!p && repo === 'Mymayankyadav/lemma-android' && pr.number === p.number &&
    pr.title === p.title && pr.body === p.body && pr.headRef === p.head.ref && pr.headSha === p.head.sha &&
    pr.headRepo === repo && pr.baseRef === p.base.ref && pr.baseSha === p.base.sha &&
    docsFile(docsTask(p,board),p,docs.files) && !!docs.base && !!docs.merged && !!docs.head &&
    docsDelta(docs.files[0],docs.base,docs.merged,docs.head);
}
