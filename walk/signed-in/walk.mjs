// The signed-in walk: opens the app on the closed emulator, signs in as the made-up person through the app's own "Continue
// with Google", lets the phone enrol itself, and takes the pictures of screens.json in the light and the dark look.
//   node walk/signed-in/walk.mjs --serial emulator-5554 --work <folder> --out <folder> [--only id,id]
// It starts only with the proof emulator.mjs wrote, for this run and this emulator, and looks at the firewall again before
// every screen. A screen that cannot be reached is listed with the reason and the walk goes on; an open firewall ends it.
import {randomInt} from 'node:crypto';
import {existsSync, mkdirSync, readFileSync, rmSync, writeFileSync} from 'node:fs';
import {join, resolve} from 'node:path';
import {setTimeout as delay} from 'node:timers/promises';
import {fileURLToPath} from 'node:url';
import {nativeFindings, systemBars} from '../screens/findings.mjs';
import {flatness} from '../screens/png.mjs';
import {BETA_KEY, CLASSES, CORE_HOST, EMULATOR_HOST, FIXTURE_PORT, PACKAGE, SWITCHES, TEST_PACKAGE, main, option, stop} from './lib.mjs';
import {asRoot, device, find, label, quote} from './device.mjs';
import {firewallNow} from './emulator.mjs';
import * as page from './page.mjs';
import {KEYS, PROCESSES, chosen, listProblems, readList} from './screens.mjs';
import {fill, live, phoneTask, phones, switches} from './seed.mjs';

const MAIN = `${PACKAGE}/${CLASSES}.MainActivity`, BROWSER = `${PACKAGE}/${CLASSES}.browser.BrowserActivity`;
const SITE = `http://${EMULATOR_HOST}:${FIXTURE_PORT}`;
const short = error => String(error?.message ?? error).split('\n')[0].slice(0, 400);

/** Fingerprints the emulator holds ("dumpsys fingerprint"). */
export const fingerprints = text => Math.max(0, ...[...String(text).matchAll(/"count":\s*(\d+)/g)].map(match => Number(match[1])));
/** The next thing to do on Android's own enrolment pages, from what they show. */
export function enrolStep(nodes, done) {
  const field = nodes.find(node => node.password === 'true');
  if (field) return {pin: true};
  const texts = nodes.map(node => label(node).toLowerCase());
  const button = nodes.find(node => node.clickable === 'true' && node.enabled !== 'false'
    && (done ? ['done', 'finish'] : ['more', 'see more', 'i agree', 'agree', 'next', 'start', 'continue']).includes(label(node).toLowerCase()));
  if (button) return {press: button};
  if (!done && texts.some(text => /sensor|touch|lift/.test(text))) return {touch: true};
  return {};
}

class Walk {
  constructor({serial, work, out}) {
    Object.assign(this, {work, out, d: device(serial), results: [], notes: [], pin: String(randomInt(100_000, 1_000_000))});
    this.state = JSON.parse(readFileSync(join(work, 'state.json'), 'utf8'));
    // Phones that enrolled before the app was ever opened: the health check's stand-in, not this emulator.
    this.known = new Set(phones().map(phone => phone.device));
  }

  /** Nothing of the app runs, or goes on running, on an emulator that is not closed. */
  closed() {
    let wrong;
    try { wrong = firewallNow(this.d); } catch (error) { wrong = [short(error)]; }
    if (!wrong.length) return;
    this.d.quiet(`am force-stop ${PACKAGE}`);
    stop(`the emulator is no longer closed (${wrong.join('; ')}). The app was stopped.`);
  }

  async lockAndFingerprint() {
    const {d} = this;
    d.sh(`locksettings set-pin ${this.pin}`);
    if (!/verified successfully/i.test(d.sh(`locksettings verify --old ${this.pin}`))) stop('the emulator did not keep the screen lock the walk set');
    d.sh('am start -a android.settings.BIOMETRIC_ENROLL -p com.android.settings --ei android.provider.extra.BIOMETRIC_AUTHENTICATORS_ALLOWED 15');
    const end = Date.now() + 150_000;
    let last = '';
    while (Date.now() < end) {
      const done = fingerprints(d.quiet('dumpsys fingerprint')) > 0;
      const nodes = d.nodes();
      const step = enrolStep(nodes, done);
      last = [...new Set(nodes.map(label).filter(Boolean))].slice(0, 12).join(' | ');
      if (done && !step.press) { d.key(KEYS.home); return; }
      // The PIN goes to Android's own Settings only, never to the app.
      if (step.pin && d.front().startsWith('com.android.settings/')) { d.sh(`input text ${this.pin}`); d.key(KEYS.enter); }
      else if (step.press) d.tapBox(step.press.box);
      else if (step.touch) this.touch();
      await delay(1_200);
    }
    stop(`the emulator's test fingerprint was not enrolled in 150 s; its Settings showed: ${last || 'nothing readable'}`);
  }
  touch() { this.d.adb(['emu', 'finger', 'touch', '1']); }

