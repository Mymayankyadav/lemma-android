// Run with the Personal emulator fixture only. Frames live in memory and never enter a report.
import assert from 'node:assert/strict';
import {execFile,spawnSync} from 'node:child_process';
import {resolve} from 'node:path';
import {fileURLToPath} from 'node:url';
import {promisify} from 'node:util';
import {setTimeout as delay} from 'node:timers/promises';
import {adbPath} from './adb.mjs';

export function assertBar(frame) {
  assert(frame.length >= 16, 'Missing frame');
  const w = frame.readUInt32LE(), h = frame.readUInt32LE(4), format = frame.readUInt32LE(8);
  const offset = frame.length - 4*w*h;
  assert(w && h && [1,2].includes(format) && [12,16].includes(offset), 'Unexpected screen format');
  // Exclude system navigation and outside edges. A uniform field through the bar area is a blank frame.
  let min = 255, max = 0, low = 0, high = 0;
  for (let y = Math.floor(h*.72); y < h*.94; y += 2) {
    for (let x = Math.floor(w*.08); x < w*.92; x += 2) {
      const i = offset + 4*(y*w + x);
      const sample = (frame[i]+frame[i+1]+frame[i+2])/3;
      min = Math.min(min,sample);
      max = Math.max(max,sample);
      low += sample < 130;
      high += sample >= 130;
    }
  }
  assert(max - min > 65 && low > 4 && high > 4, 'The lower display area lost its contrast');
}

export function control(xml, pattern) {
  const item = (xml.match(/<node\b[^>]*>/g) ?? []).find(node => pattern.test(node));
  const bounds = item?.match(/bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"/)?.slice(1).map(Number);
  if (!bounds) return;
  const [left,top,right,bottom] = bounds;
  if (right <= left || bottom <= top) return;
  return {x:Math.floor((left+right)/2), y:Math.floor((top+bottom)/2), top};
}

export async function run(serial = process.env.ANDROID_SERIAL) {
  assert(/^emulator-\d+$/.test(serial), 'Use the disposable emulator');
  const prefix = ['-s',serial], options = {timeout:30_000,maxBuffer:40_000_000};
  const shell = (...args) => {
    const result = spawnSync(adbPath(),[...prefix,'shell',...args.map(String)], options);
    assert(result.status===0, 'Device operation failed');
    return result.stdout.toString();
  };
  assert.equal(shell('getprop','ro.kernel.qemu').trim(),'1');
  const host = 'io.github.mymayankyadav.lemma', app = host+'.canary';
  const main = host+'.MainActivity', page = host+'.browser.BrowserActivity';
  const port = Number(process.env.WALK_PORT || 8765);
  assert(Number.isInteger(port) && port>0 && port<65536);
  const xml = () => shell('uiautomator','dump','/dev/tty');
  const front = name => shell('dumpsys','activity','activities').split('\n').some(line =>
    /(?:mResumedActivity|topResumedActivity|ResumedActivity)[:=]/.test(line) && line.includes(name));
  async function until(check, reason) {
    const end = Date.now() + 20_000;
    do {
      const result = check();
      if (result) return result;
      await delay(30);
    } while (Date.now()<end);
    throw new Error(reason);
  }
  const foreground = name => until(() => front(name),'Unexpected foreground window');
  const button = /content-desc="10\.0\.2\.2, \d+ pages? open"/;
  const address = /:id\/browser_address"|content-desc="(?:Edit address|Search or enter address|[^"]*10\.0\.2\.2[^"]*)"/i;
  const box = label => until(() => control(xml(),label),'Control missing');
  const capture = async () => {
    const result = await promisify(execFile)(adbPath(),[...prefix,'exec-out','screencap'],{...options,encoding:'buffer'});
    assertBar(result.stdout);
  };
  async function watch(operation,name) {
    const moving = promisify(execFile)(adbPath(),[...prefix,'shell','input',...operation.map(String)],options);
    await Promise.all([capture(),moving]);
    await capture();
    await foreground(name);
  }
  const density = Number([...shell('wm','density').matchAll(/density:\s*(\d+)/gi)].at(-1)?.[1])/160;
  assert(density>0,'Missing display density');
  const height = Number([...shell('wm','size').matchAll(/\d+x(\d+)/gi)].at(-1)?.[1]);
  assert(height>0,'Missing display height');
  await foreground(main);
  shell('am','start','-W','-n',app+'/'+host+'.browser.BrowserEntrance','-a','android.intent.action.VIEW',
    '-d',"'http://10.0.2.2:"+port+"/running.html'");
  await foreground(page);
  const start = await until(() => /Started (\d+)/.exec(xml())?.[1], 'Fixture not ready');
  const bar = await box(address);
  const y = bar.top+Math.round(6*density);
  const drag = (dp,ms) => ['swipe',bar.x,y,bar.x,Math.min(height-3,y+Math.round(dp*density)),ms];
  shell('input',...drag(30,320));
  await delay(500);
  assert(front(page),'A short pull changed windows');
  const down = drag(90,125);
  await watch(down,main);
  const seat = await box(button);
  const tap = ['tap',seat.x,seat.y];
  await watch(tap,page);
  // Keep coordinates from the first settled pair. A fresh accessibility dump between taps would add an idle wait.
  for (let i=0; i<10; i++) {
    await watch(down,main);
    await watch(tap,page);
  }
  await delay(600);
  assert(front(page),'A stale callback changed the final window');
  assert(xml().includes('Started '+start),'The original session restarted');
  console.log('A61_FLIGHT_DEVICE_PASS');
}
if (process.argv[1] && resolve(process.argv[1])===fileURLToPath(import.meta.url)) await run();
