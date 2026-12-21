// Shared helpers for the gate and the merge bot (rules v4, ported from core's scripts/ci in Mymayankyadav/lemma).
// No dependencies: Node 20+ only. Everything repo-specific is in ci/gate.json.
import { readFileSync, appendFileSync } from 'node:fs';

export const CONFIG = JSON.parse(readFileSync(new URL('../../ci/gate.json', import.meta.url), 'utf8'));
export const CONTROL_REPO = process.env.CONTROL_REPO || CONFIG.controlRepo;
export const BOARD_URL = `https://raw.githubusercontent.com/${CONTROL_REPO}/main/board/tasks.json`;
export const OWNER = CONFIG.owner;

// ---- GitHub REST ----
const API = process.env.GITHUB_API_URL || 'https://api.github.com';
export const REPO = process.env.GITHUB_REPOSITORY || '';
export class GhError extends Error {
  constructor(status, body, what) { super(`${what}: HTTP ${status} ${JSON.stringify(body).slice(0, 300)}`); this.status = status; this.body = body; }
}
export async function api(method, path, body, { token = process.env.GITHUB_TOKEN } = {}) {
  if (!token) throw new Error('GITHUB_TOKEN is not set');
  const url = path.startsWith('http') ? path : `${API}${path}`;
  const res = await fetch(url, {
    method,
    headers: { authorization: `Bearer ${token}`, accept: 'application/vnd.github+json', 'x-github-api-version': '2022-11-28', 'content-type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  const text = await res.text();
  const data = text ? (() => { try { return JSON.parse(text); } catch { return text; } })() : null;
  if (!res.ok) throw new GhError(res.status, data, `${method} ${path}`);
  return data;
}
/** All pages of a list endpoint (per_page=100&page=N; --paginate style links are not trusted). */
export async function paginate(path, opts, read = api) {
  const out = [];
  for (let page = 1; page <= 30; page++) {
    const sep = path.includes('?') ? '&' : '?';
    const list = await read('GET', `${path}${sep}per_page=100&page=${page}`, undefined, opts);
    const items = Array.isArray(list) ? list : list?.check_runs || list?.statuses || [];
    out.push(...items);
    if (items.length < 100) break;
  }
  return out;
}
export const repoPath = (p) => `/repos/${REPO}${p}`;
export function appendSummary(markdown) {
  if (process.env.GITHUB_STEP_SUMMARY) appendFileSync(process.env.GITHUB_STEP_SUMMARY, markdown + '\n');
  else console.log(markdown);
}

// ---- globs (same semantics as core: a glob without `/` matches the file name only) ----
export function globToRegExp(glob) {
  let re = '';
  for (let i = 0; i < glob.length; i++) {
    const c = glob[i];
    if (c === '*') {
      if (glob[i + 1] === '*') { re += '.*'; i++; if (glob[i + 1] === '/') i++; }
      else re += '[^/]*';
    } else if (c === '?') re += '[^/]';
    else re += c.replace(/[.+^${}()|[\]\\]/g, '\\$&');
  }
  return new RegExp(`^${re}$`);
}
export function matches(path, glob) {
  const re = globToRegExp(glob);
  return glob.includes('/') ? re.test(path) : re.test(path.split('/').pop());
}
export const matchesAny = (path, globs) => (globs || []).some((g) => matches(path, g));

// ---- names and line 1 (lemma-control RULES.md) ----
export const NAME_FORMATS = '`chat-<n>#<tag>` (chats; <tag> = 4 random lowercase letters or digits kept for the conversation), `codex-<order id>` (Codex, e.g. codex-B-A9-1) or `claude-<order id>` (Claude sessions Control starts for an order of a task the board marks `crew: claude`, e.g. claude-R-BF2-5a47d52-1)';
const NAME_RES = [/^chat-\d+#[a-z0-9]{4}$/, /^codex-[BCDR]-[A-Za-z0-9.-]+$/, /^claude-[BCDR]-[A-Za-z0-9.-]+$/, /^owner-setup[A-Za-z0-9_-]*$/];
export const validAgentName = (n) => NAME_RES.some((re) => re.test(String(n ?? '').trim()));
/** An order's own signature: `codex-<order>`, or `claude-<order>` for a Claude-crew task (Owner, 6 Dec 2026). */
export const orderSigned = (agent, order) => agent === `codex-${order}` || agent === `claude-${order}`;
const LINE1_TASK = /^Task:\s*([^·\s]+)\s*·\s*Agent:\s*([^·\s]+)\s*$/;
const LINE1_LEGACY = /^Agent:\s*([^·\s]+)\s*·\s*Item:\s*([^·\s]+)\s*$/;
/** { task, agent } from `Task: <ID> · Agent: <name>` (or the older `Agent: <name> · Item: <id>`), else null. */
export function parseLine1(body) {
  const first = (String(body || '').replace(/^﻿/, '').split(/\r?\n/)[0] ?? '').trim();
  let m = LINE1_TASK.exec(first);
  if (m) return { task: m[1], agent: m[2] };
  m = LINE1_LEGACY.exec(first);
  return m ? { task: m[2], agent: m[1], legacy: true } : null;
}

// ---- Ready and verdicts (lemma-control REVIEW.md, BUILDER.md) ----
const SHA = '[0-9a-f]{40}';
const READY = new RegExp(`^Ready\\s*·\\s*Head:\\s*(${SHA})\\s*\\r?\\nAgent:\\s*(\\S+)\\s*$`);
const KINDS = { approve: 'approve', 'fixed, re-review': 'fixed', rework: 'changes', 'spec question': 'changes' };
const LINE2 = new RegExp(`^Order:\\s*([A-Za-z0-9][A-Za-z0-9.-]*)\\s*[·|]\\s*Head:\\s*(${SHA})\\s*[·|]\\s*Agent:\\s*(\\S+)\\s*$`);
const TRUSTED = new Set(['OWNER', 'MEMBER', 'COLLABORATOR']);
export const isTrusted = (c) => TRUSTED.has(c.author_association);
/** A comment without its footer: everything from the first line that is exactly `---` is dropped (connectors append
 *  signatures there; core lib.mjs stripFooter, 4 Nov 2026). */
export function stripFooter(body) {
  const lines = String(body || '').split(/\r?\n/);
  const i = lines.findIndex((l) => l.trim() === '---');
  return (i >= 0 ? lines.slice(0, i) : lines).join('\n').trim();
}

/** `Ready · Head: <sha>` then `Agent: <name>` (the whole comment above any `---` footer), or null. */
export function parseReady(body) {
  const m = READY.exec(stripFooter(body));
  return m ? { head: m[1], agent: m[2] } : null;
}
/** First line Approve | Fixed, re-review | Rework | Spec question; second line Order · Head · Agent; findings may follow. */
export function parseVerdict(body) {
  const lines = stripFooter(body).split(/\r?\n/).map((l) => l.trim());
  if (lines.length < 2) return null;
  const word = lines[0].replace(/\.$/, '').toLowerCase();
  const m = KINDS[word] ? LINE2.exec(lines[1]) : null;
  if (!m) return null;
  return { kind: KINDS[word], verdict: word, order: m[1], head: m[2], agent: m[3], what: lines.slice(2).join('\n').trim() };
}
const byTime = (a, b) => new Date(a.created_at) - new Date(b.created_at);
const unedited = (c) => !c.updated_at || c.updated_at === c.created_at;

/** Pure: signals that count for `head`: trusted, unedited, naming the head, from a valid agent name. The latest Ready,
 *  and per agent the latest verdict. */
export function signalsFor(comments, head) {
  let ready = null;
  const verdicts = new Map();
  const ignored = [];
  for (const c of [...(comments || [])].sort(byTime)) {
    if (!isTrusted(c) || !unedited(c)) continue;
    const r = parseReady(c.body);
    const v = r ? null : parseVerdict(c.body);
    const s = r || v;
    if (!s) continue;
    if (!validAgentName(s.agent)) { ignored.push(`"${s.agent}" is not a valid agent name (${NAME_FORMATS})`); continue; }
    if (s.head !== head) continue;
    if (r) ready = { ...r, id: c.id };
    else verdicts.set(v.agent, { ...v, id: c.id });
  }
  return { ready, verdicts: [...verdicts.values()], ignored };
}

/** Pure: approvals that count (gate SPEC, merge bot rule 2): naming the head, from an order-reviewer issue that exists,
 *  signed codex-<that order> (or claude-<that order>), by an agent with no `Agent:` commit trailer in the PR, one per order. */
export function orderApprovals({ verdicts, head, orders, trailers }) {
  const seen = new Set();
  const ok = [];
  const ignored = [];
  for (const v of verdicts) {
    if (v.kind !== 'approve' || v.head !== head) continue;
    const why = !orderSigned(v.agent, v.order) ? `it is not signed codex-${v.order} (or claude-${v.order})`
      : !orders?.has(v.order) ? `order ${v.order} is not a reviewer order in ${CONTROL_REPO}`
      : trailers?.has(v.agent) ? `${v.agent} has a commit in this PR`
      : seen.has(v.order) ? 'another approval already uses that order' : null;
    if (why) { ignored.push(`the approval by "${v.agent}" is ignored: ${why}`); continue; }
    seen.add(v.order);
    ok.push(v);
  }
  return { ok, ignored };
}

/** Pure: names from `Agent: <name>` commit trailers. */
export function commitTrailers(commits) {
  const out = new Set();
  for (const c of commits || []) for (const m of String(c.commit?.message || '').matchAll(/^Agent:\s*(\S+)\s*$/gm)) out.add(m[1]);
  return out;
}

// ---- the board (lemma-control board/tasks.json, published by the foreman) ----
/** Fetch the board's tasks. Throws when it cannot be read. While lemma-control is private, CI_BOT_TOKEN reads it. */
export async function loadBoard(fetchFn = fetch, token = process.env.CI_BOT_TOKEN) {
  let res = await fetchFn(BOARD_URL, { headers: { 'Cache-Control': 'no-cache' } });
  if (!res.ok && token) {
    res = await fetchFn(`https://api.github.com/repos/${CONTROL_REPO}/contents/board/tasks.json`, {
      headers: { authorization: `Bearer ${token}`, accept: 'application/vnd.github.raw+json', 'x-github-api-version': '2022-11-28' } });
  }
  if (!res.ok) throw new Error(`could not read ${BOARD_URL}: HTTP ${res.status}`);
  const data = await res.json();
  if (!data || typeof data.tasks !== 'object') throw new Error(`${BOARD_URL} has no tasks`);
  return data.tasks;
}
/** IDs of every reviewer order (open or closed), newest 300. */
export async function reviewerOrderIds(apiFn = api) {
  const ids = new Set();
  for (let page = 1; page <= 3; page++) {
    const list = await apiFn('GET', `/repos/${CONTROL_REPO}/issues?labels=order-reviewer&state=all&per_page=100&page=${page}`);
    for (const i of list || []) {
      const m = /^(R-[A-Za-z0-9.-]+)\s*·/.exec(i.title || '');
      if (m && !i.pull_request) ids.add(m[1]);
    }
    if (!list || list.length < 100) break;
  }
  return ids;
}
/** Pure: { id, via } for PR `number`: the task whose `pr` is this PR (in-flight PRs keep their old titles), else the
 *  task its title names (`<ID> <title>`). null when the PR is not a task of this repo. */
export function boardTaskFor(number, title, board, repo = CONFIG.repo) {
  if (!board) return null;
  for (const [id, t] of Object.entries(board)) if (t?.repo === repo && number && Number(t.pr) === Number(number)) return { id, via: 'pr' };
  const m = /^(\S+)\s+\S/.exec(String(title || '').trim());
  return m && board[m[1]]?.repo === repo ? { id: m[1], via: 'title' } : null;
}
/** Pure: changed paths outside a task's Scope (docs/current/<ID>.md and NEXT.md are always allowed). hint=true when the
 *  spec's Scope line has prose the foreman could not turn into globs: the gate then warns instead of failing. */
export function scopeFindings(task, id, paths) {
  if (!task || task.scope_open) return { outside: [], hint: false };
  const allowed = [...(task.scope || []), `docs/current/${id}.md`, 'NEXT.md'];
  return { outside: paths.filter((p) => !matchesAny(p, allowed)), hint: (task.scope_unreadable || []).length > 0 };
}

// ---- dependency manifests (gate rule 6) ----
const ADDED_OR_REMOVED = (patch) => String(patch || '').split('\n').filter((l) => /^[+-]/.test(l) && !/^(\+\+\+|---)/.test(l)).map((l) => l.slice(1));
// an external coordinate ('group:name:version') or a version-catalog entry; `project(':x')` modules and `classpath = …`
// assignments are not dependencies
const GRADLE_DEP = /\b(implementation|api|compileOnly|runtimeOnly|testImplementation|testRuntimeOnly|androidTestImplementation|debugImplementation|releaseImplementation|kapt|ksp|annotationProcessor|classpath|coreLibraryDesugaring|lintChecks)\s*\(?\s*(['"]|libs\.)|\bid\s*\(?\s*['"][\w.-]+['"]\s*\)?\s*version\b|\balias\s*\(\s*libs\.plugins\./;
const NPM_DEP = /^\s*"[@\w./-]+"\s*:\s*"(?:[\^~<>=]*\d|npm:|file:|git|github:|https?:|workspace:|latest)/;
/** Pure: manifest files whose change adds, removes or re-pins a dependency. A file whose patch is too large to show
 *  counts as a change. */
export function dependencyChanges(files, cfg = CONFIG) {
  const out = [];
  for (const f of files || []) {
    const name = f.filename;
    if (matchesAny(name, cfg.manifests.whole)) { out.push(name); continue; }
    const isGradle = matchesAny(name, cfg.manifests.gradle);
    const isNpm = matchesAny(name, cfg.manifests.npm);
    if (!isGradle && !isNpm) continue;
    if (f.patch === undefined || f.status === 'removed' || f.status === 'added' && isNpm) { out.push(name); continue; }
    const lines = ADDED_OR_REMOVED(f.patch);
    if (lines.some((l) => (isGradle ? GRADLE_DEP : NPM_DEP).test(l))) out.push(name);
  }
  return out;
}

// ---- feedback: one PR comment per gate, edited in place (agents cannot read CI logs) ----
export const marker = (gate) => `<!-- ci-feedback:${gate} -->`;
export function renderFeedback({ gate, sha, ok, items = [], note = '' }) {
  const head = ok ? `### ${gate}: passes on \`${String(sha).slice(0, 7)}\`` : `### ${gate}: FAILED on \`${String(sha).slice(0, 7)}\``;
  const body = ok ? [note || 'Nothing to do.'] : items.map((i) => `- ${i}`);
  return [marker(gate), head, '', ...body, '', '_CI edits this comment in place each time it runs again. No reply is needed._'].join('\n');
}
export async function upsertFeedback({ pr, gate, text, createIfMissing = true }) {
  const comments = await paginate(repoPath(`/issues/${pr}/comments`));
  const existing = comments.find((c) => (c.body || '').startsWith(marker(gate)));
  if (existing) { if (existing.body !== text) await api('PATCH', repoPath(`/issues/comments/${existing.id}`), { body: text }); }
  else if (createIfMissing) await api('POST', repoPath(`/issues/${pr}/comments`), { body: text });
}