  /** The app runs with the drawing helper of the test APK attached (nothing else about it changes). */
  async openApp() {
    const {d} = this;
    this.closed();
    d.sh(`am force-stop ${PACKAGE}`);
    d.forget();
    d.sh(`am instrument ${TEST_PACKAGE}/${CLASSES}.walk.WalkDrawingInstrumentation`);
    d.sh(`am start -n ${MAIN}`);
    await d.waitFront('.MainActivity', 120_000);
    await d.until(PACKAGE, page.settled, 'the app\'s first page', 180_000);
    for (let turn = 0; turn < 6; turn += 1) {
      const nodes = d.nodes();
      if (!nodes.some(node => label(node) === 'Welcome')) return;
      const button = find(nodes, {name: turn < 3 ? 'Continue' : 'Close'}) ?? find(nodes, {name: 'Close|Continue'});
      if (button) d.tapBox(button.box);
      await delay(2_000);
    }
    throw new Error('the Welcome sheet did not close');
  }
  async look(mode) {
    this.d.sh(`cmd uimode night ${mode === 'dark' ? 'yes' : 'no'}`);
    await delay(1_500);
    await this.d.until(PACKAGE, page.start(mode === 'dark' ? 'night' : 'day', BETA_KEY), 'Beta testing');
    await delay(2_500);
    await this.d.until(PACKAGE, page.settled, 'the app\'s page after Beta testing', 90_000);
  }

  async signIn() {
    const {d} = this, file = join(this.work, 'callback.json');
    rmSync(file, {force: true});
    await d.until(PACKAGE, page.click('~continue with google'), '"Continue with Google"', 90_000);
    // The app opens Android's browser for the sign-in page; the proxy answers it from the local stack.
    const end = Date.now() + 90_000;
    while (!existsSync(file) && Date.now() < end) {
      const nodes = d.nodes(), choice = find(nodes, {name: '~webview browser tester|~webview shell'}), once = find(nodes, {name: 'Just once'});
      if (choice) d.tapBox(choice.box);
      if (once) { await delay(500); d.tapBox(once.box); }
      await delay(1_000);
    }
    if (!existsSync(file)) stop(`the sign-in did not reach the local stack in 90 s (in front: ${d.front()}; on screen: ${[...new Set(d.nodes().map(label).filter(Boolean))].slice(0, 12).join(' | ')})`);
    try { await d.waitFront(`${PACKAGE}/`, 15_000); this.notes.push('sign-in: Android\'s browser handed the app its code'); } catch {
      // This image's browser did not pass the app's own address on. The walk passes the same address, as Android would.
      const {address} = JSON.parse(readFileSync(file, 'utf8'));
      d.sh(`am start -a android.intent.action.VIEW -c android.intent.category.BROWSABLE -d ${quote(address)} -p ${PACKAGE} > /dev/null`);
      this.notes.push('sign-in: the walk handed the app its code, because this image\'s browser did not');
    }
    rmSync(file, {force: true});
    await d.until(PACKAGE, page.signedIn, 'the signed-in session', 60_000);
    await d.until(PACKAGE, page.settled, 'the signed-in page', 60_000);
    console.log(`walk: signed in (${this.notes.at(-1)})`);
  }

  /** The app's native code registers its keys itself when the browser first opens for a signed-in person. */
  async enrolment() {
    await this.open('/article.html');
    const end = Date.now() + 120_000;
    while (Date.now() < end) {
      const phone = phones().find(one => !this.known.has(one.device));
      if (phone) { this.phone = phone.device; console.log('walk: the phone enrolled itself and reported Drive tasks'); return; }
      await delay(2_000);
    }
    stop('the phone did not enrol itself in 120 s. Without it Drive is not available; look at logcat.txt for the reason the app gives (a screen lock is needed).');
  }

  async front() { if (!this.d.front().includes('.MainActivity')) { this.d.sh(`am start -n ${MAIN}`); await this.d.waitFront('.MainActivity', 30_000); await delay(1_500); } }
  async open(path) {
    this.d.sh(`am start -a android.intent.action.VIEW -d ${quote(SITE + path)} -n ${BROWSER}`);
    await this.d.waitFront('.BrowserActivity', 60_000);
    await delay(4_000);
  }

