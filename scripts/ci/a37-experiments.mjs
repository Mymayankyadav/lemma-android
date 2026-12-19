// SPDX-License-Identifier: MPL-2.0
// Experiment PRs for any board task (first ordered for A37 by A37-FIRST). Read Git data only. Never check out or
// execute a candidate. A trial is exp/<TASK>-<n> (n = 1..4) into the task's own branch at its current head. It keeps the
// task PR's exact Focused line, stays inside the task's explicit Scope, and can never be Ready, merged or retargeted.
// The file keeps its A37 name because CI wiring and receipts refer to it.
import { createHash } from 'node:crypto';
import { CONFIG, boardTaskFor, dependencyChanges, matchesAny, parseLine1, parseReady, repoPath, validAgentName } from './lib.mjs';
export const PER_TASK=4;
export const PER_REPO=8; // 8 trials x 4 simultaneous device jobs stay inside the account's 40 runners with rules CI.
export const experiment=ref=>/^exp\//i.test(String(ref || ''));
const repo='Mymayankyadav/lemma-android';
const integration='integration/lemma-android';
const native=r=>r?.id===1479538925 && r.full_name===repo;
const sha=s=>typeof s==='string' && /^[0-9a-f]{40}$/.test(s);
const owner=p=>p?.user?.login==='Mymayankyadav' && p.user.id===69465219 && p.state==='open' &&
  Number.isSafeInteger(p.number) && p.number>0 && native(p.head?.repo) && native(p.base?.repo);
const check=(ok,why)=>{ if (!ok) throw Error('experiment: '+why); };
const name=ref=>/^exp\/([A-Za-z0-9][A-Za-z0-9.-]*)-([1-4])$/.exec(String(ref||''));
const focusLines=p=>String(p?.body??'').split(/\r?\n/).filter(l=>/^Focused tests:/i.test(l.trim()));
const literal=(p,focus)=>{
  const lines=focusLines(p);
  return lines.length===1 && lines[0]===focus && !String(p.body).replaceAll('\r\n','\n').includes('\r');
};
const manifests=Object.values(CONFIG.manifests).flat();

function identity(p,task,focus) {
  const m=name(p?.head?.ref), n=m?.[2], prefix=task+' Experiment '+n+' ';
  const line=parseLine1(p?.body);
  check(m && m[1]===task && owner(p) && sha(p.head.sha) && p.head.sha!==p.base?.sha && p.title?.startsWith(prefix) &&
    p.title.slice(prefix.length).trim() && line?.task===task && !line.legacy && validAgentName(line.agent) &&
    p.body.split(/\r?\n/)[0]==='Task: '+task+' · Agent: '+line.agent && literal(p,focus), 'wrong trial identity or selection');
  return n;
}

function objects(t,id) {
  check(t?.sha===id && t.truncated===false && Array.isArray(t.tree),'incomplete Git tree');
  const map=new Map();
  for (const e of t.tree) {
    if(e.type==='tree') continue;
    check(e.type==='blob' && sha(e.sha) && /^(100644|100755|120000)$/.test(e.mode) &&
      typeof e.path==='string' && !e.path.split('/').some(x=>!x||x==='.'||x==='..') && !map.has(e.path),'invalid Git entry');
    map.set(e.path,e);
  }
  return map;
}

function delta(before,after,scope) {
  const paths=new Map();
  for (const path of new Set([...before.keys(),...after.keys()])) {
    const a=before.get(path),b=after.get(path);
    if(a?.sha===b?.sha && a?.mode===b?.mode) continue;
    const regular=e=>!e || e.mode==='100644' || e.mode==='100755';
    check(matchesAny(path,scope) && !matchesAny(path,CONFIG.protected) &&
      regular(a) && regular(b) && (!a || !b || a.mode===b.mode),'unexpected source path or mode');
    paths.set(path,{sha:(b||a).sha,mode:(b||a).mode,status:!a?'added':!b?'removed':'modified'});
  }
  check(paths.size>0,'empty experiment');
  return paths;
}

