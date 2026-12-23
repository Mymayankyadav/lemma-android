// Whole-screen measurements on the phone walk's disposable Canary emulator.
import {mkdirSync, writeFileSync} from 'node:fs';
import {join} from 'node:path';
import {setTimeout as delay} from 'node:timers/promises';
import {nativeFindings, parseDump, systemBars} from './findings.mjs';
import {flatness} from './png.mjs';

const app = 'io.github.mymayankyadav.lemma.canary';
const dimensions = {phone: [780, 1688], tablet: [2360, 1640]};
const fixture = /^\{origin\}\/(?:[a-z0-9-]+\.html|slow\?ms=[0-9]+)(?:\?walk=[a-z0-9-]+)?$/;
const name = /^[a-z0-9]+(?:-[a-z0-9]+)*$/;
const validSelector = s => typeof s === 'string' && s.length > 0 && s.length < 180;
const labels = node => [node.text, node['content-desc']].filter(Boolean).map(s => s.trim().toLowerCase());
const instruction = /^(tap|hold|read|reveal|page|select|write|pause|key|second|drag):(.+)$/;
const fail = text => { throw new Error(text); };

export function lineProblems(item) {
  const id = String(item.id).slice(5);
  const spec = item.line;
  if (item.area !== 'browser' || !String(item.id).startsWith('line-') || !name.test(id) || spec?.screen !== id) {
    return ['line screen needs a matching browser id'];
  }
  if (item.unreached !== undefined) return Object.keys(spec).length === 1 ? [] : ['unreached line screen has actions'];
  const open = item.open ?? {};
  const url = open.view ?? open.peek;
  if (!fixture.test(url) || Object.keys(open).some(k => !['view', 'peek', 'mode'].includes(k)) ||
      (open.view && open.peek)) return ['line screen needs one walk fixture'];
  if (Object.keys(spec).some(k => !['screen', 'do', 'shows', 'large'].includes(k)) ||
      (spec.large !== undefined && spec.large !== true)) return ['invalid line field'];
  if (!Array.isArray(spec.shows) || !spec.shows.length || !spec.shows.every(validSelector)) return ['line screen needs a visible result'];
  if (!Array.isArray(spec.do) || spec.do.some(step => {
    const [, verb, value] = instruction.exec(step) ?? [];
    if (typeof step !== 'string' || !verb || !validSelector(value)) return true;
    if (verb === 'pause') return !/^\d{1,5}$/.test(value) || +value > 15000;
    if (verb === 'key') return !['4', '66', '3'].includes(value);
    if (verb === 'write') return !/^[a-zA-Z0-9]{1,35}$/.test(value);
    if (verb === 'second') return !fixture.test(value);
    return false;
  })) return ['invalid line action'];
  return [];
}

function matches(n, target) {
  if (target.startsWith('#')) return n['resource-id']?.endsWith(':id/' + target.slice(1));
  if (target === '@field') return n.class === 'android.widget.EditText' && n.focused === 'true';
  if (target === '@closeAll') return labels(n).some(s => /^close all [0-9]+ pages$/.test(s));
  if (target === '@pages') return labels(n).some(s => /^\d+ pages? open$/.test(s));
  if (target === '@long') return labels(n).some(s => s.includes('varnholt lantern'));
  return labels(n).some(label => target.startsWith('~') ? label.includes(target.slice(1).toLowerCase()) : label === target.toLowerCase());
}

const visible = n => n.box[2] > n.box[0] && n.box[3] > n.box[1] && n.package === app;
const views = xml => parseDump(xml).filter(visible);
const bySize = (a, b) => (a.box[2] - a.box[0]) * (a.box[3] - a.box[1]) - (b.box[2] - b.box[0]) * (b.box[3] - b.box[1]);
export function findLine(xml, target, page = false) {
  return views(xml).filter(n => n.web === page && matches(n, target)).sort(bySize)[0];
}

