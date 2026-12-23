import test from 'node:test';
import assert from 'node:assert/strict';
import {checkTask} from '../one-app.mjs';

const host = 'io.github.mymayankyadav.lemma';
const app = host + '.canary';
const activity = (name, id = 87) => '    * Hist #0: ActivityRecord{a1 u0 ' + app + '/' + name + ' t' + id + '}\n';
const main = activity(host + '.MainActivity');
const browser = activity(host + '.browser.BrowserActivity');
const locked = activity('org.lemma.browser.shell.PrivateWindowActivity');
const recents = '  * Recent #0: Task{a37 #87 type=standard A=10212:' + app + ' U=0 visible=true}\n';

test('workspace, browser and Private occupy one card regardless of stack order', () => {
  assert.equal(checkTask(browser + main, recents), '87');
  assert.equal(checkTask(locked + browser + main, recents, true), '87');
  assert.equal(checkTask(main + locked + browser, recents, true), '87');
});

test('a missing, duplicate or split window and an older browser card all fail the device check', () => {
  const all = browser + main + locked;
  for (const stack of [main + browser, all + main, all + browser, all + locked, all + activity(host + '.LemmaEntrance'),
    all.replace('t87}', 't78}')]) assert.throws(() => checkTask(stack, recents, true));
  for (const cards of ['', recents + recents, recents.replace(app, app + '.browser'), recents.replace('#87', '#76')]) {
    assert.throws(() => checkTask(all, cards, true));
  }
});
