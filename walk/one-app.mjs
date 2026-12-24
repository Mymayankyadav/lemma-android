// A61. Run only on a disposable Canary emulator with Private locking enabled and the walk fixture server available.
// The activity list and accessibility tree stay in memory. Neither may be included in diagnostics.
import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {resolve} from 'node:path';
import {fileURLToPath} from 'node:url';
import {setTimeout as delay} from 'node:timers/promises';
import {adbPath} from './adb.mjs';

const host = 'io.github.mymayankyadav.lemma';
const app = host + '.canary';
const main = host + '.MainActivity';
const browser = host + '.browser.BrowserActivity';
const entrance = host + '.LemmaEntrance';
const privateWindow = 'org.lemma.browser.shell.PrivateWindowActivity';

export function checkTask(activities, recents, withPrivate = false) {
  const rows = activities.split('\n').filter(line => /\bHist\s*#\d+:\s+ActivityRecord\{/.test(line) && line.includes(app + '/'));
  const task = rows.map(line => /\bt(\d+)\b/.exec(line)?.[1]);
  assert(task.length && task.every(id => id && id === task[0]), 'Every Lemma window must belong to one task');
  for (const name of [main, browser, ...(withPrivate ? [privateWindow] : [])]) {
    assert(rows.filter(line => line.includes(app + '/' + name + ' ')).length === 1, 'Expected exactly one ' + name);
  }
  assert(!rows.some(line => line.includes('Entrance ')), 'The temporary entrance stayed open');
  const cards = recents.split('\n').filter(line => /\bRecent #\d+: Task\{/.test(line) && line.includes(app));
  assert(cards.length === 1 && cards[0].includes('#' + task[0] + ' '), 'Expected just one recent Lemma task');
  assert(!cards[0].includes(app + '.browser') && !cards[0].includes('Lemma Browser'), 'Unexpected browser task');
  return task[0];
}

export async function run(serial = process.env.ANDROID_SERIAL) {
  assert(serial && /^emulator-\d+$/.test(serial), 'Use a disposable emulator');
  const shell = (...args) => {
    const result = spawnSync(adbPath(), ['-s', serial, 'shell', ...args], {encoding: 'utf8', timeout: 30_000, maxBuffer: 4e6});
    assert(result.status === 0 && !/^(Error|Exception):/m.test(result.stdout), 'Device command failed');
    return result.stdout;
  };
  assert.equal(shell('getprop', 'ro.kernel.qemu').trim(), '1', 'A61 requires an emulator');
  const stack = () => shell('dumpsys', 'activity', 'activities');
  const recents = () => shell('dumpsys', 'activity', 'recents');
  const xml = () => shell('uiautomator', 'dump', '/dev/tty');
  async function until(check, failure) {
    const end = Date.now() + 30_000;
    while (Date.now() < end) {
      if (check()) return;
      await delay(300);
    }
    throw new Error(failure);
  }
  const foreground = name => until(() => stack().split('\n').some(line =>
    /(?:mResumedActivity|topResumedActivity|ResumedActivity)[:=]/.test(line) && line.includes(name)), 'Missing ' + name);
  async function tap(pattern) {
    await until(() => {
      const node = (xml().match(/<node\b[^>]*>/g) ?? []).find(node => pattern.test(node));
      const box = node?.match(/bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"/)?.slice(1).map(Number);
      if (!box) return false;
      shell('input', 'tap', String((box[0] + box[2]) >> 1), String((box[1] + box[3]) >> 1));
      return true;
    }, 'Expected a visible control');
  }
  const start = (target, ...args) => shell('am', 'start', '-W', '-n', app + '/' + target, ...args);
  const view = (target, uri) => start(target, '-a', 'android.intent.action.VIEW', '-d', "'" + uri + "'");
  const page = 'http://10.0.2.2:' + Number(process.env.WALK_PORT || 8765) + '/article.html';
  const review = 'https://mymayankyadav.github.io/lemma/#/';
  const launch = () => start(main, '-a', 'android.intent.action.MAIN', '-c', 'android.intent.category.LAUNCHER');
  const openPage = () => view(host + '.browser.BrowserEntrance', page);
  const settings = 'com.android.settings';
  shell('am', 'force-stop', app);
  const result = shell('am', 'instrument', '-w', '-r', '-e', 'class', host + '.A61ShareDevice',
    app + '.test/' + host + '.MiniPlaybackInstrumentation');
  assert(result.includes('A61_SHARE_PASS') && result.includes('INSTRUMENTATION_CODE: -1'), 'Share grant failed');
  shell('am', 'force-stop', app);
  for (const state of ['cold', 'warm']) {
    shell('am', 'start', '-W', '-a', 'android.settings.SETTINGS');
    await foreground(settings);
    openPage();
    await foreground(browser);
    await until(() => xml().includes('WALK-ARTICLE-OK'), state + ' page failed to open');
    shell('input', 'keyevent', 'BACK');
    await foreground(settings);
  }
  launch();
  openPage();
  await foreground(browser);
  const original = checkTask(stack(), recents());
  const doors = [
    () => view(entrance, review + 'notes/new'), () => view(entrance, review + 'review'),
    () => view(entrance, review + 'focus?finish=1'), () => view(entrance, app + '://auth/callback?error=access_denied'),
    () => start(entrance, '-a', 'android.intent.action.MAIN'),
    () => start(entrance, '-a', 'android.intent.action.SEND', '-t', 'text/plain', '--es', 'android.intent.extra.TEXT', 'Fixture'),
    launch,
  ];
  for (const door of doors) {
    await foreground(browser);
    await tap(/:id\/browser_menu"|(?:text|content-desc)="Menu"/);
    await tap(/(?:text|content-desc)="New private tab"/i);
    await foreground(privateWindow);
    assert(checkTask(stack(), recents(), true) === original, 'Private split the task');
    shell('input', 'keyevent', 'HOME');
    door();
    if (door !== launch) await foreground(main);
    assert(checkTask(stack(), recents(), true) === original, 'Entry changed the task');
    openPage();
    await foreground(browser);
    await tap(/:id\/browser_tabs"/);
    await tap(/:id\/tab_switcher_private"/);
    await until(() => /private_tab_lock_(screen|unlock)|Private tabs are locked|Unlock Private tabs/.test(xml()),
      'Private was not locked after a return');
    openPage();
  }
  return 'A61_ONE_APP_PASS';
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) console.log(await run());
