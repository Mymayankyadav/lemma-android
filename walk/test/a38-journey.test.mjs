import test from 'node:test';
import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {mkdtempSync, readFileSync, rmSync, writeFileSync} from 'node:fs';
import {spawnSync} from 'node:child_process';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {component, phaseArguments, runner, verifiedRestart, verifiedUnlinked, verifiedWalk} from '../a38-journey.mjs';

const load = file => readFileSync(new URL(file, import.meta.url), 'utf8');
const raw = id => 'INSTRUMENTATION_STATUS: stream=A38_' + id + '\r\nINSTRUMENTATION_STATUS_CODE: 0\r\n';
const success = tag => 'INSTRUMENTATION_RESULT: stream=A38_' + tag + '_PASS\r\nINSTRUMENTATION_CODE: -1\r\n';
const stages = ['FINGERPRINT_ENROLLED', 'DONE_create', 'LOCK_1', 'DONE_research', 'DONE_tabs', 'LOCK_2', 'DONE_worker',
  'LOCK_3', 'LOCK_4', 'LOCK_5', 'LOCK_6', 'LOCK_7', 'DONE_clarification', 'LOCK_8',
  'DONE_upload', 'DONE_recovery', 'DONE_draft', 'DONE_declaration', 'LOCK_9', 'DONE_personal', 'DONE_end'];
const walk = stages.map(raw).join('') + success('JOURNEY');
const crashed = raw('PRIVATE_ACTIVE_354') + 'INSTRUMENTATION_RESULT: shortMsg=Process crashed.\nINSTRUMENTATION_CODE: 0\n';
const fresh = raw('FRESH_PROCESS_551') + success('FRESH');

test('A38 requires all nine real prompts and the ordered journey in one successful invocation', () => {
  assert.deepEqual(verifiedWalk(walk), stages.filter(id => !id.startsWith('LOCK_')).map(id => 'A38_' + id));
  for (const stage of stages) {
    assert.throws(() => verifiedWalk(walk.replace(raw(stage), '')));
    assert.throws(() => verifiedWalk(walk.replace(raw(stage), raw(stage).repeat(2))));
  }
  for (const failure of ['A38_JOURNEY_FAIL', 'screen lock not enrolled', 'INSTRUMENTATION_FAILED',
    'Process crashed.', 'SKIPPED', 'INSTRUMENTATION_CODE: 0']) assert.throws(() => verifiedWalk(walk + failure));
  assert.throws(() => verifiedWalk(walk.replace('LOCK_6', 'LOCK_7').replace('LOCK_7', 'LOCK_5')));
  assert.throws(() => verifiedWalk(walk.replace(success('JOURNEY'), '')));
});

test('A38 requires death during a live Private Drive followed by a clean different process', () => {
  assert.equal(verifiedRestart(crashed, fresh), 'A38_FRESH_PASS');
  for (const invalid of [fresh, crashed.replace('PRIVATE_ACTIVE', 'INACTIVE'), crashed.replace('crashed', 'stopped'),
    crashed.replace('CODE: 0\n', 'CODE: -1\n')]) assert.throws(() => verifiedRestart(invalid, fresh));
  for (const invalid of [crashed, fresh.replace('551', '354'), fresh.replace('FRESH_PASS', 'JOURNEY_FAIL')])
    assert.throws(() => verifiedRestart(crashed, invalid));
});

test('A38 requires a separate successful unlinked Private open without a task or grant', () => {
  const record = success('UNLINKED');
  assert.equal(verifiedUnlinked(record), 'A38_UNLINKED_PASS');
  for (const invalid of [walk, fresh, crashed, record + record, record.replace('CODE: -1', 'CODE: 0'),
    raw('LOCK_1') + record, 'Process crashed.\n' + record, 'SKIPPED\n' + record])
    assert.throws(() => verifiedUnlinked(invalid));
});

