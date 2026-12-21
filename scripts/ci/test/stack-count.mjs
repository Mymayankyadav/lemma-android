// SPDX-License-Identifier: MPL-2.0
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
const repo = { full_name:'Mymayankyadav/lemma-android', id:1479538925 };
process.env.GITHUB_REPOSITORY = repo.full_name;
const { stackSelection, landingSelection, effectiveFiles } = await import('../stack-count.mjs');
const { confirmed, selection, reservation, launch, inspect } = await import('../parallel-focused.mjs');
const { evaluateGate } = await import('../gate.mjs');
const { evaluateMerge } = await import('../approve.mjs');
const { parseFocused, handle } = await import('../focused.mjs');
const id = i => i.toString(16).padStart(40,'0');
const uid = n => 'https://github.com/' + repo.full_name + '/actions/runs/' + n;
const tests = 'Upper,Detail';
const digest = createHash('sha256').update(tests).digest('hex');
const select = p => selection(p,parseFocused(p.body)?.tests);
const user = { id:69465219,login:'Mymayankyadav' };
const parent = { user,number:82,state:'open',head:{ repo,ref:'task/A37',sha:id(1) },
  base:{repo,ref:'integration/lemma-android',sha:id(2)} };
const upper = { user,number:81,state:'open',head:{ repo,ref:'task/A36',sha:id(3) },
  base:{...parent.head},body:'Task: A36 · Agent: chat-912454#wnmf\nFocused tests: Upper, Detail',
  draft:false,labels:[],title:'A36 task',changed_files:2 };