// GitHub counts a rename once. Check the unmodified file count and actual
// objects first. The ordinary Scope and dependency checker needs both names.
function checkedFiles(changes,files) {
  const left=new Map(changes);
  const take=(path,status,sha)=>{
    const change=left.get(path);
    check(change && change.status===status && (!sha || change.sha===sha),'inconsistent path or change');
    left.delete(path);
  };
  const checked=[];
  for(const f of files) {
    check(sha(f.sha),'missing source blob');
    if(f.status==='renamed') {
      check(left.get(f.previous_filename)?.mode===left.get(f.filename)?.mode,'mode change on rename');
      take(f.previous_filename,'removed');
      take(f.filename,'added',f.sha);
      checked.push({filename:f.previous_filename,status:'removed'},{filename:f.filename,status:'added'});
    } else {
      check(!f.previous_filename,'unexpected prior filename');
      take(f.filename,f.status,f.sha);
      checked.push(f);
    }
  }
  check(!left.size,'incomplete PR files');
  return checked;
}

// Only these verified siblings may be left out of ONE-PR-PER-TASK. All
// unrelated duplicates, Scope, dependency and protected-file rules still run.
export async function experimentContext(pr,ctx,read,list) {
  const task=name(pr?.head?.ref)?.[1];
  const spec=ctx.board?.[task];
  check(task && spec?.repo==='lemma-android' && !spec.done && spec.lane!=='control','not an open board task');
  const scope=spec.scope;
  // An explicit Scope only: scope_open or a bare wildcard never becomes a trial permission.
  check(Array.isArray(scope) && scope.length && !spec.scope_open &&
    scope.every(g=>typeof g==='string' && g.trim() && !/^\**$/.test(g.replaceAll('/','').trim())) &&
    pr.draft===false && Array.isArray(pr.labels) &&
    !pr.labels.some(l=>/^(ready|hold|e2e-check)$/i.test(l.name)) && !pr.auto_merge && !pr.merged,
    'draft, Ready, hold, e2e, open Scope or missing board');
  const open=ctx.openPrs;
  check(Array.isArray(open) && open.length<3000,'incomplete open PR inventory');
  const all=open.filter(p=>experiment(p.head?.ref));
  // The task PR: the one open PR on the trial's base branch, and it must be this task's. Any other open PR of the
  // task stays in openPrs, so the ordinary ONE-PR-PER-TASK rule still reports it.
  const mine=open.filter(p=>!experiment(p.head?.ref) && p.head?.ref===pr.base.ref && native(p.head?.repo));
  const anchor=mine[0], parent=anchor?.head?.sha, focus=focusLines(anchor)[0];
  const stacked=anchor && open.some(q=>q!==anchor && !experiment(q.head?.ref) && q.head?.ref===anchor.base?.ref &&
    native(q.head?.repo));
  check(mine.length===1 && owner(anchor) && boardTaskFor(anchor.number,anchor.title,ctx.board)?.id===task &&
    sha(parent) && pr.base.sha===parent && open.filter(p=>p.head?.ref===pr.base.ref).length===1 &&
    (anchor.base.ref===integration || stacked) && pr.number!==anchor.number &&
    typeof focus==='string' && literal(anchor,focus) &&
    parseLine1(anchor.body)?.task===task,'task PR missing, ambiguous or changed');
  const siblings=all.filter(p=>name(p.head?.ref)?.[1]===task);
  check(all.length<=PER_REPO && all.every(p=>name(p.head?.ref) && native(p.head?.repo)) &&
    siblings.length>0 && siblings.length<=PER_TASK && new Set(siblings.map(s=>identity(s,task,focus))).size===siblings.length &&
    new Set(siblings.map(s=>s.number)).size===siblings.length && new Set(siblings.map(s=>s.head.sha)).size===siblings.length &&
    siblings.every(s=>s.base?.ref===pr.base.ref && s.base?.sha===parent) &&
    siblings.some(s=>s.number===pr.number && s.head.ref===pr.head.ref && s.head.sha===pr.head.sha &&
      s.body===pr.body && s.title===pr.title),'invalid, duplicate or too many experiments');
  const get=path=>read('GET',repoPath(path));
  const live=async(ref,head)=>{
    const row=await get('/git/ref/heads/'+ref);
    check(row?.ref==='refs/heads/'+ref && row.object?.type==='commit' && row.object.sha===head,'branch moved');
  };
  const tree=async id=>objects(await get('/git/trees/'+id+'?recursive=1'),id);
  const source=await get('/git/commits/'+parent);
  check(source?.sha===parent && sha(source.tree?.sha),'unreadable task head');
  const sourceTree=source.tree.sha;
  const [events,comments,base]=await Promise.all([
    list(repoPath('/issues/'+pr.number+'/events')),list(repoPath('/issues/'+pr.number+'/comments')),
    tree(sourceTree),live(pr.head.ref,pr.head.sha),live(pr.base.ref,parent),
  ]);
  check(events.length<3000 && comments.length<3000 &&
    !events.some(e=>['base_ref_changed','head_ref_force_pushed'].includes(e.event) ||
      e.event==='labeled' && /^(ready|e2e-check)$/i.test(e.label?.name)) &&
    !comments.some(c=>parseReady(c.body)),'Ready, force push or retarget');
  const author=parseLine1(pr.body).agent;
  let head=pr.head.sha,files,nextTree,depth=0;
  const earlier=[];
  const seen=new Set([sourceTree]);
  // Follow-up commits are fast-forwards within the same lane. Verify every
  // intermediate tree, including modes, instead of trusting a net file list.
  while(head!==parent) {
    check(++depth<=64 && sha(head),'invalid or excessively deep ancestry');
    const commit=await get('/git/commits/'+head);
    check(commit?.sha===head && commit.parents?.length===1 && sha(commit.tree?.sha) && !seen.has(commit.tree.sha) &&
      commit.message?.trimEnd().endsWith('\nAgent: '+author) && commit.message.match(/^Agent:/gmi)?.length===1 &&
      !/^Co-Authored-By:/mi.test(commit.message),'invalid ancestry, trial tree or Agent');
    seen.add(commit.tree.sha);
    const current=await tree(commit.tree.sha);
    const paths=delta(base,current,scope);
    // A file can be new relative to ff4 at two consecutive commits but
    // change mode between them. Check the actual parent transition too.
    if(nextTree) delta(current,nextTree,scope);
    nextTree=current;
    if(!files) {
      check(Array.isArray(ctx.files) && ctx.files.length===pr.changed_files && ctx.files.length<=3000,
        'incomplete candidate file count');
      files=checkedFiles(paths,ctx.files);
    } else {
      earlier.push(head);
      // Prove old manifest changes against the same frozen base rather
      // than relying on the current patch to describe a prior revision.
      if ([...paths.keys()].some(path=>matchesAny(path,manifests))) {
        const c=await get('/compare/'+parent+'...'+head+'?per_page=1');
        check(c?.base_commit?.sha===parent && c.merge_base_commit?.sha===parent &&
          c.behind_by===0 && c.status==='ahead' && Array.isArray(c.files) &&
          !dependencyChanges(checkedFiles(paths,c.files)).length,'unverified prior dependency change');
      }
    }
    head=commit.parents[0].sha;
  }
  check(pr.commits===depth && !dependencyChanges(files).length,'invalid history or dependency change');
  // The launcher reads the same line with parseFocused: use exactly its result, never a second parser.
  const { parseFocused }=await import('./focused.mjs');
  const parsed=parseFocused(anchor.body), own=parseFocused(pr.body);
  check(parsed?.tests && !parsed.problem && own?.tests===parsed.tests && !own.problem,'unparseable Focused line');
  const tests=parsed.tests;
  return { files,earlier,spec:{task,anchor:anchor.number,parent,focus,tests},
    openPrs:open.filter(p=>p!==anchor && !siblings.includes(p)) };
}

// Separate identity, no stack label or landing promotion. Each new trial
// head needs all three independent first attempts, regardless of prior results.
// A37's tag stays 'A37-FIRST-v1' so its trials keep their original reservations.
export function trialSelection(pr,plain,spec) {
  check(spec?.task && sha(spec.parent) && plain?.tests===spec.tests && plain.pr===pr.number && plain.sha===pr.head.sha,
    'invalid focused selection');
  const tag=spec.task==='A37' ? 'A37-FIRST-v1' : 'EXPERIMENT-v1/'+spec.task;
  const key=createHash('sha256').update(JSON.stringify([tag,identity(pr,spec.task,spec.focus),spec.parent,plain.key])).digest('hex');
  return {...plain,experiment:true,key};
}
