import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import { JSDOM } from 'jsdom';

const java = readFileSync(new URL('../../src/main/java/io/github/mymayankyadav/lemma/browser/mini/WorkspaceBrowserSafety.java',
  import.meta.url), 'utf8');
const observer = java.match(/private static final String OBSERVE = """\n([\s\S]*?)\n\s*""";/)[1];
const layer = readFileSync(new URL('../../src/main/java/io/github/mymayankyadav/lemma/browser/mini/MiniBrowserLayer.java',
  import.meta.url), 'utf8');
const focusTutor = layer.match(/private static final String FOCUS_TUTOR = """\n([\s\S]*?)\n\s*""";/)[1];

const workspace = `
  <div class="v7-dock-fade" aria-hidden="true"></div>
  <div class="v7-pinned-dock v7-dock" data-surface-role="S1" data-v7-layer="overlay"
       data-inset="page" data-v7-navigation="true" role="complementary" aria-label="App controls">
    <div class="v7-dock-row">
      <nav class="v7-tabbar" aria-label="Main navigation"><a href="/lemma/">Today</a></nav>
      <button class="v7-capture" type="button" aria-label="Capture" aria-haspopup="dialog">Capture</button>
    </div>
  </div>
  <dialog id="approval" class="v7-sheet v7-sheet-full" aria-labelledby="approval-title"
          data-surface-role="S3" data-v7-layer="overlay"><h2 id="approval-title">Approval</h2></dialog>
  <dialog id="payment" class="v7-sheet" aria-labelledby="payment-title"
          data-surface-role="S5" data-v7-layer="overlay"><h2 id="payment-title">Payment confirmation</h2></dialog>
  <div id="choice" class="v7-popover" role="dialog" data-surface-role="S4" data-v7-layer="lifted">Choose view</div>`;

const captureBounds = [0.82, 0.91, 0.96, 0.98];

function fixture(t) {
  const { window } = new JSDOM(workspace, { url: 'https://localhost/lemma/p/example/tutor', runScripts: 'outside-only' });
  t.after(() => window.close());
  const { document } = window;
  Object.defineProperty(window, 'innerWidth', { value: 400 });
  Object.defineProperty(window, 'innerHeight', { value: 800 });
  const place = (element, left, top, width, height) => {
    const rect = new window.DOMRect(left, top, width, height);
    element.getBoundingClientRect = () => rect;
    element.getClientRects = () => [rect];
  };
  // jsdom implements DOM mutation and styles. The Android fixture supplies real layout and touch input.
  place(document.querySelector('.v7-dock'), 0, 720, 400, 80);
  place(document.querySelector('.v7-capture'), 328, 728, 56, 56);
  place(document.querySelector('#choice'), 100, 200, 250, 100);
  const reports = [];
  const port = { postMessage: message => reports.push(JSON.parse(message)), close() {} };
  const token = 'workspace-fixture';
  assert.equal(window.eval(`${observer}(${JSON.stringify(token)})`), true);
  window.dispatchEvent(new window.MessageEvent('message', { data: token, ports: [port] }));
  assert.equal(reports.length, 1, 'the native channel must receive an initial workspace report');
  return { document, reports, place, settle: () => new Promise(resolve => window.queueMicrotask(resolve)) };
}

test('the permanent Core dock and a nonmodal choice leave Capture and the mini browser available', t => {
  const { reports } = fixture(t);
  assert.deepEqual(reports.at(-1), { obscured: false, bounds: captureBounds });
});

test('a gallery specimen before the dock never supplies Capture bounds', async t => {
  const { document, reports, place, settle } = fixture(t);
  const specimen = document.createElement('span');
  specimen.className = 'v7-capture v7-capture-static';
  place(specimen, 40, 80, 48, 48);
  document.body.prepend(specimen);
  await settle();
  assert.deepEqual(reports.at(-1), { obscured: false, bounds: captureBounds });

  document.querySelector('.v7-dock').remove();
  await settle();
  assert.deepEqual(reports.at(-1), { obscured: false, bounds: null });
});

test('open Core approval and payment dialogs obscure the browser until the last dialog closes', async t => {
  const { document, reports, settle } = fixture(t);
  const approval = document.querySelector('#approval');
  const payment = document.querySelector('#payment');

  // Core's Sheet uses the native dialog's open attribute when showModal is unavailable.
  approval.open = true;
  await settle();
  assert.equal(reports.at(-1).obscured, true);

  payment.open = true;
  approval.open = false;
  await settle();
  assert.equal(reports.at(-1).obscured, true);

  payment.open = false;
  await settle();
  assert.deepEqual(reports.at(-1), { obscured: false, bounds: captureBounds });
});

test('visible S5 or ARIA modal surfaces obscure the browser and hidden surfaces release it', async t => {
  const { document, reports, settle } = fixture(t);
  const panel = document.querySelector('#choice');

  panel.setAttribute('data-surface-role', 'S5');
  await settle();
  assert.equal(reports.at(-1).obscured, true);

  panel.hidden = true;
  await settle();
  assert.equal(reports.at(-1).obscured, false);

  panel.removeAttribute('data-surface-role');
  panel.setAttribute('aria-modal', 'true');
  panel.hidden = false;
  await settle();
  assert.equal(reports.at(-1).obscured, true);

  panel.removeAttribute('aria-modal');
  await settle();
  assert.deepEqual(reports.at(-1), { obscured: false, bounds: captureBounds });
});

function tutorFixture(t, url) {
  const { window } = new JSDOM(`
    <textarea id="outside">Outside the composer</textarea>
    <div class="keyboard-composer" hidden><form class="composer"><textarea id="hidden"></textarea></form></div>
    <div class="keyboard-composer"><form class="composer">
      <textarea id="locked" readonly></textarea>
      <textarea id="answer"></textarea>
      <div id="rich" contenteditable="true" role="textbox" tabindex="0"></div>
    </form></div>`, { url, runScripts: 'outside-only' });
  t.after(() => window.close());
  for (const field of window.document.querySelectorAll('textarea, [role="textbox"]')) {
    field.getClientRects = () => [new window.DOMRect(0, 0, 36, 18)];
  }
  return window;
}

test('the native Tutor choice focuses only the visible editable composer on the current hash route', t => {
  const url = 'https://localhost/lemma/#/p/example/cp/first/tutor?from=mini';
  const window = tutorFixture(t, url);
  const { document } = window;
  window.eval(`${focusTutor}(${JSON.stringify(url)})`);
  assert.equal(document.activeElement.id, 'answer');

  document.getElementById('answer').style.visibility = 'hidden';
  window.eval(`${focusTutor}(${JSON.stringify(url)})`);
  assert.equal(document.activeElement.id, 'rich');
});

test('a queued Tutor focus is dropped after navigation and outside the workspace origin', t => {
  const tutor = 'https://localhost/lemma/#/p/example/tutor';
  const moved = tutorFixture(t, 'https://localhost/lemma/#/p/another/tutor');
  moved.eval(`${focusTutor}(${JSON.stringify(tutor)})`);
  assert.equal(moved.document.activeElement, moved.document.body);

  const foreign = 'https://example.invalid/lemma/#/p/example/tutor';
  const outside = tutorFixture(t, foreign);
  outside.eval(`${focusTutor}(${JSON.stringify(foreign)})`);
  assert.equal(outside.document.activeElement, outside.document.body);
});