  async step(step, screen, mode) {
    const {d} = this, [[verb, value]] = Object.entries(step);
    const web = (expression, what) => d.until(PACKAGE, expression, what, 40_000);
    const act = {
      hash: async () => { await this.front(); await web(page.go(value), `the page ${value}`); await delay(1_200); await web(page.settled, `the page ${value}`); },
      click: async () => { await web(page.click(value.name), `"${value.name}" in the page`); await delay(1_200); },
      select: async () => { await web(page.select(value.label, value.option), `"${value.option}" under "${value.label}"`); await delay(1_200); await web(page.settled, 'the page'); },
      show: async () => { await web(page.show(value), `"${value}" in the page`); await delay(600); },
      page: () => this.open(value),
      menu: async () => {
        await d.tap({id: 'browser_menu', name: 'Menu'});
        const expand = find(d.nodes(), {name: 'Expand menu'});
        if (expand && !find(d.nodes(), {name: value})) { d.tapBox(expand.box); await delay(900); }
        d.tapBox((await d.scrollTo({name: value})).box);
        await delay(1_500);
      },
      tap: () => d.tap(value, value.timeout),
      see: () => d.see(value, value.timeout),
      scroll: () => d.scrollTo(value),
      press: async () => { const [x1, y1, x2, y2] = (await d.see(value, value.timeout)).box; const at = `${Math.round((x1 + x2) / 2)} ${Math.round((y1 + y2) / 2)}`; d.sh(`input swipe ${at} ${at} 900`); await delay(1_200); },
      type: async () => {
        d.tapBox((await d.scrollTo(value.into)).box);
        await delay(700);
        d.sh('input keycombination 113 29');
        d.sh(`input text ${quote(value.text.replaceAll(' ', '%s'))}`);
        await delay(500);
        if (/mInputShown=true/.test(d.quiet('dumpsys input_method')) && !value.into.id?.includes('address')) { d.key(KEYS.back); await delay(700); }
      },
      key: async () => { d.key(KEYS[value]); await delay(1_000); },
      finger: async () => { this.touch(); await delay(1_500); },
      task: async () => {
        const task = phoneTask();
        if (!task) throw new Error('the local stack holds no task made on this phone');
        fill(task);
        await delay(5_000);
      },
      wait: () => delay(value),
      shot: () => this.shot(value, screen, mode),
    }[verb];
    try { await act(); } catch (error) { if (!value?.optional) throw error; }
  }

  async shot({id, name, of = 'screen'}, screen, mode) {
    const {d} = this, file = `${id}-${mode}.png`, target = join(this.out, file);
    await delay(700);
    const entry = {id, name, mode, file, screen: screen.id, from: of === 'screen' ? 'the emulator\'s screen' : 'rendered inside the app', problems: []};
    this.results.push(entry);
    if (of === 'screen') {
      writeFileSync(target, d.shot());
      const flat = flatness(readFileSync(target));
      const inApp = d.front().includes('.MainActivity');
      if (inApp) entry.problems.push(...(await d.evaluate(PACKAGE, page.complaints)).map(text => `the page says: "${text.trim()}"`));
      else {
        const xml = d.dump(), size = /(\d+)x(\d+)/.exec(d.sh('wm size').split('\n').at(-1)) ?? [], dpi = Number(/(\d+)/.exec(d.sh('wm density').split('\n').at(-1))?.[1]);
        entry.findings = nativeFindings(xml, {screen: {width: Number(size[1]), height: Number(size[2]), dpi}, bars: systemBars(d.quiet('dumpsys window')), blank: flat, pkg: PACKAGE});
      }
      if (flat.blank) entry.problems.push('the picture is one flat colour (a protected window is black in a screenshot: use "of" to draw it inside the app)');
    } else {
      const process = PACKAGE + PROCESSES[of];
      const said = d.sh(`am broadcast -a ${CLASSES}.walk.DRAW -p ${PACKAGE} --receiver-registered-only --es process ${process} --es name ${id}-${mode}`, {timeout: 60_000});
      const code = Number(/result=(\d+)/.exec(said)?.[1] ?? 0), data = /data="(.*)"\s*$/s.exec(said)?.[1];
      if (code !== 1) throw new Error(`the app did not draw ${id}: ${data ?? 'no window of the app answered'}`);
      const drawn = JSON.parse(data);
      writeFileSync(target, d.adb(['exec-out', 'cat', drawn.file], {binary: true}));
      d.sh(`rm -f ${quote(drawn.file)}`);
      entry.windows = drawn.windows;
      if (drawn.pages < drawn.pagesAsked) entry.problems.push('the engine gave no pixels for the page, so its place is empty');
      if (!drawn.windows.some(window => window.secure)) entry.problems.push('the window should be protected and is not');
    }
    console.log(`picture: ${file}${entry.problems.length ? ` (${entry.problems.join('; ')})` : ''}`);
  }

