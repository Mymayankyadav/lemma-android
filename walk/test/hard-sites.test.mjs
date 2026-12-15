import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import test from 'node:test';
import {scenes, verifyHardSites} from '../drive/hard-sites.mjs';

const checks = JSON.parse(readFileSync(new URL('../checks.json', import.meta.url), 'utf8')).checks
  .filter(entry => entry.tasks.includes('A36'));
const report = 'INSTRUMENTATION_RESULT: stream=' +
  scenes.map(scene => 'A36-READY-' + scene + '\nA36-DONE-' + scene).join('\n') +
  '\nA36_HARD_SITES_PASS\n\nINSTRUMENTATION_CODE: -1\n';

test('A36 requires all nine guarded effects and an Android success result', () => {
  assert.equal(checks.length, 9);
  const rows = verifyHardSites(report);
  assert.deepEqual(rows.map(row => row.id), checks.map(entry => entry.id));
  for (const [index, row] of rows.entries()) {
    assert.ok(checks[index].check.ui.all.includes(row.actual));
    assert.throws(() => verifyHardSites(report.replace(row.actual, '')), /Missing/);
    assert.throws(() => verifyHardSites(report.replace(row.actual, 'Expected ' + row.actual)), /Missing/);
    assert.throws(() => verifyHardSites(report.replace(row.actual, row.actual + '\n' + row.actual)));
  }
  assert.throws(() => verifyHardSites(report.replace('A36_HARD_SITES_PASS', 'A36_HARD_SITES_FAIL')));
  assert.throws(() => verifyHardSites(report.replace('CODE: -1', 'CODE: 0')));
});
