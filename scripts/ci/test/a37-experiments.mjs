// SPDX-License-Identifier: MPL-2.0
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
const repo={id:1479538925,full_name:'Mymayankyadav/lemma-android'};
process.env.GITHUB_REPOSITORY=repo.full_name;
const { trialSelection,PER_TASK,PER_REPO }=await import('../a37-experiments.mjs');
// A37's frozen task head and Focused line: the general route must keep its v1 reservations byte-identical.
const parent='ff4ccbb75be9f15251aa462d988627f9224562c1';
const sourceTree='3a513052ddc793f82cbc0190736e07ab556db8f0';
const target='task/A37-private-default-r';
const focus='Focused tests: BrowserEntryInstrumentation#linksPreservePersonalTabs, A37ProfilesInstrumentation, MiniKitInstrumentation, A35MiniV12Instrumentation';
const tests=focus.slice(15).replaceAll(' ','');
const spec37={task:'A37',anchor:82,parent,focus,tests};
const { evaluateGate,experimentGate }=await import('../gate.mjs');
const { evaluateMerge }=await import('../approve.mjs');
const { handle }=await import('../focused.mjs');
const { FOCUSED,confirmed,selection,trialFinished }=await import('../parallel-focused.mjs');
const hash=createHash('sha256').update(tests).digest('hex');
const url=n=>'https://github.com/'+repo.full_name+'/actions/runs/'+n;
const id=n=>String(n).padStart(40,'0');
const user={login:'Mymayankyadav',id:69465219};
const bot={login:'github-actions[bot]'};
const agent='chat-912454#wnmf';
const body='Task: A37 · Agent: '+agent+'\n\n'+focus;
const integration='integration/lemma-android';
const x4='app/browser/src/androidTest/java/io/github/mymayankyadav/lemma/browser/mini/';
const files4=[
  [x4+'MiniKitInstrumentation.kt','1d16844ba528da2648cf6ca4b0ab4910fccc796a'],
  [x4+'MiniWatchCompanionInstrumentation.kt','a5833a6e148eb79bfd551b05aae92df549d56924'],
];
const pin='app/browser/kit.sha';
const x2=[[pin,'eddee52955dc0da0985695eb85dcf9ef6eb2cbf6']];
const x3='app/browser/src/canary/java/io/github/mymayankyadav/lemma/browser/mini/';
const files3=[
  [x3+'MiniBrowserKitAdapter.kt','974a434af033c43324144c8f0e21bfba274787e3'],
  [x3+'MiniWatchConnection.kt','487981f459b382aa1271c1738c4e31cf666032d4'],
];
function fixture(n=4,source=files4,task='A37') {
  const tbody=body.replace('Task: A37','Task: '+task), tref=task==='A37'?target:'task/'+task+'-demo';
  const common={user,state:'open',draft:false,labels:[],body:tbody};
  const lower={...common,number:82,title:task+' Private by default',head:{repo,ref:tref,sha:parent},
    base:{repo,ref:integration,sha:id(0)}};
  const trial=i=>({...common,number:120+i,title:task+' Experiment '+i+' Example',head:{repo,ref:'exp/'+task+'-'+i,sha:id(i)},
    base:{...lower.head},changed_files:source.length,commits:1,merged:false});
  const open=[lower,...[1,2,3,4].map(trial)],pr=open[n];
  const board={[task]:{repo:'lemma-android',scope:['app/browser/**'],dependencies:[],lane:'roadmap'}};
  if(task!=='A37')board.A37=board[task];
  const files=source.map(([filename,sha])=>({filename,sha,status:'modified'}));
  const entry=(path,sha)=>({type:'blob',mode:'100644',path,sha});
  const tree=(sha,tree)=>({sha,tree,truncated:false});
  const before=tree(sourceTree,source.map(([name],i)=>entry(name,id(300+i))));
  const after=tree(id(80),source.map(([name,sha])=>entry(name,sha)));
  const commit={sha:pr.head.sha,tree:{sha:after.sha},parents:[{sha:parent}],message:task+' Trial\n\nAgent: '+agent};
  const events=[],comments=[],refs={[tref]:parent,[pr.head.ref]:pr.head.sha};
  const statuses={},runs={},jobs={},posts=[],commits={[pr.head.sha]:commit,[parent]:{sha:parent,tree:{sha:sourceTree},parents:[{sha:id(1)}]}},trees={[before.sha]:before,[after.sha]:after};
  runs[500]={id:500,actor:bot,repository:repo,path:'.github/workflows/focused-device.yml',
    head_sha:id(90),head_branch:'main',status:'completed',conclusion:'success',event:'workflow_dispatch',run_attempt:1};
  const put=(sha,s)=>{const a=statuses[sha]??=[];a.unshift({...s,id:a.length+1,creator:bot});};
  const path=s=>s.slice(('/repos/'+repo.full_name).length);
  const list=async p=>{
    const k=path(p);
    if(k==='/pulls?state=open')return open;
    if(k==='/pulls/'+pr.number+'/files')return files;
    if(k==='/issues/'+pr.number+'/comments')return comments;
    if(k==='/issues/'+pr.number+'/events')return events;
    throw Error('unexpected list '+p);
  };
  const request=async(method,p,b)=>{
    const k=path(p);
    if(method==='POST'){
      if(k.startsWith('/statuses/'))put(k.slice(-40),b);
      else{assert.equal(k,'/actions/workflows/browser-device.yml/dispatches');posts.push(b);}
      return;
    }
    assert.equal(method,'GET');
    if(!k)return {default_branch:'main'};
    if(k==='/pulls/'+pr.number)return pr;
    if(k==='/pulls/82')return lower;
    if(k.startsWith('/git/commits/'))return commits[k.slice(-40)];
    if(k.startsWith('/git/trees/'))return trees[k.split('/').at(-1).split('?')[0]];
    if(k.startsWith('/git/ref/heads/'))return {ref:'refs/heads/'+k.slice(15),object:{type:'commit',sha:refs[k.slice(15)]}};
    if(k.startsWith('/actions/runs/'))return (k.includes('/jobs?')?jobs:runs)[k.split('/')[3]];
    if(k.startsWith('/commits/'))return [...(statuses[k.split('/')[2]]||[])];
    throw Error('unexpected read '+k);
  };
  const io={request,list,controller:500,board:async()=>board,states:async()=>({gate:'success','pr-gate':'skipped'})};
  const ctx=()=>({...pr,openPrs:open,board,files,author:user.login});
  const gate=()=>experimentGate(pr,ctx(),request,list);
  const work=()=>handle(pr.number,io);
  const finish=(slot,bad=false)=>{
    const run=500+slot,sha=pr.head.sha;
    const status=bad?'failure':'success';
    const event={context:FOCUSED+'/'+pr.number+'/500/'+slot,target_url:url(run),description:hash};
    put(sha,{...event,state:'pending'});put(sha,{...event,state:status});
    runs[run]={id:run,repository:repo,actor:bot,workflow_id:455331072,path:'.github/workflows/browser-device.yml',
      status:'completed',conclusion:status,head_sha:id(90),head_branch:'main',event:'workflow_dispatch',run_attempt:1,
      display_title:'focus-'+pr.number+'-'+sha+'-p'+slot+'.500.x'};
    const all=[];
    const add=(name,steps=[])=>all.push({name,steps,id:700+all.length,run_id:run,run_attempt:1,
      status:'completed',conclusion:'success'});
    for(const name of ['plan','browser device','report'])add(name);
    for(const device of ['phone','tablet'])for(const mode of ['day','night'])
      add('browser device ('+device+', '+mode+', shard 0)',[{name:"Run the browser host's device tests",conclusion:'success'}]);
    jobs[run]={jobs:all,total_count:all.length};
  };
  const next=()=>{
    const head=id(55), t=structuredClone(after);
    t.sha=id(56);t.tree[0].sha=id(57);files[0].sha=id(57);
    trees[t.sha]=t;
    commits[head]={...commit,sha:head,tree:{sha:t.sha},parents:[{sha:pr.head.sha}]};
    pr.head.sha=head;pr.commits++;refs[pr.head.ref]=head;io.controller++;
  };
  return {open,pr,lower,trial,board,files,commit,before,after,events,comments,refs,statuses,runs,jobs,posts,commits,trees,
    io,request,ctx,gate,work,finish,next,put};
}
test('only an authenticated trial is exempt from the duplicate task rule, with all four open',async()=>{
  for(const [n,source] of [[1,files4],[2,x2],[3,files3],[4,files4]]){
    const r=fixture(n,source);
    assert.ok(evaluateGate(r.ctx()).failures.some(f=>f.rule==='ONE-PR-PER-TASK'));
    assert.deepEqual((await r.gate()).failures,[]);
    r.open.push({...r.trial(5),head:{...r.pr.head,ref:'task/A37-other'}});
    assert.ok((await r.gate()).failures.some(f=>f.rule==='ONE-PR-PER-TASK'));
  }
});
test('independent trial numbers need no per-variant rules update inside the exact six A37 paths',async()=>{
  const globs=['app/browser/**','tests/android/**','walk/**',
    'docs/current/A37.md','docs/current/kit-pin-b47.md','docs/current/kit-pin-b49.md'];
  for (const [n,path] of globs.entries()) {
    const r=fixture(n%4+1,[[path.replace('**','demo/Case.kt'),id(600+n)]]);
    r.board.A37.scope=globs;
    assert.deepEqual((await r.gate()).failures,[]);
    await r.work();
    assert.equal(r.posts.length,3);
  }
  for(const f of ['AGENTS.md','NEXT.md','.github/workflows/gate.yml','scripts/ci/gate.mjs',
    'app/browser/../elsewhere','docs/current/kit-pin-b50.md','docs/current/A37.md/other','android/build.gradle']){
    const r=fixture(1,[[f,id(88)]]);
    r.board.A37.scope=['**'];r.board.A37.scope_open=true;
    assert.ok((await r.gate()).failures.length,f);
  }
});
test('ambiguous owners, duplicate or fifth trials, branch moves, retargets and any Ready block the exception',async()=>{
  for(const change of [
    r=>r.open.push(r.trial(5)),r=>r.open.pop(),r=>r.open.push(r.lower),r=>r.open[2].head.sha=r.pr.head.sha,
    r=>r.pr.number=82,r=>r.pr.title='rules: evade gate',r=>r.pr.title='A37 Experiment 2 wrong slot',
    r=>r.lower.head.sha=id(0),r=>r.refs[target]=id(0),r=>r.refs[r.pr.head.ref]=parent,r=>r.lower.state='closed',
    r=>r.pr.base.ref='main',r=>r.pr.base.ref=integration,r=>r.pr.base.sha=id(5),r=>r.pr.draft=true,
    r=>r.pr.user={...user,id:3},r=>r.pr.head.repo={...repo,id:1},r=>r.pr.head.ref='exp/A37-04',
    r=>r.pr.body+=' ',r=>r.pr.body+='\n'+focus,r=>r.pr.body=body.replace('MiniKitInstrumentation, ',''),
    r=>r.lower.body=body.replace('MiniKitInstrumentation, ',''),r=>r.board.A37.done=true,r=>r.board.A37.scope=['docs/**'],
    r=>r.events.push({event:'base_ref_changed'}),r=>r.events.push({event:'head_ref_force_pushed'}),
    r=>r.events.push({event:'labeled',label:{name:'ready'}}),r=>r.pr.labels=[{name:'Ready'}],
    r=>r.pr.labels=[{name:'e2e-check'}],r=>r.pr.labels=[{name:'hold'}],r=>r.pr.auto_merge={},
    r=>r.comments.push({body:'Ready · Head: '+r.pr.head.sha+'\nAgent: '+agent}),
  ]){const r=fixture();change(r);assert.ok((await r.gate()).failures.length,String(change));}
});
test('the actual tree and every parent, blob, mode and file row must agree',async()=>{
  for(const change of [
    r=>r.files.pop(),r=>r.pr.changed_files++,r=>r.commit.parents.push({sha:parent}),r=>r.commit.parents[0].sha=id(8),
    r=>r.commit.message+='\nAgent: '+agent,r=>r.commit.message='bad',r=>r.commit.tree.sha=id(8),
    r=>r.before.truncated=true,r=>r.after.truncated=true,r=>r.after.tree[0].type='commit',
    r=>r.after.tree[0].mode='100755',r=>r.after.tree[0].mode='120000',r=>r.after.tree.pop(),
    r=>r.after.tree.push(r.after.tree[0]),r=>r.files[0].previous_filename='old',r=>r.files[0].status='renamed',
    r=>r.files[0].sha=id(88),r=>r.after.tree[0].sha=r.files[0].sha=r.before.tree[0].sha,
    r=>r.after.tree[0].path=r.files[0].filename='.github/workflows/gate.yml',
  ]){const r=fixture();change(r);assert.ok((await r.gate()).failures.length,String(change));}
  const r=fixture(2,x2);r.after.tree[0].sha=id(77);
  assert.ok((await r.gate()).failures.length);
});
test('no Ready, label, order, retarget or set of passing checks can promote an experiment',async()=>{
  const r=fixture();
  for(const baseRef of [integration,'main',target]){
    const pr={...r.pr,baseRef,headRef:r.pr.head.ref,headSha:r.pr.head.sha,labels:['ready']};
    const ctx={pr,comments:[{body:'Ready · Head: '+pr.headSha+'\nAgent: '+agent,author_association:'OWNER'}],
      checks:{gate:'success','pr-gate':'success'},board:r.board,focused:{state:'success',description:'3 of 3 passed'},
      e2e:{state:'success'},defaultBranch:'main',orders:new Set(),trailers:new Set()};
    const res=evaluateMerge(ctx);
    assert.equal(res.merge,false);assert.equal(res.dispatchE2e,false);assert.equal(res.ready,null);
    if(baseRef!==target) {r.pr.base.ref=baseRef;assert.equal((await r.work()).action,'none');}
  }
  assert.equal(r.posts.length,0);
});
test('exact A37 trial launches three independent slots and needs twelve real device legs at one head',async()=>{
  const r=fixture();
  await r.work();await r.work();
  assert.equal(r.posts.length,3);
  for(const [i,p] of r.posts.entries())assert.deepEqual(p,{ref:'main',inputs:{sha:id(4),pr:'124',tests,
    chain:'p'+(i+1)+'.500.x',runners:'none',devices:'both',modes:'both',suite:true,journey:'none',shard_offset:'0'}});
  for(const i of [3,1,2])r.finish(i);
  await r.work();await r.work();
  assert.equal(r.posts.length,3);
  assert.equal(r.statuses[id(4)][0].description,'3 of 3 passed');
  assert.equal(r.statuses[id(4)][0].state,'success');
  assert.ok(!r.statuses[id(4)].some(s=>s.context.startsWith('stacked-focused/')));
  r.pr.base.ref=integration;
  assert.equal(await confirmed(r.pr,tests,r.statuses[id(4)],r.request),null);
});
test('a stale selector, base, draft or Ready between planning and launch starts nothing',async()=>{
  for (const mutate of [r=>r.refs[target]=id(0),r=>r.open.push(r.trial(5)),r=>r.pr.body+=' ',
    r=>r.comments.push({body:'Ready · Head: '+id(4)+'\nAgent: '+agent})]) {
    const r=fixture();let count=0;
    r.io.board=async()=>{if(++count===2)mutate(r);return r.board;};
    await assert.rejects(r.work());assert.equal(r.posts.length,0);
  }
});
test('incomplete, skipped, mixed, duplicated or repeated native jobs cannot produce a winner',async()=>{
  for(const change of [r=>r.jobs[501].jobs.pop(),r=>r.jobs[501].jobs[3].steps[0].conclusion='skipped',
    r=>r.runs[502].head_sha=id(1),r=>r.runs[501].run_attempt=2,r=>r.jobs[501].jobs[3].run_id=502,
    r=>r.jobs[501].jobs[3].run_attempt=2,r=>r.jobs[501].jobs[2].conclusion='cancelled',
    r=>r.jobs[501].jobs[3].name=r.jobs[501].jobs[4].name,r=>r.runs[502].display_title='browser-device',
    r=>r.runs[502].repository={...repo,id:1},r=>r.runs[503].actor={login:'other'}]) {
    const r=fixture();await r.work();[1,2,3].forEach(i=>r.finish(i));change(r);await r.work();
    assert.ok(!r.statuses[id(4)].some(s=>s.context===FOCUSED && s.state==='success'),String(change));
    assert.equal(r.posts.length,3);
  }
});
test('early red is preserved, a follow-up waits for all old slots and needs three fresh attempts',async()=>{
  const r=fixture(),selected=trialSelection(r.pr,selection(r.pr,tests),spec37);
  await r.work();r.finish(2,true);await r.work();
  assert.equal(r.statuses[id(4)][0].state,'failure');
  assert.equal(await trialFinished(selected,r.request),false);
  r.finish(3);r.next();await assert.rejects(r.work(),/earlier experiment/);
  assert.equal(r.posts.length,3);
  r.pr.head.sha=id(4);r.finish(1);r.pr.head.sha=id(55);
  assert.equal(await trialFinished(selected,r.request),true);
  await r.work();assert.equal(r.posts.length,6);
  assert.ok(r.posts.slice(3).every(p=>p.inputs.sha===id(55) && p.inputs.chain.endsWith('.501.x')));
  assert.equal(r.statuses[id(4)].find(s=>s.context===FOCUSED).state,'failure');
});
const yaml=name=>readFileSync(new URL('../../../.github/workflows/'+name+'.yml',import.meta.url),'utf8');
test('actual receipt scripts preserve experiment identity, shape and failure with four device jobs per trial',()=>{
  const text=yaml('browser-device');
  const execute=(label,extra={})=>{
    const source=text.split(label)[1].split('        run: |\n')[1].split('\n');
    const script=source.slice(0,source.findIndex(l=>l && !l.startsWith('          '))).map(l=>l.slice(10)).join('\n');
    return spawnSync('bash',['-eo','pipefail','-c','gh() { printf "%s\\n" "$*"; }\n'+script],{encoding:'utf8',env:{
      ...process.env,PR:'124',SHA:id(4),URL:url(501),CHAIN:'p1.500.x',TESTS:tests,STATUS_CONTEXT:FOCUSED,
      SHAPE:'both/both/none/none/true/0',GITHUB_REF:'refs/heads/main',GITHUB_RUN_ATTEMPT:'1',
      PLAN:'success',DEVICE:'success',RESULT:'success',...extra}});
  };
  const start='Mark the run as started',end='Post the result on the PR';
  for(const label of [start,end]){
    const s=execute(label);assert.equal(s.status,0,s.stderr);
    assert.ok(s.stdout.includes('context='+FOCUSED+'/124/500/1') && s.stdout.includes('description='+hash));
  }
  assert.match(execute(end,{DEVICE:'failure'}).stdout,/state=failure/);
  assert.notEqual(execute(start,{SHAPE:'phone/day/none/none/true/0'}).status,0);
  assert.notEqual(execute(start,{CHAIN:'p2.500.xx'}).status,0);
  assert.match(text,/max-parallel: .*endsWith\(inputs.chain, '\.x'\).*startsWith\(inputs.chain, 'p1\.'\) && 2 \|\| 1/);
  assert.match(text,/fail-fast: false/);
  assert.match(yaml('gate'),/startsWith\(github.event.pull_request.head.ref, 'exp\/'\) && github.event.repository.default_branch/);
  for(const name of ['ready-label','e2e-check-label'])assert.ok(yaml(name).includes("!startsWith(github.event.pull_request.head.ref, 'exp/')"));
  assert.match(yaml('pr-gate'), /^        run: node --test scripts\/ci\/test\/\*\.mjs$/m);
});