  async run(only) {
    const list = readList(), wrong = listProblems(list), {d, out} = this;
    if (wrong.length) stop(`screens.json: ${wrong.join('; ')}`);
    const off = SWITCHES.filter(name => switches()[name] !== true);
    if (off.length) stop(`these switches are off for the made-up person on the server: ${off.join(', ')}`);
    mkdirSync(out, {recursive: true});
    d.sh('svc power stayon true; settings put global window_animation_scale 0; settings put global transition_animation_scale 0; settings put global animator_duration_scale 0; cmd alarm set-timezone Asia/Kolkata');
    // The file the person adds to a new task, picked in Android's own file picker (a one-page PDF of the ordinary walk).
    d.adb(['push', fileURLToPath(new URL('../datasets/walk-handout.pdf', import.meta.url)), '/sdcard/Download/transcript.pdf']);
    await this.lockAndFingerprint();
    d.sh('settings put global sysui_demo_allowed 1; for A in "enter" "clock -e hhmm 0941" "battery -e level 100 -e plugged false" "network -e wifi show -e level 4 -e mobile hide" "notifications -e visible false"; do am broadcast -a com.android.systemui.demo -e command $A > /dev/null; done');
    const missed = [];
    try {
      await this.openApp();
      await this.look('light');
      await this.signIn();
      await this.enrolment();
      for (const mode of ['light', 'dark']) {
        // What waits for a yes is good for half an hour, so it is made right before it is looked at.
        live(this.phone);
        if (mode === 'dark') { await this.openApp(); }
        await this.front();
        await this.look(mode);
        await this.open('/article.html');
        const stopped = new Set();
        for (const screen of chosen(list, only)) {
          const need = (screen.needs ?? []).find(id => stopped.has(id));
          this.closed();
          try {
            if (need) throw new Error(`"${need}" was not reached`);
            for (const step of screen.steps) await this.step(step, screen, mode);
          } catch (error) {
            stopped.add(screen.id);
            missed.push({id: screen.id, name: screen.name, mode, why: short(error)});
            console.log(`::warning::not reached (${mode}): ${screen.name}: ${short(error)}`);
            try { writeFileSync(join(out, `stopped-${screen.id}-${mode}.png`), d.shot()); } catch { /* the emulator may be gone */ }
          }
        }
      }
    } finally {
      writeFileSync(join(out, 'report.json'), JSON.stringify({person: 'Asha Rao (made up)', notes: this.notes, server: CORE_HOST, switches: SWITCHES,
        pictures: this.results, notReached: missed, unreached: list.unreached}, null, 1));
      writeFileSync(join(out, 'summary.md'), summary(this.results, missed, list.unreached, this.notes));
      try { writeFileSync(join(out, 'logcat.txt'), d.adb(['logcat', '-d', '-v', 'time'])); } catch { /* as above */ }
      d.quiet(`am force-stop ${PACKAGE}`);
      d.quiet(`locksettings clear --old ${this.pin}`);
    }
    const bad = this.results.filter(entry => entry.problems.length).length + missed.length;
    console.log(`walk: ${this.results.length} pictures, ${missed.length} screens not reached, ${bad - missed.length} pictures with a problem; ${join(out, 'report.json')}`);
    if (bad) process.exitCode = 1;
  }
}

/** The job's summary: what is there, what is wrong, what was not reached. */
export function summary(results, missed, unreached, notes) {
  const line = text => String(text).replaceAll('|', '\\|').replaceAll('\n', ' ');
  return ['## Signed-in walk', '', 'Every screen belongs to a made-up person in a disposable stack on this runner. Nothing reached the real server.', '',
    ...notes.map(note => `- ${note}`), '', '| Picture | Look | Made from | Problem |', '| --- | --- | --- | --- |',
    ...results.map(entry => `| ${line(entry.name)} | ${entry.mode} | ${entry.from} | ${line(entry.problems.join('; ') || 'none')} |`),
    ...(missed.length ? ['', '### Not reached in this run', '', ...missed.map(entry => `- ${entry.name} (${entry.mode}): ${line(entry.why)}`)] : []),
    '', '### Outside this walk', '', ...unreached.map(entry => `- ${entry.name}: ${entry.why}`), ''].join('\n');
}

if (import.meta.url === `file://${process.argv[1]}`) await main(async () => {
  const serial = option('serial') ?? stop('name the emulator with --serial'), work = resolve(option('work', 'build/signed-in'));
  const proof = join(work, 'closed.json');
  if (!existsSync(proof)) stop('there is no proof that the emulator is closed (emulator.mjs writes closed.json). The app was not started.');
  const walk = new Walk({serial, work, out: resolve(option('out', 'build/signed-in/shots'))});
  const said = JSON.parse(readFileSync(proof, 'utf8'));
  if (said.nonce !== walk.state.nonce || said.serial !== serial) stop('the proof is from another run or another emulator. The app was not started.');
  await asRoot(walk.d);
  walk.closed();
  await walk.run(option('only'));
});
