import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {mkdirSync, readFileSync, writeFileSync} from 'node:fs';
import {resolve} from 'node:path';
import {fileURLToPath} from 'node:url';
import {adbFailure, adbPath} from './adb.mjs';

export const scenes = ['switch', 'plus', 'popup', 'badges', 'transfer', 'save'];
// The signed-in popup precedes leaving Personal. The override takes the user
// back to Personal to inspect its menu before the two destructive switches.
const nativeOrder = ['popup', 'plus', 'transfer', 'badges', 'switch', 'save'];
export const runner = 'a37-profiles';
export const component = 'io.github.mymayankyadav.lemma.browser.test/' +
  'io.github.mymayankyadav.lemma.browser.A37ProfilesRunner';

/** Only the device runner emits these after its native effects and assertions complete. */
export function verifiedScenes(output) {
  assert(!/A37_PROFILES_FAIL|INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED|Process crashed/.test(output),
    'The A37 device journey failed');
  assert(/(?:^|\n)(?:INSTRUMENTATION_RESULT: stream=)?A37_PROFILES_PASS\s*(?:\n|$)/.test(output),
    'The complete native A37 runner did not pass');
  assert(/INSTRUMENTATION_CODE: -1\s*(?:\n|$)/.test(output), 'The runner did not return Activity.RESULT_OK');
  const events = output.split('\n')
    .filter(line => /A37-DONE-|A37_PROFILES_PASS|INSTRUMENTATION_CODE:/.test(line))
    .map(line => line.trimEnd()
      .replace(/^INSTRUMENTATION_STATUS: stream=(?=A37-DONE-)/, '')
      .replace(/^INSTRUMENTATION_RESULT: stream=(?=A37_PROFILES_PASS)/, ''));
  assert.deepEqual(events, [...nativeOrder.map(scene => `A37-DONE-${scene}`),
    'A37_PROFILES_PASS', 'INSTRUMENTATION_CODE: -1'],
    'Native A37 completions and success must occur exactly once in journey order');
  return scenes.map(scene => {
    const marker = new RegExp('(?:^|\\n)(?:INSTRUMENTATION_STATUS: stream=)?A37-DONE-' + scene + '\\s*(?:\\n|$)', 'g');
    assert.equal([...output.matchAll(marker)].length, 1, `Missing or repeated native completion for ${scene}`);
    return {id: `a37-${scene}`, status: 'passed', evidence: `A37-DONE-${scene}`, markers: [`A37-DONE-${scene}`]};
  });
}

export function verifyCatalogue(checks) {
  const catalogue = JSON.parse(readFileSync(new URL('./checks.json', import.meta.url), 'utf8')).checks;
  const screens = JSON.parse(readFileSync(new URL('./screens.json', import.meta.url), 'utf8')).screens;
  assert.deepEqual(checks.map(check => check.id), scenes.map(scene => `a37-${scene}`));
  for (const check of checks) {
    assert.equal(check.status, 'passed', `Native check ${check.id} did not pass`);
    assert.deepEqual(check.markers, [check.evidence]);
    const rows = catalogue.filter(row => row.id === check.id);
    const views = screens.filter(row => row.id === check.id);
    assert.equal(rows.length, 1, `Missing or repeated catalogue check ${check.id}`);
    assert.equal(views.length, 1, `Missing or repeated catalogue screen ${check.id}`);
    const expected = {runner, markers: check.markers};
    assert.deepEqual(rows[0].check.nativeEvidence, expected);
    assert.deepEqual(views[0].nativeEvidence, expected);
  }
}

export function run(outDir, adb = adbPath()) {
  mkdirSync(outDir, {recursive: true});
  assert(process.env.INSTRUMENT_OUTPUT, 'INSTRUMENT_OUTPUT must name the raw registered-runner output');
  const output = readFileSync(process.env.INSTRUMENT_OUTPUT, 'utf8').replaceAll('\r\n', '\n');
  const checks = verifiedScenes(output);
  verifyCatalogue(checks);
  const captures = [...scenes.map(scene => `a37-${scene}`), 'a37-switch-personal', 'a37-switch-private', 'a37-save-prompt'];
  for (const name of captures) {
    const screenshot = spawnSync(adb, ['exec-out', 'run-as', 'io.github.mymayankyadav.lemma.browser.test',
      'cat', `files/a37-walk/${name}.png`], {timeout: 15_000, maxBuffer: 20 * 1024 * 1024});
    assert(!screenshot.error && screenshot.status === 0,
      `Cannot read native screenshot ${name} (${adbFailure(screenshot)})`);
    assert(screenshot.stdout.subarray(0, 8).equals(Buffer.from([137, 80, 78, 71, 13, 10, 26, 10])),
      `Invalid native screenshot ${name}`);
    writeFileSync(resolve(outDir, `${name}.png`), screenshot.stdout);
  }
  const report = {runner, component, device: process.env.WALK_DEVICE ?? null,
    mode: process.env.DEVICE_MODE ?? null, checks, captures: captures.map(name => `${name}.png`)};
  writeFileSync(resolve(outDir, 'a37-profiles.json'), JSON.stringify(report, null, 2) + '\n');
  return report;
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  assert(process.argv.length === 3, 'Usage: node walk/a37-profiles.mjs <artifact-directory>');
  console.log(JSON.stringify(run(resolve(process.argv[2])), null, 2));
}