test('addition, deletion, rename and dependency rows reflect every actual changed blob',async()=>{
  const old='app/browser/old.kt',name='app/browser/new.kt';
  const renamed=()=>{
    const r=fixture(1,[[name,id(9)]]);
    r.before.tree[0].path=old;
    r.files[0].status='renamed';r.files[0].previous_filename=old;return r;
  };
  const added=fixture(1,[[name,id(9)]]);
  added.before.tree=[];added.files[0].status='added';
  const deleted=fixture(3,[[old,id(9)]]);
  deleted.after.tree=[];deleted.files[0].sha=deleted.before.tree[0].sha;deleted.files[0].status='removed';
  for(const r of [added,deleted,renamed()])assert.deepEqual((await r.gate()).failures,[]);
  for(const change of [
    r=>r.before.tree[0].path=r.files[0].previous_filename='.github/workflows/gate.yml',
    r=>r.before.tree[0].path=r.files[0].previous_filename='app/browser/build.gradle',
    r=>r.after.tree[0].path=r.files[0].filename='app/browser/package.json',
    r=>r.after.tree[0].path=r.files[0].filename='NEXT.md',
    r=>r.files[0].previous_filename=name,r=>r.files[0].status='added',
    r=>r.after.tree[0].mode='100755',
    r=>r.files.push(r.files[0]),r=>r.files[0].sha=id(17),
  ]){const r=renamed();change(r);assert.ok((await r.gate()).failures.length,String(change));}
  const gradle=fixture(3,[['app/browser/build.gradle.kts',id(8)]]);
  assert.ok((await gradle.gate()).failures.length);
  gradle.files[0].patch='+implementation("org.example:library:1")';
  assert.ok((await gradle.gate()).failures.length);
  gradle.files[0].patch='+// a diagnostic note';
  assert.deepEqual((await gradle.gate()).failures,[]);
});

