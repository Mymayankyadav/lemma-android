import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import test from 'node:test';

test('the running-page host uses the pinned public API directly', () => {
  const source = new URL('../../src/canary/java/io/github/mymayankyadav/lemma/browser/', import.meta.url);
  const hooks = readFileSync(new URL('RunningHooks.kt', source), 'utf8');
  const drawing = readFileSync(new URL('RunningDrawing.kt', source), 'utf8');
  assert.doesNotMatch(hooks + drawing, /Class\.forName|java\.lang\.reflect|\.get(?:Method|Constructor|Identifier)\(/);
  for (const part of ['PrivateTabsActivity.onLeave', 'host.canShowPersonalPreview', 'host.onLeavePersonal',
      'shell.personalPreview(id)', 'host.services = LineServices']) assert.ok(hooks.includes(part), part);
  assert.match(drawing, /R\.font\.line_stix_two/);
  assert.match(drawing, /R\.font\.line_anek_latin/);
});
