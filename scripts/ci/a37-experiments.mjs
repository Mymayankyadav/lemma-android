// SPDX-License-Identifier: MPL-2.0
// ORDER A37-FIRST. Read Git data only. Do not check out or execute a candidate.
// This permission is local to the single frozen parent below and its four trials.
import { createHash } from 'node:crypto';
import { CONFIG, boardTaskFor, matchesAny, parseLine1, parseReady, repoPath, validAgentName } from './lib.mjs';
export const parent='ff4ccbb75be9f15251aa462d988627f9224562c1';
export const sourceTree='3a513052ddc793f82cbc0190736e07ab556db8f0';
export const target='task/A37-private-default-r';
export const focus='Focused tests: BrowserEntryInstrumentation#linksPreservePersonalTabs, A37ProfilesInstrumentation, MiniKitInstrumentation, A35MiniV12Instrumentation';
export const tests=focus.slice(15).replaceAll(' ','');
export const experiment=ref=>/^exp\//i.test(String(ref || ''));
const repo='Mymayankyadav/lemma-android';
const native=r=>r?.id===1479538925 && r.full_name===repo;
const sha=s=>typeof s==='string' && /^[0-9a-f]{40}$/.test(s);
const owner=p=>p?.user?.login==='Mymayankyadav' && p.user.id===69465219 && p.state==='open' &&
  Number.isSafeInteger(p.number) && p.number>0 && native(p.head?.repo) && native(p.base?.repo);
const check=(ok,why)=>{ if (!ok) throw Error('A37 experiment: '+why); };
const literal=p=>{
  const lines=String(p.body??'').split(/\r?\n/).filter(l=>/^Focused tests:/i.test(l.trim()));
  return lines.length===1 && lines[0]===focus && !String(p.body).replaceAll('\r\n','\n').includes('\r');
};
const prefix='app/browser/src/';
const mini='java/io/github/mymayankyadav/lemma/browser/mini/';
const diagnostic=prefix+'androidTest/'+mini;
const variants={
  // Trials 1 and 3 await compatible, independently reviewed sources.
  '2':{'app/browser/kit.sha':'eddee52955dc0da0985695eb85dcf9ef6eb2cbf6'},
  '4':{
    [diagnostic+'MiniKitInstrumentation.kt']:'1d16844ba528da2648cf6ca4b0ab4910fccc796a',
    [diagnostic+'MiniWatchCompanionInstrumentation.kt']:'a5833a6e148eb79bfd551b05aae92df549d56924',
  },
};