/** Report the bounds that Android exposed. No reference masks or target geometry are imported. */
export function lineBoxes(xml, screen, device, mode, fontScale) {
  const boxes = [];
  const [width, height] = dimensions[device];
  for (const n of views(xml)) {
    if (n.password === 'true') fail('A protected field is present');
    const id = n['resource-id']?.split(':id/')[1];
    const site = /WebView$|GeckoView$/.test(n.class);
    if (n.web && !site) continue;
    const text = n.text?.trim(), description = n['content-desc']?.trim();
    if (!site && !id && !text && !description && n.clickable !== 'true') continue;
    const [left, top, right, bottom] = n.box;
    boxes.push({name: site ? 'fixture' : description || text || id || n.class, id,
      kind: site ? 'site' : text ? 'words' : 'control',
      x: left / 2, y: top / 2, w: (right - left) / 2, h: (bottom - top) / 2,
      class: n.class, clickable: n.clickable === 'true', ...(text && !site ? {text} : {})});
  }
  if (!boxes.some(box => box.kind !== 'site')) fail('No native controls were measured');
  return {screen, device, mode, size: [width / 2, height / 2], dpi: 320, fontScale, source: 'uiautomator', boxes};
}

export function switches(xml) {
  const keys = new Set([...xml.matchAll(/<boolean\b[^>]*>/g)].filter(([t]) => /\bvalue="true"/.test(t)).map(([tag]) => /\bname="([^"]+)"/.exec(tag)?.[1]));
  return keys.has('v12_look') && keys.has('line_look');
}

function kit(w) {
  try { return switches(w.sh('run-as', app, 'cat', 'shared_prefs/lemma.browser.chrome.xml')); }
  catch { return false; }
}

async function enable(w, wait) {
  await w.ensureMain();
  await w.waitForApp(90_000);
  if (!await w.evaluate("location.origin === 'https://localhost' && sessionStorage.getItem('lemma.demo') === '1'")) {
    await w.restoreApp();
  }
  const target = await w.evaluate(`(() => {
    if (location.origin !== 'https://localhost' || sessionStorage.getItem('lemma.demo') !== '1') return false;
    const next = new URL(location.href);
    next.searchParams.set('flags','lineLook');
    localStorage.setItem('lemma.v7.beta-testing', '1');
    setTimeout(() => location.replace(next.href), 50);
    return true;
  })()`);
  if (!target) fail('The synthetic workspace did not open');
  await wait(1500);
  await w.waitForApp(90_000);
  for (let i = 0; i < 12; i++) {
    const on = await w.evaluate(`location.origin === 'https://localhost' &&
      localStorage.getItem('lemma.v7.beta-testing') === '1' &&
      document.documentElement.hasAttribute('data-line')`);
    if (on && kit(w)) return;
    await wait(500);
  }
  fail('Beta and Line did not reach both the demo web app and browser. Use the test web build with flag overrides.');
}

function configure(w, device, undo) {
  if (w.pkg !== app || !['ro.kernel.qemu', 'ro.boot.qemu'].some(p => w.sh('getprop', p).trim() === '1')) {
    fail('Whole-screen captures need a disposable Canary emulator');
  }
  const [width, height] = dimensions[device];
  const oldSize = w.sh('wm', 'size'), oldDpi = w.sh('wm', 'density');
  const natural = /Physical size: (\d+)x(\d+)/.exec(oldSize);
  if (!natural) fail('Unknown panel size');
  const upright = (+natural[1] > +natural[2]) === (width > height);
  const resize = (key, target, previous) => {
    undo.push(() => w.sh('wm', key, previous || 'reset'));
    w.sh('wm', key, target);
  };
  resize('size', upright ? width + 'x' + height : height + 'x' + width, /Override size: (\d+x\d+)/.exec(oldSize)?.[1]);
  resize('density', '320', /Override density: (\d+)/.exec(oldDpi)?.[1]);
  for (const key of ['window_animation_scale', 'transition_animation_scale', 'animator_duration_scale', 'font_scale']) {
    const group = key === 'font_scale' ? 'system' : 'global';
    const value = w.sh('settings', 'get', group, key).trim();
    undo.push(() => value === 'null' ? w.sh('settings', 'delete', group, key) : w.sh('settings', 'put', group, key, value));
    w.sh('settings', 'put', group, key, key === 'font_scale' ? '1.0' : '0');
  }
  if (w.screen().dpi !== 320) fail('The emulator refused 320 dpi');
}

