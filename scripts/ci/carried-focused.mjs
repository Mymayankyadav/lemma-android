// SPDX-License-Identifier: MPL-2.0
// Carried focused results (rules/android-carried-focused, Owner order 2026-12-20).
// When a lower stack level lands as a squash, the next level often needs a merge of the new
// integration head before GitHub can squash it. That merge changes no code, yet its new SHA used
// to need three fresh focused runs on every device. This module lets the merge bot accept the three
// passes already earned by the merge's first parent, and only when the landing is provably the
// exact tree those passes tested:
//   - the head H has exactly two parents [P, B], B is the PR's current base SHA, tree(H) = tree(P);
//   - B is the one-parent squash of a merged integration PR L, and tree(B) = tree(L's head);
//   - L's head is an ancestor of P, and P is ahead of it (so B's content is already inside P);
//   - B...H is a plain fast-forward comparison, so the squash lands exactly tree(H);
//   - P holds a confirmed "3 of 3 passed" for this same PR and this same Focused line, either as an
//     ordinary generation or as a stacked generation whose recorded lower level is L at L's head.
// It reads Git objects and statuses only. It never runs PR code and never writes.
import { api, repoPath } from './lib.mjs';
import { confirmed, history, selection } from './parallel-focused.mjs';
import { stackedSelection } from './stack-count.mjs';

const integration = 'integration/lemma-android';
const sha = x => /^[0-9a-f]{40}$/.test(x || '');
const same = (x, y) => sha(x) && x === y;
const native = r => r?.id === 1479538925 && r.full_name === 'Mymayankyadav/lemma-android';
const owner = p => p?.user?.login === 'Mymayankyadav' && p.user.id === 69465219;

async function commit(id, read) {
  if (!sha(id)) return null;
  const c = await read('GET', repoPath('/git/commits/' + id));
  return same(c?.sha, id) && sha(c.tree?.sha) && Array.isArray(c.parents) ? c : null;
}

async function ahead(from, to, read) {
  const c = await read('GET', repoPath('/compare/' + from + '...' + to + '?per_page=1'));
  return same(c?.base_commit?.sha, from) && same(c.merge_base_commit?.sha, from) &&
    c.status === 'ahead' && c.behind_by === 0 && c.ahead_by > 0;
}

// The merged integration PR whose squash is B, or null when there is not exactly one.
async function lowerFor(base, read) {
  const list = await read('GET', repoPath('/commits/' + base + '/pulls'));
  if (!Array.isArray(list)) return null;
  const found = list.filter(p => p?.merged_at && p.base?.ref === integration && same(p.merge_commit_sha, base));
  if (found.length !== 1) return null;
  const lower = await read('GET', repoPath('/pulls/' + found[0].number));
  return lower?.number === found[0].number && lower.merged === true && lower.state === 'closed' && owner(lower) &&
    lower.base?.ref === integration && native(lower.base.repo) && native(lower.head?.repo) &&
    same(lower.merge_commit_sha, base) && sha(lower.head.sha) ? lower : null;
}

/** The first parent's confirmed focused status, carried to the head, or null. */
export async function carried(pr, tests, read = api) {
  if (pr?.state !== 'open' || pr.base?.ref !== integration || !owner(pr) || !native(pr.base.repo) ||
      !native(pr.head?.repo) || !/^task\//.test(pr.head.ref || '') || !sha(pr.head.sha) || !sha(pr.base.sha) || !tests) return null;
  const head = await commit(pr.head.sha, read);
  if (!head || head.parents.length !== 2 || !same(head.parents[1]?.sha, pr.base.sha)) return null;
  const parent = await commit(head.parents[0]?.sha, read);
  if (!parent || !same(parent.tree.sha, head.tree.sha) || same(parent.sha, pr.base.sha)) return null;
  const base = await commit(pr.base.sha, read);
  if (!base || base.parents.length !== 1) return null;
  const lower = await lowerFor(base.sha, read);
  if (!lower || lower.number === pr.number) return null;
  const tested = await commit(lower.head.sha, read);
  if (!tested || !same(tested.tree.sha, base.tree.sha) || same(tested.tree.sha, parent.tree.sha)) return null;
  if (!await ahead(tested.sha, parent.sha, read) || !await ahead(base.sha, head.sha, read)) return null;
  const earlier = { ...pr, head: { ...pr.head, sha: parent.sha } };
  const plain = selection(earlier, tests);
  if (!plain) return null;
  const rows = await history(parent.sha, read);
  const direct = await confirmed(earlier, tests, rows, read, plain);
  if (direct) return direct;
  const stacked = stackedSelection(earlier, rows, plain, lower);
  return stacked ? confirmed(earlier, tests, rows, read, stacked) : null;
}
