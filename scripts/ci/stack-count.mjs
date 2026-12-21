// SPDX-License-Identifier: MPL-2.0
// A stacked generation is deliberately disjoint from ordinary focused generations.
// Promotion requires the actual lower squash and the actual tree GitHub would land.
// This module reads Git objects only. No task code or submitted command is executed.
import { createHash } from 'node:crypto';
import { CONFIG, api, dependencyChanges, matchesAny, repoPath } from './lib.mjs';
const repo = 'Mymayankyadav/lemma-android';
const integration = 'integration/lemma-android';
const sha = x => /^[0-9a-f]{40}$/.test(x || '');
const owner = p => p.user?.login === 'Mymayankyadav' && p.user.id === 69465219;
const native = r => r?.id === 1479538925 && r.full_name === repo;
const trusted = s => s.creator?.login === 'github-actions[bot]';
const digest = x => createHash('sha256').update(JSON.stringify(x)).digest('hex');
const stamp = (p,id) => 'stacked-focused/' + p + '/' + id;
const key = (selection, n, ref, lower) => digest(['stack-v1',selection,n,ref,lower]);
const branch = (ref,n) => /^task\/[A-Za-z0-9._/-]+$/.test(ref || '') ||
  ref === 'claude/project-thread-d78gi6' && n === 92;
const same = (x,y) => sha(x) && x === y;
const check = (ok, why) => { if (!ok) throw new Error('Stack proof: ' + why); };

export function stackSelection(pr, selected, lower) {
  check(selected && selected.sha === pr.head.sha && selected.pr === pr.number &&
    native(pr.base.repo) && native(pr.head.repo) && branch(pr.head.ref,pr.number) && native(lower?.head?.repo) && native(lower?.base?.repo) &&
    lower.state === 'open' && lower.number !== pr.number && Number.isSafeInteger(lower.number) &&
    lower.number > 0 && branch(lower.head.ref, lower.number) && lower.head.ref === pr.base.ref &&
    same(lower.head.sha,pr.base.sha) && pr.head.sha !== lower.head.sha, 'missing or changed lower PR');
  const { number:n, head:{ref,sha:lowerSha} } = lower;
  return { ...selected, key:key(selected.key,n,ref,lowerSha), stack:[n,lowerSha,selected.key].join(' ') };
}

export function stackMark(batch, target_url) {
  return { context: stamp(batch.pr,batch.id), description:batch.stack, state:'success', target_url };
}

// Resolve the bot's status *at the tested head*. One invalid or ambiguous stamp cannot authorize reuse.
// The raw focused line is already in the key. Scope replay may read an earlier generation after a line edit,
// but a landing can reuse only the newest generation with the exact current line.
function source(pr, rows, selected) {
  const bot = rows.filter(trusted);
  const attempts = bot.filter(s => s.context === 'browser-device-focused' &&
    s.description?.startsWith('parallel ' + pr.number + ' '));
  for (const r of selected ? attempts.slice(0,1) : attempts) {
    const m = /^parallel ([1-9]\d{0,6}) ([1-9]\d{0,16}) ([0-9a-f]{64})$/.exec(r.description);
    if (!m || Number(m[1]) !== pr.number || r.state !== 'pending' ||
        r.target_url !== 'https://github.com/' + repo + '/actions/runs/' + m[2]) return null;
    const found = bot.filter(s => s.context === stamp(pr.number,m[2]));
    if (!found.length) continue;
    const s = found[0], parts = /^([1-9]\d{0,6}) ([0-9a-f]{40}) ([0-9a-f]{64})$/.exec(s.description);
    if (!parts || found.length !== 1 || s.state !== 'success' || s.target_url !== r.target_url ||
        !(s.id < r.id) || Number(parts[1]) === pr.number || (selected && parts[3] !== selected.key)) return null;
    return { n:Number(parts[1]), lower:parts[2], literal:parts[3], key:m[3] };
  }
  return null;
}

async function commit(id, read) {
  check(sha(id),'missing commit');
  const c = await read('GET',repoPath('/git/commits/' + id));
  check(same(c?.sha,id) && sha(c.tree?.sha) && Array.isArray(c.parents),'commit mismatch');
  return c;
}

async function promotion(pr, rows, selected, read) {
  if (pr.base?.ref !== integration || !owner(pr) || !native(pr.base.repo) || !native(pr.head.repo) ||
      !sha(pr.head.sha) || !branch(pr.head.ref,pr.number)) return null;
  const src = source(pr,rows,selected);
  if (!src) return null;
  const lower = await read('GET',repoPath('/pulls/' + src.n));
  if (!(lower?.number === src.n && owner(lower) && lower.state === 'closed' && lower.merged === true &&
      lower.base?.ref === integration && native(lower.base.repo) && native(lower.head?.repo) &&
      branch(lower.head.ref,lower.number) && same(lower.head.sha,src.lower) && sha(lower.merge_commit_sha) &&
      src.key === key(src.literal,lower.number,lower.head.ref,src.lower))) return null;
  const landed = pr.state === 'closed' && pr.merged === true;
  if (!landed && (pr.state !== 'open' || pr.mergeable !== true || !same(pr.base.sha,lower.merge_commit_sha))) return null;
  if (!sha(pr.merge_commit_sha)) return null;
  const [merge, head, before, original] = await Promise.all(
    [pr.merge_commit_sha,pr.head.sha,lower.merge_commit_sha,src.lower].map(h => commit(h,read)));
  // The historical check sees the actual one-parent squash. An open PR must have
  // a clean, two-parent GitHub test merge with current base first, tested head second.
  if (merge.parents.length !== (landed ? 1 : 2) || !same(merge.parents[0]?.sha,before.sha) ||
      (!landed && !same(merge.parents[1]?.sha,head.sha)) || before.parents.length !== 1 ||
      !same(merge.tree.sha,head.tree.sha) || !same(before.tree.sha,original.tree.sha) ||
      same(head.tree.sha,before.tree.sha)) return null;
  const comparison = await read('GET',repoPath('/compare/' + original.sha + '...' + head.sha + '?per_page=1'));
  if (!same(comparison?.base_commit?.sha,original.sha) || !same(comparison.merge_base_commit?.sha,original.sha) ||
      comparison.status !== 'ahead' || comparison.behind_by !== 0 || !(comparison.ahead_by > 0)) return null;
  return { src, comparison, before, head, lower };
}