function identity(p) {
  const n=/^exp\/A37-([1-4])$/.exec(p?.head?.ref)?.[1];
  const line=parseLine1(p.body);
  check(n && owner(p) && p.number!==82 && p.base.ref===target && p.base.sha===parent &&
    sha(p.head.sha) && p.head.sha!==parent && p.title?.startsWith('A37 Experiment '+n+' ') &&
    p.title.slice(17).trim() && line?.task==='A37' && !line.legacy && validAgentName(line.agent) &&
    p.body.split(/\r?\n/)[0]==='Task: A37 · Agent: '+line.agent && literal(p), 'wrong trial identity or selection');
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

function delta(before,after,n,scope,first) {
  const paths=new Map();
  for (const path of new Set([...before.keys(),...after.keys()])) {
    const a=before.get(path),b=after.get(path);
    if(a?.sha===b?.sha && a?.mode===b?.mode) continue;
    const allow=variants[n][path];
    check(Object.hasOwn(variants[n],path) && matchesAny(path,scope) && !matchesAny(path,CONFIG.protected) &&
      a?.mode==='100644' && b?.mode==='100644' && ((!first && n==='4') || b.sha===allow),'unexpected source path, mode or blob');
    paths.set(path,b.sha);
  }
  check(paths.size>0 && paths.size===Object.keys(variants[n]).length,'incomplete experiment');
  return paths;
}

// Only these verified siblings may be left out of ONE-PR-PER-TASK. All
// unrelated duplicates, Scope, dependency and protected-file rules still run.
export async function experimentContext(pr,ctx,read,list) {
  const n=identity(pr);
  check(Object.hasOwn(variants,n),'trial is not enabled');
  const scope=ctx.board?.A37?.scope;
  check(Array.isArray(scope) && scope.length && pr.draft===false && Array.isArray(pr.labels) &&
    !pr.labels.some(l=>/^(ready|hold|e2e-check)$/i.test(l.name)) && !pr.auto_merge && !pr.merged,
    'draft, Ready, hold, e2e or missing board');
  const open=ctx.openPrs;
  check(open.length<3000,'incomplete open PR inventory');
  const siblings=open.filter(p=>experiment(p.head?.ref) && native(p.head.repo));
  const anchor=open.filter(p=>p.number===82 || (p.head.ref===target && native(p.head.repo)));
  check(anchor.length===1 && owner(anchor[0]) && anchor[0].number===82 && anchor[0].head.ref===target &&
    anchor[0].head.sha===parent && anchor[0].base.ref==='integration/lemma-android' &&
    boardTaskFor(82,anchor[0].title,ctx.board)?.id==='A37' && literal(anchor[0]) &&
    parseLine1(anchor[0].body)?.task==='A37','official A37 changed');
  check(siblings.length>0 && siblings.length<=4 && new Set(siblings.map(identity)).size===siblings.length &&
    new Set(siblings.map(s=>s.number)).size===siblings.length && new Set(siblings.map(s=>s.head.sha)).size===siblings.length &&
    siblings.some(s=>s.number===pr.number && s.head.ref===pr.head.ref && s.head.sha===pr.head.sha &&
      s.body===pr.body && s.title===pr.title),'invalid or duplicate experiment');
  const get=path=>read('GET',repoPath(path));
  const live=async(ref,head)=>{
    const row=await get('/git/ref/heads/'+ref);
    check(row?.ref==='refs/heads/'+ref && row.object?.type==='commit' && row.object.sha===head,'branch moved');
  };
  const tree=async id=>objects(await get('/git/trees/'+id+'?recursive=1'),id);
  const [events,comments,base]=await Promise.all([
    list(repoPath('/issues/'+pr.number+'/events')),list(repoPath('/issues/'+pr.number+'/comments')),
    tree(sourceTree),live(pr.head.ref,pr.head.sha),live(target,parent),
  ]);
  check(events.length<3000 && comments.length<3000 &&
    !events.some(e=>['base_ref_changed','head_ref_force_pushed'].includes(e.event) ||
      e.event==='labeled' && /^(ready|e2e-check)$/i.test(e.label?.name)) &&
    !comments.some(c=>parseReady(c.body)),'Ready, force push or retarget');
  const author=parseLine1(pr.body).agent;
  let head=pr.head.sha,final,previous,depth=0;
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
    const paths=delta(base,await tree(commit.tree.sha),n,scope,commit.parents[0].sha===parent);
    if(!final) { final=paths; previous=commit.parents[0].sha; }
    head=commit.parents[0].sha;
  }
  check(pr.commits===depth && ctx.files?.length===final.size && pr.changed_files===final.size &&
    new Set(ctx.files.map(f=>f.filename)).size===final.size &&
    ctx.files.every(f=>f.status==='modified' && !f.previous_filename && final.has(f.filename) &&
      f.sha===final.get(f.filename)),'PR file list does not match Git');
  return { previous,openPrs:open.filter(p=>p!==anchor[0] && !siblings.includes(p)) };
}

// Separate identity, no stack label or landing promotion. Each new trial
// head needs all three independent first attempts, regardless of prior results.
export function trialSelection(pr,plain) {
  check(plain?.tests===tests && plain.pr===pr.number && plain.sha===pr.head.sha,'invalid focused selection');
  const key=createHash('sha256').update(JSON.stringify(['A37-FIRST-v1',identity(pr),parent,plain.key])).digest('hex');
  return {...plain,experiment:true,key};
}
