import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import { runInNewContext } from 'node:vm';

const assets = new URL('../../src/canary/assets/lemma-personal-media/', import.meta.url);
const script = readFileSync(new URL('inline-video.js', assets), 'utf8');
const manifest = JSON.parse(readFileSync(new URL('manifest.json', assets), 'utf8'));

function mediaDocument({ topLevel = true } = {}) {
  const document = new EventTarget();
  const window = new EventTarget();
  window.top = topLevel ? window : {};
  let videos = [];
  let samples = 0;
  const ports = [];
  let observer;
  let mutation;
  const frames = [];
  document.getElementsByTagName = name => {
    assert.equal(name, 'video');
    samples++;
    return videos;
  };
  runInNewContext(script, {
    document,
    window,
    HTMLMediaElement: { HAVE_CURRENT_DATA: 2 },
    getComputedStyle: video => ({ visibility: video.visibility ?? 'visible' }),
    MutationObserver: class {
      constructor(callback) { mutation = callback; }
      observe() { observer = mutation; }
      disconnect() { observer = undefined; }
    },
    requestAnimationFrame: callback => frames.push(callback),
    cancelAnimationFrame: id => { frames[id - 1] = null; },
    browser: { runtime: { connectNative(name) {
      assert.equal(name, 'lemma.personal_playback');
      const port = {
        out: [],
        onMessage: { addListener(callback) { port.receive = callback; } },
        onDisconnect: { addListener(callback) { port.disconnected = callback; } },
        postMessage(message) { port.out.push(message); },
        disconnect() { port.disconnected(); },
      };
      ports.push(port);
      return port;
    } } },
  });
  return {
    document, window, ports, samples: () => samples,
    videos(next) { videos = next; },
    mutation() { observer?.(); },
    frame() { frames.shift()?.(); },
  };
}

const inline = () => ({ paused: false, ended: false, seeking: false, readyState: 3, videoWidth: 96,
  videoHeight: 54, getClientRects: () => [{}] });

test('the observer excludes private tabs and waits for a native document grant in each frame', () => {
  assert.equal(manifest.incognito, 'not_allowed');
  assert.ok(manifest.content_scripts.every(entry => entry.all_frames === true));
  const page = mediaDocument();
  assert.equal(page.ports.length, 1);
  page.videos([inline()]);
  page.document.dispatchEvent(new Event('playing'));
  assert.equal(page.samples(), 0);
  page.ports[0].receive({ type: 'observe' });
  assert.deepEqual(page.ports[0].out, ['1']);
});

test('an embedded frame reports its own decoded playback only until its native port retires', () => {
  const frame = mediaDocument({ topLevel: false });
  const [port] = frame.ports;
  const video = inline();
  frame.videos([video]);
  frame.document.dispatchEvent(new Event('playing'));
  assert.equal(frame.samples(), 0);
  assert.deepEqual(port.out, []);
  port.receive({ type: 'observe' });
  assert.deepEqual(port.out, ['1']);
  port.receive({ type: 'close' });
  video.paused = true;
  frame.document.dispatchEvent(new Event('pause'));
  assert.deepEqual(port.out, ['1']);
  assert.equal(frame.samples(), 1);
});

test('the only message is a changed boolean for current, displayed video with decoded frames', () => {
  const page = mediaDocument();
  const [port] = page.ports;
  const video = inline();
  page.videos([{ ...inline(), videoWidth: 0 }, { ...inline(), visibility: 'hidden' }, { ...inline(), paused: true }]);
  port.receive({ type: 'observe' });
  assert.deepEqual(port.out, ['0']);
  page.videos([video]);
  page.document.dispatchEvent(new Event('playing'));
  page.document.dispatchEvent(new Event('resize'));
  assert.deepEqual(port.out, ['0', '1']);
  video.paused = true;
  page.document.dispatchEvent(new Event('pause'));
  assert.deepEqual(port.out, ['0', '1', '0']);
});

test('removal clears playback and navigating retires the old document port', () => {
  const page = mediaDocument();
  const [before] = page.ports;
  page.videos([inline()]);
  before.receive({ type: 'observe' });
  page.videos([]);
  page.mutation();
  page.frame();
  assert.deepEqual(before.out, ['1', '0']);
  page.window.dispatchEvent(new Event('pagehide'));
  page.window.dispatchEvent(new Event('pageshow'));
  assert.equal(page.ports.length, 2);
  const after = page.ports[1];
  before.receive({ type: 'observe' });
  page.videos([inline()]);
  page.document.dispatchEvent(new Event('playing'));
  assert.deepEqual(before.out, ['1', '0']);
  assert.deepEqual(after.out, []);
  after.receive({ type: 'observe' });
  assert.deepEqual(after.out, ['1']);
});
