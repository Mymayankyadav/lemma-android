const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const { test } = require('node:test');
const { runInNewContext } = require('node:vm');

const web = join(__dirname, '..', 'web');
const html = readFileSync(join(web, 'index.html'), 'utf8');
const script = readFileSync(join(web, 'navigation.js'), 'utf8');

function load(fragment = '') {
  const sections = [...html.matchAll(
    /<section data-screen="([^"]+)" aria-labelledby="([^"]+)"( hidden)?>[\s\S]*?<h1 id="\2" tabindex="-1">([^<]+)<\/h1>/g,
  )].map(([, id, headingId, hidden, label]) => {
    const heading = { id: headingId, textContent: label, focus() { document.activeElement = heading; } };
    return {
      dataset: { screen: id },
      hidden: Boolean(hidden),
      querySelector() { return heading; },
      querySelectorAll() { return forwardLinks[id] ?? []; },
    };
  });
  const tabs = [...html.matchAll(/<a href="#([^"]+)" data-tab="\1"/g)].map(([, tab]) => ({
    dataset: { tab },
    attrs: new Map(),
    setAttribute(key, value) { this.attrs.set(key, value); },
    removeAttribute(key) { this.attrs.delete(key); },
  }));
  const docEvents = {};
  const windowEvents = {};
  const media = {};
  const entries = [{ hash: fragment, state: null }];
  let index = 0;
  const location = { hash: fragment };
  const document = {
    documentElement: { dataset: {}, style: {} },
    querySelectorAll(selector) { return selector === '[data-screen]' ? sections : tabs; },
    addEventListener(event, handler) { docEvents[event] = handler; },
  };
  function fixtureLink(hash, back = false) {
    return {
      hash,
      hasAttribute(name) { return name === 'data-back' && back; },
      focus() { document.activeElement = this; },
    };
  }
  const forwardLinks = {
    today: [fixtureLink('#life')],
    life: [fixtureLink('#activity')],
    activity: [fixtureLink('#activity/library-workshop')],
  };
  const window = {
    matchMedia(query) {
      const result = { matches: false, addEventListener(event, handler) { result[event] = handler; } };
      media[query] = result;
      return result;
    },
    scrollTo() {},
    addEventListener(event, handler) { windowEvents[event] = handler; },
  };
  const history = {
    get state() { return entries[index].state; },
    get length() { return entries.length; },
    replaceState(state, title, hash) {
      entries[index] = { state, hash };
      location.hash = hash;
    },
    pushState(state, title, hash) {
      entries.splice(index + 1, entries.length, { state, hash });
      index += 1;
      location.hash = hash;
    },
    back() {
      if (index === 0) return;
      index -= 1;
      location.hash = entries[index].hash;
      windowEvents.popstate();
      windowEvents.hashchange();
    },
  };
  runInNewContext(script, { document, history, location, window });
  function click(hash, back = false, modifiers = {}) {
    const link = fixtureLink(hash, back);
    const event = {
      button: 0,
      target: { closest() { return link; } },
      defaultPrevented: false,
      preventDefault() { this.defaultPrevented = true; },
      ...modifiers,
    };
    docEvents.click(event);
    return event.defaultPrevented;
  }
  return { document, sections, tabs, history, location, media, click, androidBack: window.lemmaCanaryBack, setNativeTheme: window.lemmaCanarySetTheme };
}

function visible(app, route, title) {
  assert.deepEqual(
    app.sections.filter((section) => !section.hidden).map((section) => section.dataset.screen),
    [route],
  );
  assert.equal(app.location.hash, '#' + route);
  assert.equal(app.document.title, title + ' · Lemma');
}