test('a later main retains the exact v1 reservation, while mixed controller and child revisions stay uncredited',async()=>{
  for(const change of [null,r=>r.runs[500].head_sha=id(91),r=>r.runs[500].run_attempt=2,
      r=>r.runs[500].event='push',r=>r.runs[500].head_branch='other',r=>r.runs[500].actor={login:'owner'},
      r=>r.runs[500].path='.github/workflows/gate.yml',r=>r.runs[500].id=501,
      r=>r.runs[500].status='queued',r=>r.runs[500].repository={...repo,id:5}]){
    const r=fixture(2,x2);await r.work();
    const v1Selection=createHash('sha256').update(JSON.stringify([122,id(2),focus,tests])).digest('hex');
    const key=createHash('sha256').update(JSON.stringify(['A37-FIRST-v1','2',parent,v1Selection])).digest('hex');
    assert.ok(r.statuses[id(2)].some(s=>s.description==='parallel 122 500 '+key));
    r.refs.main=id(91);r.io.controller=600;
    if(change)change(r);
    for(const k of [1,2,3])r.finish(k);
    await r.work();await r.work();
    assert.equal(r.posts.length,3);
    assert.equal(r.statuses[id(2)].some(s=>s.context===FOCUSED && s.state==='success'),!change);
  }
});