async function gesture(w, step, wait) {
  const [, verb, arg] = instruction.exec(step);
  if (verb === 'pause') return wait(+arg);
  if (verb === 'key') w.key(+arg);
  else if (verb === 'second') {
    w.openInBrowser(w.fill(arg));
    w.app.views++;
    await w.waitForResumed('BrowserActivity', 20000);
    await wait(1800);
  } else if (verb === 'write') {
    if (!findLine(w.dump(), '@field')) fail('The expected editor has no focus');
    w.sh('input', 'text', arg);
  } else {
    let n;
    for (let i = 0; i < (verb === 'reveal' ? 6 : 3); i++) {
      const xml = w.dump();
      n = findLine(xml, arg, ['page', 'select'].includes(verb));
      if (n) break;
      if (verb === 'reveal') {
        const list = views(xml).filter(node => !node.web && node.scrollable === 'true').sort(bySize)[0];
        if (!list) break;
        const [x,y,r,b] = list.box, mid = String(Math.round((x+r)/2));
        w.sh('input','swipe',mid,String(Math.round(.2*y+.8*b)),mid,String(Math.round(.8*y+.2*b)),'320');
      }
      await wait(400);
    }
    if (!n) fail('Control not found for ' + step);
    if (verb === 'read') return;
    if (['hold','select','drag'].includes(verb)) {
      const center = v => [0,1].map(i => String(Math.round((v.box[i]+v.box[i+2])/2)));
      const start = center(n);
      const dest = verb === 'drag' ? findLine(w.dump(), '~walk · images') : n;
      if (!dest) fail('There is no second tile to drop onto');
      w.sh('input', verb === 'drag' ? 'draganddrop' : 'swipe', ...start, ...center(dest), '1150');
    } else w.tapBox(n.box);
  }
  await wait(550);
}

export async function lineCapture(w, item, {device, mode, out}, wait = delay) {
  if (lineProblems(item).length || item.unreached) fail('Invalid capture recipe');
  const spec = item.line;
  const origin = w.fixture.origin;
  if (!/^http:\/\/(?:10\.0\.2\.2|127\.0\.0\.1|localhost):[0-9]+$/.test(origin)) fail('Only the walk fixture is allowed');
  const url = w.fill(item.open.view ?? item.open.peek);
  if (new URL(url).origin !== origin) fail('Wrong fixture origin');
  const mini = item.open.peek !== undefined;
  if (mini) {
    await enable(w, wait);
    await w.peek(url, item.open.mode);
  } else {
    // B29 admits at most 24 tabs. This account-free walk uses its own tab controls to
    // leave room for the next batch. Only the disposable walk emulator reaches here.
    if (w.app.views >= 15) {
      w.openInBrowser(origin + '/index.html', {clear: true});
      await w.waitForResumed('BrowserActivity', 20000);
      await wait(1200);
      for (const step of ['tap:#browser_tabs', 'tap:Pages', 'reveal:@closeAll']) await gesture(w,step,wait);
      w.app.views = 0;
    }
    w.openInBrowser(url, {clear: true});
    await w.waitForResumed('BrowserActivity', 20000);
    w.app.views++;
  }
  await wait(item.settle ?? 1800);
  for (const step of spec.do) await gesture(w,step,wait);
  const expected = spec.shows;
  let xml, missing;
  for (let i = 0; i < 4; i++) {
    xml = w.dump();
    missing = expected.filter(s => !findLine(xml, s.replace(/^site:/,''), s.startsWith('site:')));
    if (!missing.length) break;
    await wait(500);
  }
  if (missing.length) fail('Expected controls absent: ' + missing.join(', '));
  if (!kit(w)) fail('The browser lost its test switches');
  const owner = w.resumedActivity();
  if (!owner.includes(app + '/') || !owner.includes(mini ? 'MainActivity' : 'BrowserActivity')) fail('A different window is showing');
  const png = w.adb(['exec-out','screencap','-p'], {binary:true});
  const [width, height] = dimensions[device];
  if (png.length < 24 || png.readUInt32BE(16) !== width || png.readUInt32BE(20) !== height) fail('Wrong raw screenshot dimensions');
  const flat = flatness(png);
  if (flat.blank) fail('The screenshot was blank or protected');
  if (w.resumedActivity() !== owner) fail('The foreground window changed during capture');
  const geometry = lineBoxes(xml, spec.screen, device, mode, spec.large ? 2 : 1);
  const dir = join(out, 'line', device);
  for (const sub of ['captures','observed']) mkdirSync(join(dir,sub),{recursive:true});
  const stem = spec.screen + (mode === 'night' ? '-night' : '');
  const image = 'captures/' + stem + '.png', json = 'observed/' + stem + '.json';
  writeFileSync(join(dir, json), JSON.stringify(geometry) + '\n');
  writeFileSync(join(dir, image), png);
  const prefix = 'line/' + device + '/';
  const findings = nativeFindings(xml,{screen:{width,height,dpi:320}, bars:systemBars(w.sh('dumpsys','window')), blank:flat,pkg:app});
  findings.push(...lineChromeFindings(geometry.boxes));
  return {status:'reached', shot:'ok', png:prefix + image, boxes:prefix + json, findings};
}

