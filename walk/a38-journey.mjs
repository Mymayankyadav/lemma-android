import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {randomUUID} from 'node:crypto';
import {mkdirSync, readFileSync, writeFileSync} from 'node:fs';
import {resolve} from 'node:path';
import {fileURLToPath} from 'node:url';
import {isDeepStrictEqual} from 'node:util';
import {adbFailure, adbPath} from './adb.mjs';

export const runner = 'a38-journey';
export const component = 'io.github.mymayankyadav.lemma.browser.test/' +
  'io.github.mymayankyadav.lemma.browser.A38JourneyInstrumentation';

const order = ['FINGERPRINT_ENROLLED', 'DONE_create', 'LOCK_1', 'DONE_research', 'DONE_tabs', 'LOCK_2', 'DONE_worker',
  'LOCK_3', 'LOCK_4', 'LOCK_5', 'LOCK_6', 'LOCK_7', 'DONE_clarification', 'LOCK_8',
  'DONE_upload', 'DONE_recovery', 'DONE_draft', 'DONE_declaration', 'LOCK_9', 'DONE_personal',
  'DONE_end', 'JOURNEY_PASS'];
const success = 'INSTRUMENTATION_CODE: -1';

function records(raw) {
  assert(!/A38_JOURNEY_FAIL|INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED|FAILURES!!!|skipp?ed|screen lock not enrolled/i.test(raw),
    'A38 needs a working enrolled screen lock and every native assertion');
  return raw.split(/\r?\n/).filter(line => /A38_|INSTRUMENTATION_CODE:/.test(line))
    .map(line => line.replace(/^INSTRUMENTATION_STATUS: stream=(?=A38_(?:FINGERPRINT|DONE|LOCK|PRIVATE_ACTIVE|FRESH_PROCESS)_)/, '')
      .replace(/^INSTRUMENTATION_RESULT: stream=(?=A38_(?:JOURNEY|FRESH|UNLINKED)_PASS)/, ''));
}

export function verifiedWalk(raw) {
  assert(!/Process crashed|shortMsg=|Process died/i.test(raw), 'Unexpected process death in A38');
  // Never echo untrusted instrumentation text, even when the first unexpected marker fails.
  assert(isDeepStrictEqual(records(raw), [...order.map(id => 'A38_' + id), success]),
    'Expected enrollment, each journey assertion and all nine independent key prompts in order');
  return order.filter(id => id === 'FINGERPRINT_ENROLLED' || id.startsWith('DONE_')).map(id => 'A38_' + id);
}

export function verifiedUnlinked(raw) {
  assert(!/Process crashed|shortMsg=|Process died/i.test(raw), 'Unexpected process death during Private opening');
  assert(isDeepStrictEqual(records(raw), ['A38_UNLINKED_PASS', success]),
    'A38 needs an unlinked Private opening and a refused Personal override');
  return 'A38_UNLINKED_PASS';
}

export function verifiedRestart(interrupted, fresh) {
  const labels = records(interrupted);
  const active = /^A38_PRIVATE_ACTIVE_([1-9]\d*)$/.exec(labels[0]);
  assert(active && labels.length === 2 && labels[1] === 'INSTRUMENTATION_CODE: 0' &&
    /INSTRUMENTATION_RESULT: shortMsg=Process (?:crashed|died)\.?\s*(?:\n|$)/.test(interrupted),
  'A38 must terminate mid-Drive with a live Private event');
  assert(!/Process crashed|shortMsg=|Process died/i.test(fresh), 'Unexpected process death during inspection');
  const result = records(fresh);
  const reset = /^A38_FRESH_PROCESS_([1-9]\d*)$/.exec(result[0]);
  assert(reset && reset[1] !== active[1], 'A38 inspection needs a different app process');
  assert(isDeepStrictEqual(result.slice(1), ['A38_FRESH_PASS', success]), 'Private residue check failed');
  return 'A38_FRESH_PASS';
}

function verifyCatalogue(markers) {
  const read = file => JSON.parse(readFileSync(new URL(file, import.meta.url), 'utf8'));
  const registration = read('./device-runners.json').filter(entry => entry.id === runner);
  assert.deepEqual(registration, [{id: runner, tasks: ['A38'], component, verifier: 'walk/a38-journey.mjs',
    needs: ['fingerprint']}]);
  const checks = read('./checks.json').checks.filter(entry => entry.id === runner);
  const screens = read('./screens.json').screens.filter(entry => entry.id === runner);
  assert.equal(checks.length, 1);
  assert.equal(screens.length, 1);
  for (const entry of [checks[0].check, screens[0]]) assert.deepEqual(entry.nativeEvidence, {runner, markers});
}

/** Each additional invocation must get the same throwaway emulator setup as the main walk. */
export function phaseArguments(name, token, testPin) {
  if (typeof testPin !== 'string' || !/^[0-9]+$/.test(testPin)) throw new Error('screen lock not enrolled');
  assert(['unlinked', 'interrupt', 'inspect'].includes(name));
  return ['-e', 'phase', name, '-e', 'token', token, '-e', 'lemmaScreenLockPin', testPin, component];
}

export function run(directory, adb = adbPath()) {
  const {INSTRUMENT_OUTPUT: input, ANDROID_SERIAL: serial, DEVICE_MODE: mode,
    LEMMA_SCREEN_LOCK_PIN: pin, ...childEnv} = process.env;
  assert(input && serial, 'A38 requires a device serial and raw INSTRUMENT_OUTPUT');
  const markers = verifiedWalk(readFileSync(input, 'utf8'));
  const token = randomUUID();
  function phase(name) {
    const call = spawnSync(adb, ['-s', serial, 'shell', 'am', 'instrument', '-w', '-r',
      ...phaseArguments(name, token, pin)], {env: childEnv, timeout: 120_000, encoding: 'utf8'});
    assert(!call.error && call.status === 0, `A38 could not launch ${name} (${adbFailure(call)})`);
    assert(!call.stdout.includes(token) && !call.stderr.includes(token), 'Transient fixture leaked');
    return call.stdout;
  }
  markers.push(verifiedUnlinked(phase('unlinked')));
  markers.push(verifiedRestart(phase('interrupt'), phase('inspect')));
  verifyCatalogue(markers);
  const report = {runner, component, mode, checks: [{id: runner, status: 'passed', markers}]};
  mkdirSync(directory, {recursive: true});
  writeFileSync(resolve(directory, 'a38-journey.json'), JSON.stringify(report, null, 2) + '\n');
  return report;
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  assert(process.argv.length === 3, 'Usage: node walk/a38-journey.mjs <artifact-directory>');
  console.log(JSON.stringify(run(process.argv[2]), null, 2));
}