test('earlier protected paths, modes or unverifiable dependency evidence never disappear in a later delta',async()=>{
  for(const change of [r=>r.after.tree[0].path='scripts/ci/gate.mjs',r=>r.after.tree[0].mode='100755',
    r=>r.after.tree[0].path='app/browser/build.gradle',r=>r.after.truncated=true,
    r=>r.commit.message+='\nAgent: '+agent,r=>r.commit.parents[0].sha=id(55)]) {
    const r=fixture();r.next();change(r);
    assert.ok((await r.gate()).failures.length,String(change));
  }
  const r=fixture(3,[['app/browser/build.gradle',id(8)]]);
  r.files[0].patch='+// comment';
  const prior=structuredClone(r.files);
  r.next();
  const read=(method,path,b)=>path.includes('/compare/')?
    {base_commit:{sha:parent},merge_base_commit:{sha:parent},status:'ahead',behind_by:0,files:prior}:r.request(method,path,b);
  const check=()=>experimentGate(r.pr,r.ctx(),read,r.io.list);
  assert.deepEqual((await check()).failures,[]);
  prior[0].patch='+implementation("test:bad:2")';
  assert.ok((await check()).failures.length);
});

test('every earlier generation needs its own terminal slots, including a grandparent',async()=>{
  const r=fixture(4);
  await r.work();for(const k of [1,2,3])r.finish(k,k===3);
  r.next();r.io.controller=600;await r.work();
  const previous=r.pr.head.sha;
  r.runs[600]={...r.runs[500],id:600};
  for(const k of [1,2,3]) {
    const run=610+k;
    const event={context:FOCUSED+'/124/600/'+k,target_url:url(run),description:hash};
    r.put(previous,{...event,state:'pending'});r.put(previous,{...event,state:'failure'});
    r.runs[run]={...r.runs[502],id:run,conclusion:'failure',display_title:'focus-124-'+previous+'-p'+k+'.600.x'};
  }
  const t=structuredClone(r.trees[id(56)]);t.sha=id(65);
  t.tree[0].sha=id(66);r.files[0].sha=id(66);
  r.trees[t.sha]=t;
  r.commits[id(67)]={...r.commit,sha:id(67),tree:{sha:t.sha},parents:[{sha:previous}]};
  r.pr.head.sha=id(67);r.pr.commits++;r.refs[r.pr.head.ref]=id(67);r.io.controller=700;
  r.runs[501].status='in_progress';
  await assert.rejects(r.work(),/earlier experiment/);
  assert.equal(r.posts.length,6);
  r.runs[501].status='completed';
  await r.work();assert.equal(r.posts.length,9);
  assert.ok(r.posts.slice(6).every(x=>x.inputs.sha===id(67) && x.inputs.chain.endsWith('.700.x')));
});


