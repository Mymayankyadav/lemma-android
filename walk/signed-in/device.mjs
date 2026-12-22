// The emulator as the walk uses it: adb, what is on screen, taps by view id or accessibility name, and the app's page.
import {execFileSync} from 'node:child_process';
import {setTimeout as delay} from 'node:timers/promises';
import {adbPath} from '../adb.mjs';
import {parseDump} from '../screens/findings.mjs';
import {Stop, stop} from './lib.mjs';

export const label = node => (node.text || node['content-desc'] || '').trim();
/** One argument for the device's shell. */
export const quote = value => `'${String(value).replaceAll("'", "'\\''")}'`;

/**
 * Whether a control's name is the wanted one. "A|B" is either; a leading "~" is part of the name instead of all of it.
 * Case never matters. Screens are found by these names and by view ids, never by position.
 */
export function named(name, wanted) {
  const have = String(name).trim().toLowerCase();
  return have !== '' && String(wanted).toLowerCase().split('|').some(text => text.startsWith('~') ? have.includes(text.slice(1)) : have === text);
}
/** The control with that view id or name: the smallest, so the control itself and not a group that repeats its name. */
export function find(nodes, {id, name}) {
  const area = node => (node.box[2] - node.box[0]) * (node.box[3] - node.box[1]);
  const seen = nodes.filter(node => node.box && area(node) > 0);
  const byId = id && seen.filter(node => id.split('|').some(one => (node['resource-id'] ?? '').endsWith(`:id/${one}`)));
  const list = byId?.length ? byId : name ? seen.filter(node => named(node.text ?? '', name) || named(node['content-desc'] ?? '', name)) : [];
  return list.sort((a, b) => area(a) - area(b))[0] ?? null;
}

