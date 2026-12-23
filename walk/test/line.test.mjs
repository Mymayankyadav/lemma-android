import assert from 'node:assert/strict';
import {mkdtempSync, readFileSync, rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import test from 'node:test';
import {deflateSync} from 'node:zlib';
import {catalogueProblems, expectedRows, plan, select} from '../screens/catalogue.mjs';
import {findLine, lineBoxes, lineCapture, lineChromeFindings, lineProblems, switches, walkLine} from '../screens/line.mjs';
import {runScreens} from '../screens/pass.mjs';

const doc = JSON.parse(readFileSync(new URL('../screens.json', import.meta.url)));
const line = doc.screens.filter(e => e.line);
const page = line.find(e => e.id === 'line-421');
const unsafe = line.find(e => e.id === 'line-458');
const pkg = 'io.github.mymayankyadav.lemma.canary';
const on = '<map><boolean name="line_look" value="true"/><boolean value="true" name="v12_look"/></map>';
const wait = async () => {};
const xml = `<hierarchy><node package="${pkg}" class="android.view.ViewGroup" bounds="[0,0][780,1688]">
  <node package="${pkg}" class="org.mozilla.geckoview.GeckoView" bounds="[0,88][780,1424]">
    <node package="${pkg}" class="android.widget.TextView" text="WALK-ARTICLE-OK" bounds="[30,112][470,184]"/>
    <node package="${pkg}" class="android.widget.Button" text="Page menu" bounds="[20,205][110,252]"/>
  </node>
  <node package="${pkg}" class="android.widget.Button" resource-id="${pkg}:id/browser_menu" clickable="true"
    text="" content-desc="Page menu" bounds="[676,1481][772,1577]"/>
  <node package="com.android.systemui" class="android.widget.TextView" text="system text" bounds="[0,0][300,88]"/>
</node></hierarchy>`;

function image(w,h) {
  const chunk = (name, body) => {
    const size = Buffer.alloc(4);
    size.writeUInt32BE(body.length);
    return Buffer.concat([size,Buffer.from(name),body,Buffer.alloc(4)]);
  };
  const head = Buffer.alloc(13);
  head.writeUInt32BE(w);
  head.writeUInt32BE(h,4);
  head[8]=8; head[9]=2;
  const data = Buffer.alloc((3*w+1)*h);
  for (let y=0; y<h; y++) data.fill(y%255,y*(3*w+1)+1,(y+1)*(3*w+1));
  return Buffer.concat([Buffer.from('89504e470d0a1a0a','hex'),chunk('IHDR',head),chunk('IDAT',deflateSync(data)),chunk('IEND',Buffer.alloc(0))]);
}

function fake() {
  const calls = [], settings = new Map();
  return {
    calls, settings, pkg, app:{views:0}, fixture:{origin:'http://10.0.2.2:8765'},
    fill(s){return s.replace('{origin}',this.fixture.origin);},
    openInBrowser(s){calls.push(s);},
    waitForApp:wait, ensureMain:wait, waitForResumed:wait, stopReason:() => null,
    evaluate:async expression => {calls.push(expression);return true;},
    resumedActivity:() => pkg + '/io.github.mymayankyadav.lemma.browser.BrowserActivity',
    dump:() => xml, screen:() => ({dpi:320}), adb:() => image(780,1688),
    sh(...args) {
      calls.push(args.join(' '));
      if (args[0] === 'run-as') return on;
      if (args[0] === 'getprop') return '1';
      if (args[0] === 'wm' && args.length === 2) return args[1] === 'size'
        ? 'Physical size: 1080x2400\nOverride size: 1000x2000' : 'Physical density: 420\nOverride density: 409';
      if (args[0] === 'settings') {
        if (args[1] === 'get') return settings.get(args[3]) ?? '1.25';
        settings.set(args[3],args[4]);
      }
      return '';
    },
  };
}

test('each Line run covers a distinct id and uses the walk fixtures only', () => {
  assert.deepEqual(catalogueProblems(doc),[]);
  assert.equal(line.length,149);
  assert.equal(new Set(line.map(e => e.line.screen)).size,149);
  for (const entry of line) {
    assert.deepEqual(lineProblems(entry),[]);
    if (entry.unreached) assert.ok(entry.kind && !entry.open);
    else assert.ok(entry.line.shows.length && entry.open);
  }
  const jobs = plan({scope:'browser',devices:'both',modes:'both',filter:'line-*'});
  assert.equal(jobs.length,4);
  const rows = expectedRows(doc,jobs);
  assert.equal(rows.length,2*(149+147));
  assert.deepEqual(select(doc,{part:'browser',device:'phone',filter:'line-421'}),[page]);
  for (const item of [{...page,open:{view:'https://external.example/'}},
     {...page,line:{...page.line,screen:'../../42'}},{...page,line:{...page.line,do:['second:http://external.example/']}},
     {...page,line:{...page.line,do:['write:two words']}},{...page,line:{...page.line,shows:[]}}]) {
    assert.ok(lineProblems(item).length);
  }
});

test('two independent native switches are required', () => {
  assert.equal(switches(on),true);
  for (const bad of [on.replace('v12_look','old'),on.replace('line_look','old'),on.replace('true','false'),'']) {
    assert.equal(switches(bad),false);
  }
});

test('a website cannot impersonate a toolbar control or add its payload to the observed boxes', () => {
  assert.deepEqual(findLine(xml,'Page menu').box,[676,1481,772,1577]);
  assert.equal(findLine(xml,'Page menu',true).box[0],20);
  const boxes = lineBoxes(xml,'421','phone','day',1);
  assert.equal(boxes.boxes.length,2);
  assert.deepEqual(boxes.size,[390,844]);
  assert.equal(boxes.boxes[1].y,740.5);
  assert.equal(boxes.boxes[1].w,48);
  assert.doesNotMatch(JSON.stringify(boxes),/WALK-ARTICLE-OK|system text/);
  assert.throws(() => lineBoxes(xml.replace('clickable="true"','password="true"'),'421','phone','night',1),/protected/);
});

test('actual pass records the switch failure without capturing old chrome and preserves static reasons',async () => {
  const w = fake();
  w.evaluate = async expression => !expression.includes('data-line');
  w.adb = () => assert.fail('no capture');
  const rows = await runScreens(w,{doc,entries:[unsafe],device:'phone',mode:'day',out:''});
  assert.equal(rows[0].reason,unsafe.unreached);
  const failed = [];
  await walkLine(w,[page],{device:'phone',mode:'day'},(_,r) => failed.push(r),wait);
  assert.equal(failed[0].status,'unreached');
  assert.match(failed[0].reason,/Beta and Line/);
  assert.ok(w.calls.includes('wm size 1000x2000') && w.calls.includes('wm density 409'));
  assert.deepEqual([...w.settings.values()],Array(4).fill('1.25'));
});

test('day and night write separate raw phone and tablet captures and observations',async t => {
  const out = mkdtempSync(join(tmpdir(),'walk-line-'));
  t.after(() => rmSync(out,{recursive:true,force:true}));
  for (const device of ['phone','tablet']) {
    const size = device==='tablet' ? [2360,1640] : [780,1688];
    const png = image(...size);
    for (const mode of ['day','night']) {
      const w = fake(); w.adb=()=>png;
      const result = [];
      await walkLine(w,[page],{device,mode,out},(_,r)=>result.push(r),wait);
      assert.equal(result[0].status,'reached',result[0].reason);
      assert.deepEqual(readFileSync(join(out,result[0].png)),png);
      const stem = mode==='night' ? '421-night' : '421';
      assert.equal(result[0].png,'line/'+device+'/captures/'+stem+'.png');
      assert.equal(result[0].boxes,'line/'+device+'/observed/'+stem+'.json');
      const geometry = JSON.parse(readFileSync(join(out,result[0].boxes)));
      assert.equal(geometry.mode,mode);
      assert.deepEqual(geometry.size,size.map(v=>v/2));
      assert.ok(w.calls.some(s=>s.includes("set('flags','lineLook')")));
      assert.ok(w.calls.includes('wm density 320'));
    }
  }
});

test('wrong activity, size, site and missing UI all prevent a candidate file',async () => {
  const args = {device:'tablet',mode:'day',out:''};
  const capture = w => lineCapture(w,page,args,wait);
  await assert.rejects(capture({...fake(),resumedActivity:()=> 'external/BrowserActivity'}),/different window/);
  await assert.rejects(capture(fake()),/dimensions/);
  await assert.rejects(capture({...fake(),fixture:{origin:'http://10.0.2.2.evil:8765'}}),/fixture/);
  await assert.rejects(capture({...fake(),dump:()=>'<hierarchy/>'}),/Expected controls/);
  const w = fake(); w.sh=()=> '0';
  const results=[];
  await walkLine(w,[page],args,(_,r)=>results.push(r),wait);
  assert.match(results[0].reason,/disposable/);
});

test('a gesture targets native chrome before a sheet can qualify for capture',async t => {
  const out = mkdtempSync(join(tmpdir(),'line-menu-'));
  t.after(()=>rmSync(out,{recursive:true,force:true}));
  const w = fake();
  let tapped = false;
  w.tapBox = box => { assert.deepEqual(box,[676,1481,772,1577]); tapped=true; };
  w.dump = () => !tapped ? xml : xml.replace('text="" content-desc="Page menu"', 'text="This page" content-desc="Find on this page"');
  const item = line.find(e=>e.id==='line-427');
  const result = await lineCapture(w,item,{out,device:'phone',mode:'day'},wait);
  assert.equal(result.png,'line/phone/captures/427.png');
  assert.ok(tapped);
});

test('Line detects a second native bar and the old launch strip without trusting site controls', () => {
  const press = (id, words, top) => '<node package="' + pkg + '" class="android.widget.Button" ' +
    'resource-id="' + pkg + ':id/' + id + '" text="' + words + '" clickable="true" ' +
    'bounds="[20,' + top + '][200,' + (top + 96) + ']"/>';
  const check = dump => lineChromeFindings(lineBoxes(dump,'421','phone','day',1).boxes);
  const second = press('browser_menu', 'Page menu', 104);
  const legacy = press('browser_omnibox_pill', 'Address', 208);
  const watch = press('watch', 'Watch with Claude', 310);
  const drive = press('drive', 'Let Claude drive', 310);
  assert.deepEqual(check(xml),[]);
  const beforePageLabel = xml.indexOf('    <node');
  assert.ok(beforePageLabel > 0);
  assert.deepEqual(check(xml.slice(0,beforePageLabel) + second + legacy + watch + drive + xml.slice(beforePageLabel)),[]);
  const outside = nodes => xml.replace('</hierarchy>', nodes + '</hierarchy>');
  assert.deepEqual(check(outside(watch + press('drive', 'Let Claude drive', 430))),[]);
  assert.deepEqual(check(outside(second + legacy + watch + drive)),[{rule:'line-browser-chrome',count:3,examples:[
    'browser_menu occurs 2 times', 'Previous address bar visible', 'Previous Watch and Drive launch strip visible',
  ]}]);
});
