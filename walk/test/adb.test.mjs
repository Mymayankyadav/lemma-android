import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {test} from 'node:test';
import {adbPath} from '../adb.mjs';

function sdkFixture(t) {
  const home = mkdtempSync(join(tmpdir(), 'walk-sdk-'));
  t.after(() => rmSync(home, {recursive: true, force: true}));
  return {home, install(name, body) {
    const tools = join(home, name, 'platform-tools');
    mkdirSync(tools, {recursive: true});
    writeFileSync(join(tools, 'adb'), `#!${process.execPath}\n${body}`, {mode: 0o700});
    return join(home, name);
  }};
}

test('walk verifiers find the SDK adb and fall back to PATH', t => {
  const sdk = sdkFixture(t);
  const home = sdk.install('home', ''), root = sdk.install('root', '');
  const missing = join(sdk.home, 'missing');
  assert.equal(adbPath({ANDROID_HOME: home, ANDROID_SDK_ROOT: root}), join(home, 'platform-tools', 'adb'));
  assert.equal(adbPath({ANDROID_HOME: missing, ANDROID_SDK_ROOT: root}), join(root, 'platform-tools', 'adb'));
  assert.equal(adbPath({ANDROID_SDK_ROOT: root}), join(root, 'platform-tools', 'adb'));
  assert.equal(adbPath({ANDROID_HOME: missing}), 'adb');
  assert.equal(adbPath({}), 'adb');
});

/** Runs a verifier with no adb on PATH, as on the CI runner. */
function verify(verifier, directory, env) {
  return spawnSync(process.execPath, ['--input-type=module', '-e',
    `import {run} from '${new URL('../' + verifier, import.meta.url).href}'; run(process.argv[1])`, directory],
  {encoding: 'utf8', env: {PATH: '', ...env}});
}

test('A37 reads its screenshots with the SDK adb and names the reason when it cannot start one', t => {
  const sdk = sdkFixture(t);
  const home = sdk.install('home', `process.stdout.write(Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]));`);
  const input = join(sdk.home, 'main'), out = join(sdk.home, 'out');
  writeFileSync(input, ['popup', 'plus', 'transfer', 'badges', 'switch', 'save']
    .map(scene => `INSTRUMENTATION_STATUS: stream=A37-DONE-${scene}\n`).join('') +
    'INSTRUMENTATION_RESULT: stream=A37_PROFILES_PASS\nINSTRUMENTATION_CODE: -1\n');
  const passed = verify('a37-profiles.mjs', out, {ANDROID_HOME: home, INSTRUMENT_OUTPUT: input});
  assert.equal(passed.status, 0, passed.stderr);
  assert.equal(JSON.parse(readFileSync(join(out, 'a37-profiles.json'), 'utf8')).captures.length, 9);
  const absent = verify('a37-profiles.mjs', out, {INSTRUMENT_OUTPUT: input});
  assert.notEqual(absent.status, 0);
  assert.match(absent.stderr, /Cannot read native screenshot a37-switch \(spawnSync adb ENOENT\)/);
});

test('A38 launches its phases with the SDK adb and names the reason without the screen lock input', t => {
  const sdk = sdkFixture(t);
  const home = sdk.install('home', 'process.exit(7);');
  const input = join(sdk.home, 'main'), synthetic = '8'.repeat(6);
  const order = readFileSync(new URL('../a38-journey.mjs', import.meta.url), 'utf8').match(/const order = \[([^\]]+)\]/)[1]
    .match(/\w+/g);
  writeFileSync(input, order.map(id => id === 'JOURNEY_PASS' ? 'INSTRUMENTATION_RESULT: stream=A38_JOURNEY_PASS\n'
    : `INSTRUMENTATION_STATUS: stream=A38_${id}\n`).join('') + 'INSTRUMENTATION_CODE: -1\n');
  const env = {INSTRUMENT_OUTPUT: input, ANDROID_SERIAL: 'fixture', LEMMA_SCREEN_LOCK_PIN: synthetic};
  const refused = verify('a38-journey.mjs', sdk.home, {...env, ANDROID_SDK_ROOT: home});
  assert.match(refused.stderr, /A38 could not launch unlinked \(adb ended with 7\)/);
  const absent = verify('a38-journey.mjs', sdk.home, env);
  assert.match(absent.stderr, /A38 could not launch unlinked \(spawnSync adb ENOENT\)/);
  for (const failed of [refused, absent]) {
    assert.notEqual(failed.status, 0);
    assert(!(failed.stderr + failed.stdout).includes(synthetic));
  }
});