export function device(serial, {devtoolsPort = 9333} = {}) {
  const adb = (args, {binary = false, timeout = 60_000, input} = {}) => execFileSync(adbPath(), ['-s', serial, ...args],
    {encoding: binary ? 'buffer' : 'utf8', timeout, input, maxBuffer: 256 * 1024 * 1024, stdio: [input === undefined ? 'ignore' : 'pipe', 'pipe', 'pipe']});
  const sh = (command, options) => adb(['shell', command], options).trim();
  const quiet = command => { try { return sh(command); } catch { return ''; } };
  const dump = () => {
    try { sh('uiautomator dump /sdcard/lemma-walk.xml'); return sh('cat /sdcard/lemma-walk.xml'); } catch { return ''; }
  };
  const nodes = () => parseDump(dump());
  const key = code => sh(`input keyevent ${code}`);
  const tapBox = ([x1, y1, x2, y2]) => sh(`input tap ${Math.round((x1 + x2) / 2)} ${Math.round((y1 + y2) / 2)}`);
  const say = wanted => wanted.id && wanted.name ? `"${wanted.name}" (${wanted.id})` : wanted.name ? `"${wanted.name}"` : `the view ${wanted.id}`;

  /** Wait until a control is on screen. The error names what was there instead. */
  async function see(wanted, timeout = 20_000) {
    const until = Date.now() + timeout;
    let last = [];
    do {
      last = nodes();
      const node = find(last, wanted);
      if (node) return node;
      await delay(700);
    } while (Date.now() < until);
    throw new Error(`${say(wanted)} did not show within ${timeout / 1000} s; on screen: ${[...new Set(last.map(label).filter(Boolean))].slice(0, 25).join(' | ') || 'nothing readable'}`);
  }
  async function tap(wanted, timeout) {
    tapBox((await see(wanted, timeout)).box);
    await delay(900);
  }
  /** Swipe up inside the largest scrolling area until the control is there. */
  async function scrollTo(wanted, swipes = 10) {
    for (let turn = 0; turn <= swipes; turn += 1) {
      const all = nodes();
      const node = find(all, wanted);
      if (node) return node;
      const area = all.filter(one => one.scrollable === 'true' && one.box)
        .sort((a, b) => (b.box[2] - b.box[0]) * (b.box[3] - b.box[1]) - (a.box[2] - a.box[0]) * (a.box[3] - a.box[1]))[0]?.box ?? [0, 600, 1080, 2000];
      const x = Math.round((area[0] + area[2]) / 2), height = area[3] - area[1];
      sh(`input swipe ${x} ${Math.round(area[1] + height * 0.75)} ${x} ${Math.round(area[1] + height * 0.35)} 400`);
      await delay(800);
    }
    throw new Error(`${say(wanted)} is not on this screen, also after ${swipes} swipes`);
  }

  // The app's own page, over the WebView's DevTools (the debug build allows it).
  let page = null;
  async function findPage(pkg) {
    const pid = quiet(`pidof ${pkg}`).split(/\s+/)[0];
    if (!pid) return null;
    adb(['forward', `tcp:${devtoolsPort}`, `localabstract:webview_devtools_remote_${pid}`]);
    const list = await (await fetch(`http://127.0.0.1:${devtoolsPort}/json/list`, {signal: AbortSignal.timeout(4_000)})).json();
    return list.find(item => item.type === 'page' && item.url.startsWith('https://localhost/') && item.webSocketDebuggerUrl) ?? null;
  }
  async function evaluate(pkg, expression, timeout = 15_000) {
    page ??= await findPage(pkg);
    if (!page) throw new Error('the app\'s page is not there yet');
    const socket = new WebSocket(`ws://127.0.0.1:${devtoolsPort}${new URL(page.webSocketDebuggerUrl).pathname}`);
    let timer;
    try {
      return await new Promise((resolve, reject) => {
        const gone = why => { page = null; reject(new Error(why)); };
        timer = setTimeout(() => gone('the app\'s page did not answer'), timeout);
        socket.addEventListener('open', () => socket.send(JSON.stringify({id: 1, method: 'Runtime.evaluate',
          params: {expression, returnByValue: true, awaitPromise: true}})));
        socket.addEventListener('error', () => gone('the app\'s page could not be reached'));
        socket.addEventListener('close', () => gone('the app\'s page went away'));
        socket.addEventListener('message', ({data}) => {
          const reply = JSON.parse(data);
          if (reply.id !== 1) return;
          if (reply.result?.exceptionDetails) reject(new Error(`in the page: ${reply.result.exceptionDetails.exception?.description?.split('\n')[0] ?? 'an error'}`));
          else resolve(reply.result?.result?.value);
        });
      });
    } finally { clearTimeout(timer); socket.close(); }
  }
  /** Evaluate until the answer is true-ish; returns it. */
  async function until(pkg, expression, what, timeout = 60_000) {
    const end = Date.now() + timeout;
    let last = '';
    while (Date.now() < end) {
      try { const value = await evaluate(pkg, expression); if (value) return value; last = ''; } catch (error) { last = ` (${error.message})`; }
      await delay(1_000);
    }
    throw new Error(`${what} did not happen within ${timeout / 1000} s${last}`);
  }

  const front = () => /(?:topResumedActivity|ResumedActivity)[=:]\s*ActivityRecord\{\S+ \S+ (\S+)/.exec(quiet('dumpsys activity activities'))?.[1] ?? '';
  async function waitFront(part, timeout = 60_000) {
    const end = Date.now() + timeout;
    while (Date.now() < end) { if (front().includes(part)) return; await delay(700); }
    throw new Error(`${part} did not come to the front within ${timeout / 1000} s (in front: ${front() || 'nothing'})`);
  }
  return {serial, adb, sh, quiet, dump, nodes, key, tapBox, see, tap, scrollTo, evaluate, until, front, waitFront,
    forget: () => { page = null; }, shot: () => adb(['exec-out', 'screencap', '-p'], {binary: true})};
}

/** Root on the emulator. Only a throwaway image allows it, which is the point: a real phone stops the walk here. */
export async function asRoot(d) {
  if (!/^(ranchu|goldfish)$/.test(d.quiet('getprop ro.hardware'))) stop('this is not an emulator. The walk changes trust and network settings and never runs on a real phone.');
  if (d.sh('id -u') === '0') return;
  try { d.adb(['root']); } catch (error) { stop(`adb root was refused: ${String(error.stderr ?? error.message).trim()}`); }
  for (let turn = 0; turn < 40; turn += 1) {
    await delay(1_000);
    if (d.quiet('id -u') === '0') return;
  }
  stop('adb did not come back as root. Use an image without the Play Store (system-images;android-35;default;x86_64).');
}
export {Stop};
