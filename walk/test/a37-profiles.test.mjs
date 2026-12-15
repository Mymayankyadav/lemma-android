import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {test} from 'node:test';
import {scenes, verifiedScenes, verifyCatalogue} from '../a37-profiles.mjs';

const complete = scenes.map(scene => `INSTRUMENTATION_STATUS: stream=A37-DONE-${scene}\n`).join('') +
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