// The stacked key of the newest generation on this head, when its recorded lower level is exactly
// `lower` (number, head ref and head SHA). Used only by carried-focused.mjs; it writes nothing.
export function stackedSelection(pr, rows, selected, lower) {
  if (!selected || !same(pr.head?.sha, selected.sha) || selected.pr !== pr.number || !lower) return null;
  const src = source(pr, rows, selected);
  if (!src || src.n !== lower.number || !same(src.lower, lower.head?.sha) || !branch(lower.head.ref, lower.number) ||
      src.key !== key(src.literal, lower.number, lower.head.ref, src.lower)) return null;
  return { ...selected, key: src.key };
}

export async function landingSelection(pr, selected, rows, read = api) {
  if (!selected || !same(pr.head?.sha,selected.sha) || selected.pr !== pr.number) return null;
  if (pr.base?.ref !== integration || pr.state !== 'open') return selected;
  const proof = await promotion(pr,rows,selected,read);
  return proof ? { ...selected, key:proof.src.key } : selected;
}

const entry = e => e && [e.type,e.mode,e.sha].join(' ');
async function filesAt(id, read) {
  const info = await read('GET',repoPath('/git/trees/' + id + '?recursive=1'));
  check(same(info?.sha,id) && info.truncated === false && Array.isArray(info.tree),'incomplete tree');
  const result = new Map();
  for (const e of info.tree) {
    if (e.type === 'tree') continue;
    check(e.type === 'blob' && sha(e.sha) && /^(100644|100755|120000)$/.test(e.mode) &&
      typeof e.path === 'string' && !e.path.split('/').some(p => !p || p === '.' || p === '..') &&
      !result.has(e.path),'invalid tree entry');
    result.set(e.path,e);
  }
  return result;
}

// Refuse renames here instead of reconstructing an ambiguous path mapping. The
// ordinary gate remains available. Compare complete file sets, modes and blobs.
function complete(files, from, to) {
  check(Array.isArray(files) && files.length && files.length < 300,'unbounded change list');
  const changed = new Set([...from.keys(),...to.keys()].filter(p => entry(from.get(p)) !== entry(to.get(p))));
  for (const f of files) {
    const path = f.filename, old = from.get(path), now = to.get(path);
    check(!f.previous_filename && changed.delete(path) && same(f.sha,(now || old)?.sha) &&
      (!old || old.mode !== '120000') && (!now || now.mode !== '120000') &&
      f.status === (!old ? 'added' : !now ? 'removed' : 'modified'),'inaccurate file ' + path);
  }
  check(!changed.size,'omitted files');
}

// Never bypass the raw protected/dependency rules. Original Scope is evaluated
// separately by the caller. A missing receipt leaves ordinary Scope unchanged.
export async function effectiveFiles(pr, raw, rows, read = api, previous = null) {
  if (pr.base?.ref !== integration || !Array.isArray(raw) || raw.length !== pr.changed_files ||
      raw.some(f => f.previous_filename || matchesAny(f.filename,CONFIG.protected)) ||
      dependencyChanges(raw,CONFIG).length) return null;
  const proof = await promotion(pr,rows,null,read);
  if (!proof) return null;
  const {before,head,comparison,lower} = proof;
  if (previous && (previous.number !== lower.number || !same(previous.head?.sha,lower.head.sha) ||
      previous.head.ref !== lower.head.ref || !same(previous.merge_commit_sha,before.sha) ||
      previous.merged_at !== lower.merged_at || previous.title !== lower.title || previous.body !== lower.body)) return null;
  const landing = await read('GET',repoPath('/compare/' + before.sha + '...' + head.sha + '?per_page=1'));
  check(same(landing?.base_commit?.sha,before.sha) && sha(landing.merge_base_commit?.sha),'missing fork point');
  const fork = await commit(landing.merge_base_commit.sha,read);
  const [start,base,end] = await Promise.all([fork,before,head].map(c => filesAt(c.tree.sha,read)));
  complete(raw,start,end);
  complete(comparison.files,base,end);
  const owned = new Set(comparison.files.map(f => f.filename));
  check(comparison.files.every(f => !matchesAny(f.filename,CONFIG.protected)) &&
    !dependencyChanges(comparison.files,CONFIG).length,'protected or dependency delta');
  check(raw.every(f => owned.has(f.filename) || entry(end.get(f.filename)) === entry(base.get(f.filename))),
    'inherited object changed');
  return comparison.files;
}