test('A38 refuses missing screen lock setup before each additional device phase', () => {
  const synthetic = '8'.repeat(6);
  for (const phase of ['unlinked', 'interrupt', 'inspect']) {
    for (const invalid of [undefined, null, '', ' ', 'value', synthetic + ' ']) {
      assert.throws(() => phaseArguments(phase, 'marker', invalid), {message: 'screen lock not enrolled'});
    }
    const args = phaseArguments(phase, 'marker', synthetic);
    assert.deepEqual(args.slice(0, 8), ['-e', 'phase', phase, '-e', 'token', 'marker', '-e', 'lemmaScreenLockPin']);
    assert.equal(args[8], synthetic);
    assert.equal(args[9], component);
  }
});

test('A38 verifier forwards only the workflow screen-lock input for all three invocations', t => {
  const directory = mkdtempSync(join(tmpdir(), 'a38-walk-'));
  t.after(() => rmSync(directory, {recursive: true, force: true}));
  const adb = join(directory, 'fixture');
  const input = join(directory, 'main');
  writeFileSync(input, walk);
  writeFileSync(adb, `#!${process.execPath}
const a = process.argv.slice(2);
if (a.length !== 17 || a[13] !== '-e' || a[14] !== 'lemmaScreenLockPin' || a[15] !== '8'.repeat(6))
  process.exit(1);
process.stdout.write((${JSON.stringify({unlinked: success('UNLINKED'), interrupt: crashed, inspect: fresh})})[a[9]]);
`, {mode: 0o700});
  const invoke = env => spawnSync(process.execPath, ['--input-type=module', '-e',
    `import {run} from '${new URL('../a38-journey.mjs', import.meta.url).href}'; run(...process.argv.slice(1))`,
    directory, adb], {encoding: 'utf8', env: {INSTRUMENT_OUTPUT: input, ANDROID_SERIAL: 'fixture', ...env}});
  const synthetic = '8'.repeat(6);
  for (const env of [{}, {LEMMA_TEST_PIN: synthetic}, {LEMMA_SCREEN_LOCK_PIN: 'invalid'}]) {
    const failed = invoke(env);
    assert.notEqual(failed.status, 0);
    assert.match(failed.stderr, /screen lock not enrolled/);
    assert(!(failed.stderr + failed.stdout).includes(synthetic));
  }
  const passed = invoke({LEMMA_SCREEN_LOCK_PIN: synthetic});
  assert.equal(passed.status, 0);
  assert(!(passed.stderr + passed.stdout + readFileSync(join(directory, 'a38-journey.json'), 'utf8')).includes(synthetic));
  writeFileSync(input, walk + raw('UNKNOWN_' + synthetic));
  const malformed = invoke({LEMMA_SCREEN_LOCK_PIN: synthetic});
  assert.notEqual(malformed.status, 0);
  assert(!(malformed.stderr + malformed.stdout).includes(synthetic));
});

test('A38 phone and tablet catalogue requires the fingerprint runner and the complete native record', () => {
  const registrations = JSON.parse(load('../device-runners.json')).filter(entry => entry.id === runner);
  assert.deepEqual(registrations, [{id: runner, tasks: ['A38'], component, verifier: 'walk/a38-journey.mjs',
    needs: ['fingerprint']}]);
  const markers = [...verifiedWalk(walk), verifiedUnlinked(success('UNLINKED')), verifiedRestart(crashed, fresh)];
  for (const key of ['checks', 'screens']) {
    const rows = JSON.parse(load('../' + key + '.json'))[key].filter(row => row.id === runner);
    assert.equal(rows.length, 1);
    assert.deepEqual((rows[0].check ?? rows[0]).nativeEvidence, {runner, markers});
  }
  assert(load('../../app/browser/src/androidTest/AndroidManifest.xml').includes(component.split('/')[1]));
});

test('A38 test APK uses the walk portal and exact approved OS-L64 fixture', () => {
  const assets = '../../app/browser/src/androidTest/assets/a38-journey/';
  assert.equal(load(assets + 'index.html'), load('../fixtures/a38-journey/index.html'));
  const contract = load(assets + 'thread_and_case_examples.json');
  assert.equal(contract, load('../../app/browser/session/test/resources/drive-v7/thread_and_case_examples.json'));
  assert.equal(createHash('sha256').update(contract).digest('hex'),
    '4e222b7dd2d05e816034fae85f25c0f42e5696253a4857d86747b60b8cb29011');
});