function commit(sha, tree, ...parents) {
  return { sha:id(sha),tree:{sha:id(tree)},parents:parents.map(p=>({sha:id(p)})) };
}
const bot = { login:'github-actions[bot]' };
function file(name,sha) {
  return {filename:name,status:'added',sha:id(sha),patch:'@@ -0,0 +1 @@\n+line'};
}
function tree(n,files) {
  return { sha:id(n),truncated:false,tree:files.map(f=>({path:f.filename,type:'blob',mode:'100644',sha:f.sha})) };
}
async function fixture() {
  const lower = structuredClone(parent), pr=structuredClone(upper);
  const selected=stackSelection(pr,select(pr),lower);
  const raw=[file('A37/Source.kt',10),file('A36/Own.kt',11)];
  const data={
    original:commit(1,20,2),squash:commit(4,20,2),tested:commit(3,21,1),merge:commit(5,21,4,3),fork:commit(2,22),
    prior:tree(20,raw.slice(0,1)),final:tree(21,raw),initial:tree(22,[]),
    comparison:{ base_commit:{sha:id(1)},merge_base_commit:{sha:id(1)},status:'ahead',
      behind_by:0,ahead_by:1,files:[{...raw[1]}] },
    landing:{ base_commit:{sha:id(4)},merge_base_commit:{sha:id(2)} },
  };
  const rows=[],runs={},posts=[];
  const put=body=>rows.unshift({id:rows.length+1,creator:bot,...body});
  const post=async (method,path,body)=>{
    assert.equal(method,'POST');
    if(path.endsWith('/statuses/'+id(3)))put(body);
    else {assert.ok(path.endsWith('/actions/workflows/browser-device.yml/dispatches'));posts.push(body.inputs);}
  };
  const read=async (method,path)=>{
    assert.equal(method,'GET');
    const key=path.slice(('/repos/'+repo.full_name).length);
    if (key === '/pulls/82') return lower;
    if (key === '/compare/'+id(1)+'...'+id(3)+'?per_page=1') return data.comparison;
    if (key === '/compare/'+id(4)+'...'+id(3)+'?per_page=1') return data.landing;
    for (const [n,k] of [[1,'original'],[2,'fork'],[3,'tested'],[4,'squash'],[5,'merge']])
      if(key==='/git/commits/'+id(n))return data[k];
    for(const [n,k] of [[20,'prior'],[21,'final'],[22,'initial']])
      if(key==='/git/trees/'+id(n)+'?recursive=1')return data[k];
    if(key.startsWith('/actions/runs/'))return runs[key.split('/').at(-1)];
    throw Error('unexpected read '+key);
  };
  await launch(selected,[], 'main',100,post);
  const batch=reservation(rows,selected);
  const finish=(n,pass=true)=>{
    const base={context:'browser-device-focused/81/100/'+n,target_url:uid(100+n),description:digest};
    put({...base,state:'pending'});put({...base,state:pass?'success':'failure'});
    runs[100+n]={id:100+n,repository:repo,actor:bot,workflow_id:455331072,
      path:'.github/workflows/browser-device.yml',event:'workflow_dispatch',head_branch:'main',
      run_attempt:1,status:'completed',conclusion:pass?'success':'failure',
      display_title:'focus-81-'+id(3)+'-p'+n+'.100'};
  };
  const retarget=()=>{
    lower.state='closed';lower.merged=true;lower.merge_commit_sha=id(4);
    pr.base={repo,ref:'integration/lemma-android',sha:id(4)};
    pr.mergeable=true;pr.merge_commit_sha=id(5);
  };
  const proof=()=>landingSelection(pr,select(pr),rows,read);
  const promote=()=>confirmed(pr,tests,rows,read);
  const effective=()=>effectiveFiles(pr,raw,rows,read);
  return {pr,lower,data,raw,rows,posts,post,read,put,batch,finish,retarget,proof,promote,effective,selected};
}
async function green(){
  const r=await fixture();
  for (const n of [3,1,2])r.finish(n);
  const aggregate=await inspect(r.batch,r.rows,r.read);
  assert.equal(aggregate.state,'success');r.put(aggregate);r.retarget();return r;
}
test('three disjoint child slots use only the upper task and no extra slot after coalesced wakes',async()=>{
  const r=await fixture();
  assert.equal(r.posts.length,3);
  assert.deepEqual(r.posts.map(x=>x.chain).sort(),['p1.100','p2.100','p3.100']);
  assert.ok(r.posts.every(x=>x.tests===tests&&x.sha===upper.head.sha&&x.devices==='both'&&x.modes==='both'));
  await launch(r.selected,r.rows.slice(),'main',200,r.post);
  assert.equal(r.posts.length,3);
  r.finish(1);r.finish(2);r.retarget();
  assert.equal(await r.promote(),null);
  r.finish(3,false);assert.equal((await inspect(r.batch,r.rows,r.read)).state,'failure');
  assert.equal(await r.promote(),null);
});
test('the PR still cannot land on another task, even with focused success',async()=>{
  const r=await fixture();
  for(const n of [1,2,3])r.finish(n);
  const focused=await inspect(r.batch,r.rows,r.read);
  assert.equal(focused.state,'success');
  const decision=evaluateMerge({pr:{...upper,baseRef:'task/A37',headSha:upper.head.sha,labels:['ready']},
    defaultBranch:'main',repo:repo.full_name,board:{A36:{lane:'roadmap',repo:'lemma-android'}},
    comments:[],checks:{gate:'success','pr-gate':'success'},orders:new Set(),trailers:new Set(),focused});
  assert.equal(decision.merge,false);assert.equal(decision.dispatchE2e,false);
});
test('identical tested tree, ordered parents, lower squash, PR and literal line allow exactly one reuse',async()=>{
  const r=await green();
  assert.equal((await r.proof()).key,r.selected.key);
  assert.equal((await r.promote()).description,'3 of 3 passed');
  r.pr.body+='\nNew prose';assert.equal((await r.promote()).state,'success');
  await launch(await r.proof(),r.rows.slice(),'main',300,r.post);assert.equal(r.posts.length,3);
});
test('a literal edit starts three fresh slots despite identical expanded tests, preserving earlier failures',async()=>{
  const r=await green();
  r.pr.body=r.pr.body.replace('Upper, Detail','Upper,Detail');
  assert.equal(await r.promote(),null);
  await launch(await r.proof(),r.rows.slice(),'main',300,r.post);assert.equal(r.posts.length,6);
  assert.deepEqual((await r.effective()).map(f=>f.filename),['A36/Own.kt']);
});
test('an edit followed by a revert before evaluation invalidates the old receipt',async()=>{
  const r=await green();r.put({context:'focused-line-changed/81',state:'success',description:'changed'});
  assert.equal(await r.promote(),null);
  assert.equal(reservation(r.rows,await r.proof()).changed,true);
});
test('invalid or foreign open lower cannot create stack-bound reservations',()=>{
  for (const modify of [
    x=>x.state='closed',x=>x.head.sha=id(90),x=>x.head.ref='task/other',x=>x.number=81,
    x=>x.head.repo={...repo,id:3},x=>x.base.repo={...repo,full_name:'foreign/repo'},
  ]){const p=structuredClone(parent);modify(p);assert.throws(()=>stackSelection(upper,select(upper),p));}
});
test('changed or ambiguous evidence never promotes a stack receipt to integration',async()=>{
  for(const mutate of [
    r=>r.lower.user.id=0,r=>r.pr.user.login='other',r=>r.pr.mergeable=false,r=>r.pr.mergeable=null,r=>r.pr.base.sha=id(6),
    r=>r.pr.head.sha=id(6),r=>r.pr.number=80,r=>r.pr.head.repo={...repo,id:0},
    r=>r.pr.body+=' ',r=>r.pr.body+='\nFocused tests: Upper,Detail',
    r=>r.data.merge.parents.reverse(),r=>r.data.merge.parents.push({sha:id(8)}),
    r=>r.data.merge.tree.sha=id(90),r=>r.data.tested.tree.sha=id(90),
    r=>r.lower.head.sha=id(6),r=>r.lower.state='open',r=>r.lower.merged=false,
    r=>r.lower.base.ref='main',r=>r.lower.merge_commit_sha=id(6),
    r=>r.data.squash.tree.sha=id(90),r=>r.data.squash.parents=[],
    r=>r.data.comparison.behind_by=1,r=>r.data.comparison.merge_base_commit.sha=id(50),
    r=>r.data.comparison.status='diverged',r=>r.rows.pop(),
    r=>r.rows.at(-1).creator={login:'other'},r=>r.rows.at(-1).description+=' ',
    r=>r.rows.at(-1).target_url=uid(3),r=>r.rows.push({...r.rows.at(-1)}),
  ]){
    const r=await green();mutate(r);assert.equal(await r.promote(),null,String(mutate));
  }
});
test('complete raw scope is narrowed only by identical inherited blobs and modes',async()=>{
  const r=await green();
  const effective=await r.effective();assert.deepEqual(effective,[r.raw[1]]);
  const ctx={board:{A36:{lane:'roadmap',repo:'lemma-android',scope:['A36/**']}},
    number:81,title:upper.title,body:upper.body,files:r.raw};
  assert.deepEqual(evaluateGate(ctx).failures.map(f=>f.rule),['TASK-SCOPE']);
  assert.deepEqual(evaluateGate({...ctx,effective}).failures,[]);
  r.pr.state='closed';r.pr.merged=true;r.data.merge.parents.pop();
  assert.deepEqual(await r.effective(),effective);
  r.data.merge.parents.push({sha:id(7)});assert.equal(await r.effective(),null);
});
test('incomplete lists, renames, symlinks, modes, dependency changes and protected paths give no exemption',async()=>{
  for (const mutate of [
    r=>r.raw.pop(),r=>r.pr.changed_files++,r=>r.raw[0].filename='.github/workflows/gate.yml',
    r=>r.raw[0].previous_filename='ci/gate.json',r=>r.raw[0].filename='package-lock.json',
  ]) {
    const r=await green();mutate(r);assert.equal(await r.effective(),null,String(mutate));
  }
  for (const mutate of [
    r=>r.data.prior.tree[0].mode='100755',r=>r.data.prior.tree[0].sha=id(99),
    r=>r.data.final.tree[0].mode='120000',r=>r.data.final.truncated=true,
    r=>r.data.final.tree.push(r.data.final.tree[0]),r=>r.data.final.tree.push({path:'other',type:'blob',mode:'100644',sha:id(9)}),
    r=>r.data.comparison.files=[],r=>r.raw[0].sha=id(60),r=>r.data.comparison.files[0].sha=id(65),
    r=>r.data.comparison.files[0].status='removed',r=>r.data.comparison.files[0].previous_filename='another',
    r=>r.raw[0].filename='A36/Own.kt',r=>r.data.initial.tree.push(r.data.final.tree[0]),
  ]){
    const r=await green();mutate(r);await assert.rejects(r.effective(),/Stack proof/,String(mutate));
  }
});