test('Today, Life, Activity and event details support in-page and history Back', () => {
  const app = load();
  visible(app, 'today', 'Today');
  assert.equal(app.tabs[0].attrs.get('aria-current'), 'page');
  app.click('#life');
  visible(app, 'life', 'Life');
  assert.equal(app.document.activeElement.id, 'life-title');
  app.click('#activity');
  visible(app, 'activity', 'Activity');
  app.click('#activity/library-workshop');
  visible(app, 'activity/library-workshop', 'Evening library workshop');
  assert.equal(app.tabs[1].attrs.get('aria-current'), 'location');
  assert.equal(app.history.length, 4);

  app.click('#activity', true);
  visible(app, 'activity', 'Activity');
  assert.equal(app.document.activeElement.hash, '#activity/library-workshop');
  app.history.back();
  visible(app, 'life', 'Life');
  assert.equal(app.document.activeElement.hash, '#activity');
  app.history.back();
  visible(app, 'today', 'Today');
  assert.equal(app.document.activeElement.hash, '#life');
  assert.equal(app.history.length, 4);
});

test('the parent link works from a direct event entry without adding history', () => {
  const app = load('#activity/library-workshop');
  visible(app, 'activity/library-workshop', 'Evening library workshop');
  app.click('#activity', true);
  visible(app, 'activity', 'Activity');
  assert.equal(app.history.length, 1);
});

test('invalid routes reset to Today and modification keys retain link behavior', () => {
  const app = load('#missing');
  visible(app, 'today', 'Today');
  assert.equal(app.click('#life', false, { ctrlKey: true }), false);
  assert.equal(app.history.length, 1);
  assert.equal(app.click('#today'), true);
  assert.equal(app.history.length, 1);
});

test('system appearance and high contrast update the pinned token selectors', () => {
  const app = load();
  const root = app.document.documentElement.dataset;
  assert.equal(root.theme, 'graph');
  assert.equal(root.contrast, undefined);
  const dark = app.media['(prefers-color-scheme: dark)'];
  const contrast = app.media['(prefers-contrast: more)'];
  dark.matches = contrast.matches = true;
  dark.change();
  assert.equal(root.theme, 'graph-night');
  assert.equal(root.contrast, 'high');
  contrast.matches = false;
  contrast.change();
  assert.equal(root.contrast, undefined);
});

test('each fixture route has an href, and the shell declares the offline CSP', () => {
  const app = load();
  for (const route of app.sections) {
    assert.ok(html.includes('href="#' + route.dataset.screen + '"'));
  }
  assert.match(html, /http-equiv="Content-Security-Policy" content="[^"]*connect-src 'none'/);
  assert.doesNotMatch(html, /<script(?! src="navigation\.js" defer><\/script>)/);
  assert.doesNotMatch(html, /(?:src|href)="(?:https?:)?\/\//);
});


test('native Back exits Today after a dock jump from details', () => {
  const app = load();
  for (const route of ['life', 'activity', 'activity/library-workshop', 'today']) app.click('#' + route);
  visible(app, 'today', 'Today');
  assert.equal(app.history.length, 5);
  assert.equal(app.androidBack(), false);
  visible(app, 'today', 'Today');
});

test('native Back follows the exact parent chain from nested and direct entry', () => {
  for (const from of ['', '#activity/library-workshop']) {
    const app = load(from);
    if (!from) for (const route of ['life', 'activity', 'activity/library-workshop']) app.click('#' + route);
    for (const [route, title] of [['activity', 'Activity'], ['life', 'Life'], ['today', 'Today']]) {
      assert.equal(app.androidBack(), true);
      visible(app, route, title);
    }
    assert.equal(app.androidBack(), false);
  }
});

test('native Back does not reopen details after jumping to the Life dock', () => {
  const app = load('#activity/library-workshop');
  app.click('#life');
  assert.equal(app.androidBack(), true);
  visible(app, 'today', 'Today');
  assert.equal(app.androidBack(), false);
});


test('the Android theme hint overrides a stale WebView preference without changing contrast settings', () => {
  const app = load();
  const root = app.document.documentElement;
  const dark = app.media['(prefers-color-scheme: dark)'];
  dark.matches = true;
  dark.change();
  assert.equal(root.dataset.theme, 'graph-night');
  app.setNativeTheme('light');
  assert.equal(root.dataset.theme, 'graph');
  assert.equal(root.style.colorScheme, 'light');
  dark.change();
  assert.equal(root.dataset.theme, 'graph');
  app.setNativeTheme('dark');
  assert.equal(root.dataset.theme, 'graph-night');
  app.setNativeTheme('unsupported');
  assert.equal(root.style.colorScheme, 'dark');
});
