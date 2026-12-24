// Run against a disposable, unlocked Canary emulator on Today with the new look enabled for the walk.
// No change to app settings, no on-disk view tree, and no captured frame in a failure report.
import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {resolve} from 'node:path';
import {fileURLToPath} from 'node:url';
import {setTimeout as delay} from 'node:timers/promises';
import {adbPath} from './adb.mjs';
import {checkTask} from './one-app.mjs';

export function sample(xml) {
  const start = /Started (\d+)/.exec(xml)?.[1];
  const seconds = Number(/Seconds (\d+)/.exec(xml)?.[1]);
  const scroll = Number(/Scroll (\d+)/.exec(xml)?.[1]);
  if (!start || !Number.isFinite(seconds) || !(scroll > 40) || !xml.includes('red green blue')) return null;
  return {start, seconds, scroll};
}

export function checkReturn(before, after) {
  assert(before && after, 'Missing clock, scroll or three-word draft');
  assert(before.start === after.start, 'The tab reloaded');
  assert(after.seconds >= before.seconds + 10, 'Page clock did not advance');
  assert(Math.abs(after.scroll - before.scroll) <= 2, 'Scroll position changed');
}

// adb screencap without -p uses a 12- or 16-byte header and RGBA_8888 on the test images.
export function noProbe(frame) {
  assert(frame.length >= 16, 'Missing device frame');
  const w = frame.readUInt32LE(), h = frame.readUInt32LE(4), format = frame.readUInt32LE(8);
  const header = frame.length - 4 * w * h;
  assert(w && h && [1,2].includes(format) && [12,16].includes(header), 'Unexpected raw display format');
  let matching = 0;
  for (let i = header; i < frame.length; i += 4) {
    if (Math.abs(frame[i] - 251) < 4 && Math.abs(frame[i+1] - 23) < 4 && Math.abs(frame[i+2] - 237) < 4) matching++;
  }
  assert.equal(matching, 0, 'Protected colour reached the display capture');
}

export async function run(serial = process.env.ANDROID_SERIAL) {
  assert(/^emulator-\d+$/.test(serial), 'Use a disposable emulator');
  const adb = (...args) => {
    const result = spawnSync(adbPath(), ['-s',serial,...args], {timeout:30_000,maxBuffer:40_000_000});
    assert(result.status === 0, 'Device operation failed');
    return result.stdout;
  };
  const shell = (...args) => adb('shell', ...args.map(String)).toString();
  assert.equal(shell('getprop','ro.kernel.qemu').trim(), '1');
  const host = 'io.github.mymayankyadav.lemma';
  const app = host + '.canary';
  const main = host + '.MainActivity';
  const browser = host + '.browser.BrowserActivity';
  const privateWindow = 'org.lemma.browser.shell.PrivateWindowActivity';
  const port = Number(process.env.WALK_PORT || 8765);
  assert(Number.isInteger(port) && port > 0 && port < 65536);
  const fixture = 'http://10.0.2.2:' + port + '/running.html';
  const xml = () => shell('uiautomator','dump','/dev/tty');
  const stack = () => shell('dumpsys','activity','activities');
  const recents = () => shell('dumpsys','activity','recents');
  const capture = () => noProbe(adb('exec-out','screencap'));
  async function until(check, reason) {
    const deadline = Date.now() + 30_000;
    do {
      const result = check();
      if (result) return result;
      await delay(250);
    } while (Date.now() < deadline);
    throw new Error(reason);
  }
  const foreground = name => until(() => stack().split('\n').some(line =>
    /(?:mResumedActivity|topResumedActivity|ResumedActivity)[:=]/.test(line) && line.includes(name)), 'Missing window');
  async function tap(pattern) {
    const box = await until(() => (xml().match(/<node\b[^>]*>/g) ?? []).find(node => pattern.test(node))
      ?.match(/bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"/)?.slice(1).map(Number), 'Missing visible control');
    shell('input','tap',(box[0]+box[2])>>1,(box[1]+box[3])>>1);
  }
  const menu = () => tap(/:id\/browser_menu"|(?:text|content-desc)="Menu"/);
  const aside = async () => {
    await menu();
    await tap(/(?:text|content-desc)="Put it aside"/i);
    await foreground(main);
  };
  const open = () => shell('am','start','-W','-n',app+'/'+host+'.browser.BrowserEntrance',
    '-a','android.intent.action.VIEW','-d',"'"+fixture+"'");
  const launch = () => shell('am','start','-W','-n',app+'/'+main,'-a','android.intent.action.MAIN',
    '-c','android.intent.category.LAUNCHER');
  const button = /content-desc="10\.0\.2\.2, \d+ pages? open"/;
  launch();
  await foreground(main);
  open();
  await foreground(browser);
  await until(() => xml().includes('Started '), 'Fixture did not open');
  await tap(/class="android.widget.EditText"[^>]*content-desc="Field notes|class="android.widget.EditText"[^>]*package="[^"]+"/);
  shell('input','text','red%sgreen%sblue');
  if (/mInputShown=true/.test(shell('dumpsys','input_method'))) shell('input','keyevent','BACK');
  const [w,h] = [...shell('wm','size').matchAll(/(\d+)x(\d+)/g)].at(-1).slice(1).map(Number);
  shell('input','swipe',w>>1,Math.round(h*.73),w>>1,Math.round(h*.36),690);
  const before = await until(() => sample(xml()), 'Draft or scrolled position missing');
  await aside();
  checkTask(stack(),recents());
  await delay(10_000);
  await tap(button);
  await foreground(browser);
  checkReturn(before,await until(() => sample(xml()),'State lost on return'));
  await aside();
  shell('input','keyevent','HOME');
  shell('am','kill',app);
  await until(() => !shell('pidof',app).trim(), 'Android retained the process');
  launch();
  await foreground(main);
  await tap(button);
  await foreground(browser);
  await until(() => xml().includes('Started '), 'The restored page did not load');
  await menu();
  await tap(/(?:text|content-desc)="New private tab"/i);
  await foreground(privateWindow);
  await tap(/:id\/browser_address"|(?:text|content-desc)="Search or enter address"/i);
  shell('input','text',"'"+fixture+"#probe'");
  shell('input','keyevent','ENTER');
  await until(() => xml().includes('Started '), 'Private colour fixture was unavailable');
  capture();
  await aside();
  capture();
  await until(() => xml().includes('Private pages, locked'), 'Private did not lock on exit');
  shell('input','keyevent','APP_SWITCH');
  await delay(600);
  capture();
  console.log('A61_RUNNING_DEVICE_PASS');
}
if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) await run();