test('real coordinator starts three stacked slots and after a clean retarget reuses those exact results',async()=>{
  const r=await fixture();
  r.rows.length=0;r.posts.length=0;r.pr.changed_files=1;
  r.lower.body='Focused tests: Lower';
  const io={
    controller:100,states:async()=>({gate:'success'}),
    list:async path=>path.endsWith('/files')?[r.raw[1]]:[r.pr,r.lower],
    request:async(method,path,body)=>{
      if(method==='POST')return r.post(method,path,body);
      if(path.endsWith('/pulls/81'))return structuredClone(r.pr);
      if(path==='/repos/'+repo.full_name)return {default_branch:'main'};
      if(path.includes('/statuses?'))return r.rows.slice();
      return r.read(method,path);
    },
  };
  assert.equal((await handle(81,io)).action,'focused');
  assert.deepEqual(r.posts.map(x=>x.tests),[tests,tests,tests]);
  r.finish(1);r.finish(3);assert.equal((await handle(81,io)).action,'none');
  r.finish(2);assert.equal((await handle(81,io)).action,'none');
  r.retarget();
  assert.equal((await handle(81,io)).action,'none');assert.equal(r.posts.length,3);
  assert.equal((await r.promote()).state,'success');
  // A non-identical GitHub test merge requires a fresh set. No whole run.
  r.data.merge.tree.sha=id(50);io.controller=200;
  assert.equal((await handle(81,io)).action,'focused');
  assert.deepEqual(r.posts.slice(3).map(x=>x.chain),['p1.200','p2.200','p3.200']);
});

test('stack coordinator rechecks the actual lower before posting launch and fails closed on a moved parent',async()=>{
  const r=await fixture();
  r.rows.length=0;r.posts.length=0;r.pr.changed_files=1;
  r.lower.body='Focused tests: Lower';
  const io={
    controller:100,states:async()=>({gate:'success'}),
    list:async path=>path.endsWith('/files')?[r.raw[1]]:[r.pr,r.lower],
    request:async(method,path)=>{
      assert.equal(method,'GET');
      if(path.endsWith('/pulls/81'))return structuredClone(r.pr);
      if(path.endsWith('/pulls/82'))return {...r.lower,head:{...r.lower.head,sha:id(19)}};
      if(path==='/repos/'+repo.full_name)return {default_branch:'main'};
      if(path.includes('/statuses?'))return r.rows.slice();
      throw Error('unexpected '+path);
    },
  };
  await assert.rejects(handle(81,io),/missing or changed lower PR/);
  assert.equal(r.rows.length,0);assert.equal(r.posts.length,0);
});