// Only native controls on the browser's own window. Never count an article's buttons or a site label.
export function lineChromeFindings(boxes) {
  const controls = boxes.filter(box => box.kind !== 'site' && box.clickable);
  const problems = [];
  for (const id of ['browser_menu', 'browser_omnibox', 'browser_tabs']) {
    const matches = controls.filter(box => box.id === id);
    if (matches.length > 1) problems.push(id + ' occurs ' + matches.length + ' times');
  }
  if (controls.some(box => box.id === 'browser_omnibox_pill')) problems.push('Previous address bar visible');
  const button = (box, words) => (box.text || box.name).toLowerCase() === words;
  if (controls.some(watch => button(watch, 'watch with claude') &&
    controls.some(drive => button(drive, 'let claude drive') &&
      Math.max(watch.y, drive.y) < Math.min(watch.y + watch.h, drive.y + drive.h)))) {
    problems.push('Previous Watch and Drive launch strip visible');
  }
  return problems.length ? [{rule:'line-browser-chrome',count:problems.length,examples:problems}] : [];
}

export async function walkLine(w, entries, options, report, wait = delay) {
  const undo = [];
  let issue, ready = false, font = 1;
  try {
    for (const item of entries) {
      const stop = w.stopReason();
      if (item.unreached) { report(item, {status:'unreached',kind:item.kind,reason:item.unreached}); continue; }
      if (stop) { report(item, {status:'unreached',kind:stop,reason:'The emulator or its time budget ended'}); continue; }
      if (!ready && !issue) {
        try {
          configure(w, options.device, undo);
          await wait(1500);
          await enable(w,wait);
          ready = true;
        } catch (e) { issue = e.message; }
      }
      if (issue) { report(item, {status:'unreached',kind:'needs',reason:issue}); continue; }
      try {
        const scale = item.line.large ? 2 : 1;
        if (font !== scale) {
          w.sh('settings','put','system','font_scale',String(scale));
          await wait(1700);
          font = scale;
        }
        if (+w.sh('settings','get','system','font_scale') !== scale) fail('Unexpected font scale');
        if (!kit(w)) await enable(w,wait);
        const result = await lineCapture(w,item,options,wait);
        report(item,result);
      } catch (e) {
        report(item,{status:'unreached',kind:'failed',reason:e.message.slice(0,250)});
      } finally {
        if (item.open.peek && !w.stopReason()) { w.key(4); await wait(700); }
      }
    }
  } finally {
    const failures = [];
    for (const restore of undo.reverse()) {
      try { restore(); } catch { failures.push('Could not restore emulator configuration'); }
    }
    if (failures.length) fail(failures[0]);
  }
}
