import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import test from 'node:test';
import { JSDOM } from 'jsdom';

const safetySource = new URL('../../src/main/java/io/github/mymayankyadav/lemma/browser/mini/WorkspaceBrowserSafety.java',
  import.meta.url);
const java = readFileSync(safetySource, 'utf8');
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

// Use the production Java implementation. Android's clock, WebView and ports are
// deterministic host doubles. Only the fixed, unobscured observer reply is needed.
test('workspace replies keep the same channel through 4000 ms, then silence closes it', t => {
  const dir = mkdtempSync(join(tmpdir(), 'workspace-heartbeat-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const sources = [fileURLToPath(safetySource)];
  function source(pkg, name, body) {
    const path = join(dir, name + '.java');
    writeFileSync(path, 'package ' + pkg + ';\n' + body);
    sources.push(path);
  }
  source('android.os', 'SystemClock', `
    public class SystemClock {
      public static long now;
      public static long elapsedRealtime() { return now; }
    }`);
  source('android.net', 'Uri', `
    public record Uri(String value) {
      public static Uri parse(String value) { return new Uri(value); }
    }`);
  source('android.webkit', 'WebMessage', `
    public record WebMessage(String getData, WebMessagePort[] ports) {
      public WebMessage(String data) { this(data, null); }
    }`);
  source('android.webkit', 'WebMessagePort', `
    public class WebMessagePort {
      public abstract static class WebMessageCallback {
        public abstract void onMessage(WebMessagePort port, WebMessage message);
      }
      private WebMessageCallback callback;
      public boolean closed;
      public String lastSent;
      public void setWebMessageCallback(WebMessageCallback value) { callback = value; }
      public void postMessage(WebMessage message) { lastSent = message.getData(); }
      public void close() { closed = true; }
      public void reply() { callback.onMessage(this, new WebMessage(org.json.JSONObject.REPLY)); }
    }`);
  source('android.webkit', 'WebView', `
    import android.os.SystemClock;
    public class WebView {
      public WebMessagePort port;
      private Runnable poll;
      private long due;
      public String url = "https://localhost/lemma/";
      public int progress = 100;
      public String getUrl() { return url; }
      public int getProgress() { return progress; }
      public void evaluateJavascript(String script, java.util.function.Consumer<String> installed) {
        installed.accept("true");
      }
      public WebMessagePort[] createWebMessageChannel() {
        port = new WebMessagePort();
        return new WebMessagePort[] { port, new WebMessagePort() };
      }
      public void postWebMessage(WebMessage message, android.net.Uri origin) {}
      public void postDelayed(Runnable run, long delay) {
        if (delay != 250 || poll != null) throw new AssertionError("Expected one 250 ms check");
        poll = run;
        due = SystemClock.now + delay;
      }
      public void removeCallbacks(Runnable run) { if (run == poll) poll = null; }
      public void advance(long elapsed) {
        SystemClock.now += elapsed;
        if (SystemClock.now < due) throw new AssertionError("Early poll");
        var next = poll;
        poll = null;
        next.run();
      }
    }`);
  source('org.json', 'JSONException', 'public class JSONException extends Exception {}');
  source('org.json', 'JSONObject', String.raw`
    public class JSONObject {
      public static final String REPLY = "{\"obscured\":false}";
      public JSONObject(String text) throws JSONException { if (!REPLY.equals(text)) throw new JSONException(); }
      public static String quote(String text) { return "\"" + text + "\""; }
      public Object opt(String key) { return "obscured".equals(key) ? Boolean.FALSE : null; }
      public Bounds optJSONArray(String key) { return null; }
      public interface Bounds { int length(); double getDouble(int index); }
    }`);
  const pkg = 'io.github.mymayankyadav.lemma.browser.mini';
  source(pkg, 'HeartbeatTest', `
    import android.os.SystemClock;
    import android.webkit.WebView;
    public class HeartbeatTest {
      public static void main(String[] args) {
        for (boolean navigate : new boolean[] { true, false }) {
          var web = new WebView();
          try (var safety = new WorkspaceBrowserSafety(web, WorkspaceBrowserSafety::isWorkspaceUrl, ignored -> {})) {
            safety.resume();
            web.port.reply();
            assert safety.ready();
            if (navigate) web.url += "different";
            else web.progress = 99;
            safety.verifyDocument();
            assert web.port.closed && !safety.ready() : "Document changes must disconnect immediately";
          }
        }
        for (int age : new int[] { 3999, 4000, 4001, 4250 }) {
          SystemClock.now = 10000;
          var web = new WebView();
          var changes = new java.util.ArrayList<Boolean>();
          try (var safety = new WorkspaceBrowserSafety(web, WorkspaceBrowserSafety::isWorkspaceUrl,
              status -> changes.add(status.obscured()))) {
            safety.resume();
            var original = web.port;
            long epoch = safety.documentEpoch();
            original.reply();
            for (int i = 0; i < 7; i++) web.advance(250);
            assert safety.ready() && !original.closed : "Lost the live workspace within 1750 ms";
            original.reply(); // The deadline runs from this reply, not connection time.
            for (int i = 0; i < 6; i++) web.advance(250);
            original.lastSent = null;
            web.advance(age - 1500); // One delayed poll per independent scenario.
            if (age <= 4000) {
              assert web.port == original && !original.closed && "check".equals(original.lastSent) : age;
              assert safety.documentEpoch() == epoch && safety.ready() : age;
              assert changes.equals(java.util.List.of(false)) : changes;
            } else {
              assert original.closed && "close".equals(original.lastSent) && web.port != original : age;
              assert safety.documentEpoch() != epoch && !safety.ready() : age;
              assert changes.equals(java.util.List.of(false, true)) : changes;
              original.reply(); // A delayed callback cannot revive the old channel.
              assert !safety.ready();
              web.port.reply();
              assert safety.ready() && changes.equals(java.util.List.of(false, true, false));
            }
          }
        }
      }
    }`);
  execFileSync('javac', ['--release', '17', '-d', dir, ...sources]);
  execFileSync('java', ['-ea', '-cp', dir, pkg + '.HeartbeatTest']);
});

test('Options requires the resized Capture square and the drawn target on the original document', () => {
  const dir = mkdtempSync(join(tmpdir(), 'mini-options-'));
  try {
    const source = fileURLToPath(new URL(
      '../../src/androidTest/java/io/github/mymayankyadav/lemma/browser/mini/MiniOptionsFrame.java', import.meta.url));
    const probe = join(dir, 'OptionsProbe.java');
    writeFileSync(probe, `package io.github.mymayankyadav.lemma.browser.mini;
      public final class OptionsProbe {
        public static void main(String[] args) {
          float width = 48f / 411;
          float oldHeight = 48f / 800;
          float currentHeight = 48f / 385;
          assert MiniOptionsFrame.currentCapture(411, 800, width, oldHeight);
          assert !MiniOptionsFrame.currentCapture(411, 385, width, oldHeight);
          assert MiniOptionsFrame.currentCapture(411, 385, width, currentHeight);
          assert !MiniOptionsFrame.currentCapture(411, 385, 0, 0);
          var frame = new MiniOptionsFrame<Integer>(7);
          assert frame.current(7, 185) == null;
          frame.onDraw(7, 185);
          assert frame.current(7, 156) == null;
          frame.onDraw(7, 156);
          assert frame.current(7, 156) == 156;
          assert frame.current(7, null) == null;
          assert frame.current(8, 156) == null;
          frame.onDraw(8, 156);
          assert frame.current(8, 156) == null && frame.current(7, 156) == null;
        }
      }`);
    execFileSync('javac', ['--release', '17', '-d', dir, source, probe]);
    execFileSync('java', ['-ea', '-cp', dir, 'io.github.mymayankyadav.lemma.browser.mini.OptionsProbe']);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('a resize report moves floating Options and invalidates the previously drawn target', t => {
  const { document, reports, place } = fixture(t);
  const window = document.defaultView;
  // MiniBrowserHostInstrumentation's 48px CSS square, 17px from the right and 37px from the bottom.
  function resize(height) {
    Object.defineProperty(window, 'innerWidth', { value: 411 });
    Object.defineProperty(window, 'innerHeight', { value: height });
    place(document.querySelector('.v7-capture'), 346, height - 85, 48, 48);
    const count = reports.length;
    window.dispatchEvent(new window.Event('resize'));
    assert.equal(reports.length, count + 1, 'the workspace must publish the new Capture projection');
    const { bounds, obscured } = reports.at(-1);
    assert.equal(obscured, false);
    assert.deepEqual(bounds, [346 / 411, (height - 85) / height, 394 / 411, (height - 37) / height]);
    return bounds;
  }
  const before = resize(800);
  const after = resize(385);

  const dir = mkdtempSync(join(tmpdir(), 'mini-options-resize-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const sources = [
    fileURLToPath(new URL('MiniBrowserHostLayout.java', safetySource)),
    fileURLToPath(new URL('MiniBrowserKit.java', safetySource)),
    fileURLToPath(new URL(
      '../../src/androidTest/java/io/github/mymayankyadav/lemma/browser/mini/MiniOptionsFrame.java', import.meta.url)),
  ];
  function source(name, body) {
    const path = join(dir, name + '.java');
    writeFileSync(path, body);
    sources.push(path);
  }
  // Only Android types referenced by the Kit interface. Placement uses the real host layout.
  source('KeyEvent', 'package android.view; public class KeyEvent {}');
  source('View', 'package android.view; public class View {}');
  source('Color', 'package android.graphics; public class Color { public static final int TRANSPARENT = 0; }');
  const pkg = 'io.github.mymayankyadav.lemma.browser.mini';
  source('ResizeProbe', `package ${pkg};
    import ${pkg}.MiniBrowserHostLayout.Frame;

    public class ResizeProbe {
      record Target(Frame hit, Frame capture) {}
      static Target project(String[] reports, int start, boolean current) {
        float left = Float.parseFloat(reports[start]);
        float top = Float.parseFloat(reports[start + 1]);
        float right = Float.parseFloat(reports[start + 2]);
        float bottom = Float.parseFloat(reports[start + 3]);
        assert MiniOptionsFrame.currentCapture(411, 385, right - left, bottom - top) == current;
        // Both reports reach the same short viewport. Model the workspace's minimum
        // reservation and 16px Large card margins at unit density with a 24px top inset.
        int reserve = Math.max(56, (int) Math.ceil(385 * (1f - top)));
        var viewport = MiniBrowserHostLayout.browser(411, 385, 0, 24, 0, 0, reserve, false);
        var card = new Frame(16, 16, viewport.width() - 16, viewport.height() - 16);
        var capture = new Frame((int) Math.floor(411 * left), (int) Math.floor(385 * top) - viewport.top(),
            (int) Math.ceil(411 * right), (int) Math.ceil(385 * bottom) - viewport.top());
        var hit = MiniBrowserHostLayout.floatingOptions(card, capture, viewport.width(), viewport.height(), 48, 4);
        assert hit != null && hit.width() == 48 && hit.height() == 48;
        assert hit.fits(viewport.width(), viewport.height()) && !hit.intersects(capture);
        return new Target(hit, capture);
      }
      public static void main(String[] args) {
        var stale = project(args, 0, false);
        var fresh = project(args, 4, true);
        int oldCenter = (stale.hit.top() + stale.hit.bottom()) / 2;
        assert oldCenter >= fresh.hit.bottom() : "the old tap would miss the corrected button";
        var frame = new MiniOptionsFrame<Target>(7);
        frame.onDraw(7, stale);
        assert frame.current(7, fresh) == null;
        frame.onDraw(7, fresh);
        assert frame.current(7, new Target(fresh.hit, stale.capture)) == null;
        var measured = project(args, 4, true);
        assert frame.current(7, measured) == measured : "independently measured equal bounds must work";
        assert frame.current(8, measured) == null;
      }
    }`);
  execFileSync('javac', ['--release', '17', '-d', dir, ...sources]);
  execFileSync('java', ['-ea', '-cp', dir, pkg + '.ResizeProbe', ...before.map(String), ...after.map(String)]);
});