test('a newly added file may not change its executable bit in a later candidate',async()=>{
  const r=fixture(1,[['walk/probe.mjs',id(199)]]);
  r.board.A37.scope=['walk/**'];r.files[0].status='added';r.before.tree=[];r.next();
  assert.deepEqual((await r.gate()).failures,[]);
  r.trees[id(56)].tree[0].mode='100755';
  assert.ok((await r.gate()).failures.length);
});
test('a terminal child without a matching trusted launch claim cannot free the next head',async()=>{
  const r=fixture();
  await r.work();[1,2,3].forEach(k=>r.finish(k));
  const prior=trialSelection(r.pr,selection(r.pr,tests),spec37);
  assert.equal(await trialFinished(prior,r.request),true);
  r.statuses[id(4)]=r.statuses[id(4)].filter(s=>s.context!==FOCUSED+'/124/500/2'||s.target_url!==url(500));
  assert.equal(await trialFinished(prior,r.request),false);
  r.next();await assert.rejects(r.work(),/earlier experiment/);
});
test('any open board task gets the same trial route, with its own reservation tag',async()=>{
  const r=fixture(2,files4,'A40');
  assert.deepEqual((await r.gate()).failures,[]);
  await r.work();
  assert.equal(r.posts.length,3);
  const v1Selection=createHash('sha256').update(JSON.stringify([122,id(2),focus,tests])).digest('hex');
  const key=createHash('sha256').update(JSON.stringify(['EXPERIMENT-v1/A40','2',parent,v1Selection])).digest('hex');
  assert.ok(r.statuses[id(2)].some(s=>s.description==='parallel 122 500 '+key));
  const same=createHash('sha256').update(JSON.stringify(['A37-FIRST-v1','2',parent,v1Selection])).digest('hex');
  assert.ok(!r.statuses[id(2)].some(s=>s.description==='parallel 122 500 '+same));
});
test('a task PR stacked on another task PR may host trials too',async()=>{
  const r=fixture(2,files4,'A40');
  r.lower.base={repo,ref:'task/A39-demo',sha:id(9)};
  r.open.push({user,state:'open',draft:false,labels:[],body,number:81,title:'A39 Lower',
    head:{repo,ref:'task/A39-demo',sha:id(9)},base:{repo,ref:integration,sha:id(0)}});
  assert.deepEqual((await r.gate()).failures,[]);
  r.open.pop();
  assert.ok((await r.gate()).failures.length);
});
test('at most four trials per task and eight in the repository',async()=>{
  const r=fixture(1);
  for(const i of [1,2,3,4])r.open.push({...r.trial(i),number:200+i,title:'A40 Experiment '+i+' Example',
    head:{repo,ref:'exp/A40-'+i,sha:id(40+i)}});
  assert.equal(PER_TASK,4);assert.equal(PER_REPO,8);
  assert.deepEqual((await r.gate()).failures,[]);
  r.open.push({...r.trial(1),number:301,title:'A41 Experiment 1 Example',head:{repo,ref:'exp/A41-1',sha:id(61)}});
  assert.ok((await r.gate()).failures.length);
  const q=fixture(1);
  q.open.push({...q.trial(1),number:302,title:'A40 Experiment 1 Example',head:{repo,ref:'exp/A40-01',sha:id(62)}});
  assert.ok((await q.gate()).failures.length);
});
test('a bare wildcard Scope, another task\'s base or a mismatched task line never admits a trial',async()=>{
  for(const scope of [['**'],['/**/'],['*'],[' ']]){
    const r=fixture();r.board.A37.scope=scope;
    assert.ok((await r.gate()).failures.length,JSON.stringify(scope));
  }
  const ok=fixture();ok.board.A37.scope=['app/**'];
  assert.deepEqual((await ok.gate()).failures,[]);
  const r=fixture(2);
  r.board.A40={repo:'lemma-android',scope:['app/browser/**'],dependencies:[],lane:'roadmap'};
  r.pr.head.ref='exp/A40-2';r.pr.title='A40 Experiment 2 Example';r.pr.body=body.replace('Task: A37','Task: A40');
  r.refs['exp/A40-2']=r.pr.head.sha;
  assert.ok((await r.gate()).failures.length);
  const m=fixture(2,files4,'A40');m.pr.body=body;
  assert.ok((await m.gate()).failures.length);
});
test('the trial selector is read by the launcher\'s own parser, so a gate pass always launches',async()=>{
  const variants=[
    focus.replace('Focused tests: ','Focused tests: `').replace('Instrumentation#','Instrumentation`#'),
    focus+',',focus.replace('Focused tests: ','Focused tests:'),
  ];
  for(const line of variants){
    const r=fixture(2,files4,'A40');
    for(const p of r.open)p.body=p.body.replace(focus,line);
    assert.deepEqual((await r.gate()).failures,[],line);
    await r.work();
    assert.equal(r.posts.length,3,line);
    assert.equal(r.posts[0].inputs.tests,tests,line);
  }
  const bad=fixture(2,files4,'A40');
  for(const p of bad.open)p.body=p.body.replace(focus,focus+', Foo*');
  assert.ok((await bad.gate()).failures.length);
});
