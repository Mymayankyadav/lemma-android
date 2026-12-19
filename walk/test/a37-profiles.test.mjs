import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {test} from 'node:test';
import {component, runner, scenes, verifiedScenes, verifyCatalogue} from '../a37-profiles.mjs';

// This sequence follows one live session. The catalogue is grouped by feature.
const nativeOrder = ['popup', 'plus', 'transfer', 'badges', 'switch', 'save'];
const complete = nativeOrder.map(scene => `INSTRUMENTATION_STATUS: stream=A37-DONE-${scene}\n`).join('') +
  'INSTRUMENTATION_RESULT: stream=A37_PROFILES_PASS\nINSTRUMENTATION_CODE: -1\n';

test('A37 requires the six real completed journeys and successful native termination', () => {
  assert.deepEqual(verifiedScenes(complete).map(row => row.id), scenes.map(scene => `a37-${scene}`));
  assert.throws(() => verifiedScenes('A37-PROFILES-READY\nHTTP 200\n'));
  for (const scene of scenes) assert.throws(() => verifiedScenes(complete.replace(`A37-DONE-${scene}`, 'A37-PENDING')));
  assert.throws(() => verifiedScenes(complete + 'A37_PROFILES_FAIL an assertion failed\n'));
  assert.throws(() => verifiedScenes(complete.replace('INSTRUMENTATION_CODE: -1', 'INSTRUMENTATION_CODE: 0')));
  assert.throws(() => verifiedScenes(complete + 'A37-DONE-save\n'));
  assert.throws(() => verifiedScenes(complete.replace('A37-DONE-switch', 'A37-DONE-temporary')
    .replace('A37-DONE-plus', 'A37-DONE-switch').replace('A37-DONE-temporary', 'A37-DONE-plus')));
  assert.throws(() => verifiedScenes(complete + 'A37-DONE-unknown\n'));
});

test('native report IDs, passed status and markers match both catalogue entries', () => {
  const checks = verifiedScenes(complete);
  verifyCatalogue(checks);
  assert.throws(() => verifyCatalogue(checks.slice(1)));
  assert.throws(() => verifyCatalogue(checks.map((check, i) => i ? check : {...check, status: 'failed'})));
  assert.throws(() => verifyCatalogue(checks.map((check, i) => i ? check : {...check, markers: ['A37-PROFILES-READY']})));
});

test('Android and walk use the same notebook and a load never claims native completion', () => {
  const page = readFileSync(new URL('../fixtures/a37-profiles/index.html', import.meta.url), 'utf8');
  assert.equal(page, readFileSync(new URL('../../app/browser/src/androidTest/assets/a37-profiles/index.html', import.meta.url), 'utf8'));
  assert(!page.includes('A37-DONE-'));
  assert(page.includes('event.isTrusted'));
});

test('A37 has one registered test APK runner and also runs once in the browser suite', () => {
  const registry = JSON.parse(readFileSync(new URL('../device-runners.json', import.meta.url), 'utf8'));
  assert.deepEqual(registry.filter(row => row.id === runner || row.component === component),
    [{id: 'a37-profiles', tasks: ['A37'], component, verifier: 'walk/a37-profiles.mjs'}]);
  const android = new URL('../../app/browser/src/androidTest/', import.meta.url);
  const manifest = readFileSync(new URL('AndroidManifest.xml', android), 'utf8');
  const [target, name] = component.split('/');
  const registrations = [...manifest.matchAll(/<instrumentation\b[^>]*>/g)]
    .map(match => match[0]).filter(tag => tag.includes(`android:name="${name}"`));
  assert.equal(registrations.length, 1);
  assert(registrations[0].includes(`android:targetPackage="${target}"`));
  const sources = new URL('java/io/github/mymayankyadav/lemma/browser/', android);
  for (const file of ['A37ProfilesRunner.kt', 'BrowserEntryInstrumentation.java']) {
    const source = readFileSync(new URL(file, sources), 'utf8');
    assert.equal(source.match(/\bA37ProfilesInstrumentation\.run\(this\)/g)?.length, 1, file);
  }
});

test('native events use the profile journey order and preserve the catalogue report order', () => {
  const source = readFileSync(new URL('../../app/browser/src/androidTest/java/io/github/mymayankyadav/lemma/browser/' +
    'A37ProfilesInstrumentation.kt', import.meta.url), 'utf8');
  const emitted = [...source.matchAll(/^[ \t]+done\("([^"]+)"\)/gm)].map(match => match[1]);
  assert.deepEqual(emitted, nativeOrder);
  assert.deepEqual(verifiedScenes(complete).map(row => row.id),
    ['a37-switch', 'a37-plus', 'a37-popup', 'a37-badges', 'a37-transfer', 'a37-save']);
  const result = 'INSTRUMENTATION_RESULT: stream=A37_PROFILES_PASS\n';
  const code = 'INSTRUMENTATION_CODE: -1\n';
  assert.throws(() => verifiedScenes(scenes.map(scene => `A37-DONE-${scene}\n`).join('') + result + code));
  assert.throws(() => verifiedScenes(complete + result));
  assert.throws(() => verifiedScenes(complete + code));
  assert.throws(() => verifiedScenes(complete + 'INSTRUMENTATION_CODE: 0\n'));
  assert.throws(() => verifiedScenes(result + complete.replace(result, '')));
  assert.throws(() => verifiedScenes(complete.replace(result + code, code + result)));
  assert.throws(() => verifiedScenes(complete + 'A37-DONE-unknown2\n'));
});
