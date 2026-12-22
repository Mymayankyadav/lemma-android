// walk/screens/pass.mjs (VP00 round 2): the parts of the screens pass that need no device: how a screen is described,
// what discovery leaves to the catalogue, the native calls' plugins, the local test session, and the pass's own loop
// with a walk that has run out of time. Run: node --test walk/test/*.test.mjs
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import test from 'node:test';
import vm from 'node:vm';
import {summaryMarkdown} from '../screens/catalogue.mjs';
import {NEVER, clicksAfter, controlKey, controlsOf, coveredAfter, describeAction, describeHow, fakeSessionArgs, freshRow, labelKey,
  pluginOf, runScreens, timerState, touchesPrivate, walkOrder, withHelpers} from '../screens/pass.mjs';
import {parseDump} from '../screens/findings.mjs';

const doc = JSON.parse(readFileSync(new URL('../screens.json', import.meta.url), 'utf8'));
const byId = id => doc.screens.find(entry => entry.id === id);

test('withHelpers defines window.__walk once and returns the expression', () => {
  const context = vm.createContext({window: {}});
  context.window.window = context.window;
  assert.equal(vm.runInContext(withHelpers('typeof window.__walk.measure'), context), 'function');
  const first = context.window.__walk;
  assert.equal(vm.runInContext(withHelpers('1 + 1'), context), 2);
  assert.equal(context.window.__walk, first, 'the helpers are not injected again');
});

test('describeHow says how the walk reaches a screen', () => {
  assert.match(describeHow(byId('focus-running')), /^go to \/\?quick=1; then press the control named \/\^Start focus\$\/ in the open sheet/);
  assert.match(describeHow(byId('mini-floating-reader')), /go to \/read and follow the link to \/\^\/read\/\[\^\/\?\]\+\/, then LemmaLife\.browserPeek/);
  assert.match(describeHow(byId('share-image-to-ask')), /^share share-image\.png \(image\/png\) to Ask Claude$/);
  assert.match(describeHow(byId('launcher-shortcuts')), /press and hold Lemma Canary/);
  assert.match(describeHow(byId('phone-data-signed-out')), /^clear the session, then LemmaLife\.phoneDataOpen/);
  assert.match(describeHow(byId('phone-data')), /LemmaLife\.phoneDataOpen with a local test session/);
  assert.match(describeHow(byId('browser-menu-history')), /^open \{origin\}\/article\.html in the browser with a link; then Menu › History$/);
  assert.equal(describeAction({key: 4}), 'press key 4 (Back)');
  assert.equal(describeAction({click: 'More', optional: true}), 'press the control named /More/ (if there)');
  assert.equal(describeAction({call: 'LemmaNative.requestNotifications', nowait: true}),
    'LemmaNative.requestNotifications (not waiting for its answer)');
});

test('every reachable screen of walk/screens.json has a description', () => {
  for (const entry of doc.screens.filter(item => item.unreached === undefined)) {
    const how = describeHow(entry);
    assert.ok(/^(go to|tap|open|start|share|clear|LemmaLife|press|set)/.test(how) && !how.includes('undefined') && !how.includes('{"'),
      `${entry.id}: ${how}`);
  }
});

test('the native calls go to their plugin', () => {
  assert.deepEqual(pluginOf('setSession'), ['LemmaNative', 'setSession']);
  assert.deepEqual(pluginOf('timerUpdate'), ['LemmaNative', 'timerUpdate']);
  assert.deepEqual(pluginOf('requestNotifications'), ['LemmaNative', 'requestNotifications']);
  assert.deepEqual(pluginOf('phoneDataOpen'), ['LemmaLife', 'phoneDataOpen']);
  assert.deepEqual(pluginOf('browserPeek'), ['LemmaLife', 'browserPeek']);
  assert.deepEqual(pluginOf('LemmaNative.notificationStatus'), ['LemmaNative', 'notificationStatus']);
});

test('discovery leaves out what the catalogue already names', () => {
  const menu = coveredAfter(doc, byId('browser-menu'));
  for (const row of ['bookmarks', 'history', 'translate', 'site information', 'new private tab', 'save options']) {
    assert.ok(menu.has(row), row);
  }
  assert.ok(!menu.has('reload'));
  assert.equal(labelKey('Translate…'), 'translate');
  assert.equal(labelKey('Share...'), 'share');
  const tabs = coveredAfter(doc, byId('browser-tab-switcher-menu'));
  assert.ok(tabs.has('show as list'));
  const media = coveredAfter(doc, byId('browser-media-menu'));
  assert.ok(media.has('picture-in-picture'));
});

test('discovery never turns on Private for new tabs, which would send the walk\'s next links there', () => {
  for (const label of ['Open new tabs in Private', 'Open new tabs in Private, Off']) assert.match(label, NEVER);
  for (const label of ['New Private tab', 'Private tabs', 'Tab groups']) assert.doesNotMatch(label, NEVER);
});

test('controlsOf reads the labelled controls outside a page', () => {
  const xml = `<hierarchy><node class="android.widget.FrameLayout" bounds="[0,0][1080,2400]">
    <node class="android.widget.Button" text="Expand menu" clickable="true" enabled="true" bounds="[0,2000][540,2100]" />
    <node class="android.widget.ImageButton" content-desc="Reload" clickable="true" enabled="true" bounds="[540,2000][1080,2100]" />
    <node class="android.widget.ImageButton" content-desc="" clickable="true" enabled="true" bounds="[0,0][10,10]" />
    <node class="android.widget.Button" text="Disabled" clickable="true" enabled="false" bounds="[0,100][100,200]" />
    <node class="org.mozilla.geckoview.GeckoView" bounds="[0,200][1080,1800]">
      <node class="android.view.View" text="A link in the page" clickable="true" bounds="[0,300][500,400]" />
    </node></node></hierarchy>`;
  assert.deepEqual(controlsOf(xml).map(control => control.label), ['Expand menu', 'Reload']);
  assert.deepEqual(controlsOf(xml)[0].box, [0, 2000, 540, 2100]);
});

test('the crawl leaves to other entries the app controls they press next from the same route', () => {
  const small = {screens: [
    {id: 'today', area: 'web', name: 'Today', open: {route: '/'}},
    {id: 'today-more', area: 'web', name: 'More', open: {route: '/'}, steps: [{click: '^More$'}]},
    {id: 'today-more-sort', area: 'web', name: 'Sort', open: {route: '/'}, steps: [{click: '^More$'}, {click: '^Sort'}]},
    {id: 'review-start', area: 'web', name: 'Start', open: {route: '/review'}, steps: [{click: '^Start'}]},
    {id: 'today-gone', area: 'web', name: 'Gone', open: {route: '/'}, steps: [{click: '^Gone$'}], unreached: 'not yet', kind: 'no-screen'},
  ]};
  const [today, more] = small.screens;
  assert.deepEqual(clicksAfter(small, today).map(String), ['/^More$/i']);
  assert.deepEqual(clicksAfter(small, more).map(String), ['/^Sort/i']);
  // The catalogue: Today's More menu is its own entry, so the crawl of Today does not capture it again.
  const covered = clicksAfter(doc, byId('today'));
  assert.ok(covered.length > 0);
  for (const pattern of covered) assert.ok(pattern instanceof RegExp);
});

test('freshRow finds the row a menu brought on screen, not the control of that name under it', () => {
  const toolbar = `<node class="android.widget.ImageButton" content-desc="Site information" clickable="true" bounds="[0,63][126,189]" />
    <node class="android.widget.Button" content-desc="1 tabs" clickable="true" bounds="[800,63][926,189]" />`;
  const before = new Set(parseDump(`<hierarchy>${toolbar}</hierarchy>`).map(controlKey));
  const menu = parseDump(`<hierarchy>${toolbar}
    <node class="android.widget.LinearLayout" content-desc="Site information" clickable="true" bounds="[40,900][1040,1020]">
      <node class="android.widget.TextView" text="Site information" bounds="[100,930][600,990]" /></node>
    <node class="android.widget.TextView" text="Site information and permissions" bounds="[100,1030][900,1090]" />
    <node class="android.widget.TextView" text="Settings" clickable="true" bounds="[40,1100][1040,1220]" /></hierarchy>`);
  assert.deepEqual(freshRow(menu, 'Site information', before).box, [100, 930, 600, 990], 'the row\'s own text, not the toolbar');
  assert.equal(freshRow(menu, 'Site information').box.join(','), '100,930,600,990');
  assert.equal(freshRow(menu, 'settings', before).text, 'Settings');
  assert.equal(freshRow(menu, '1 tabs', before), undefined, 'a toolbar control is never a row');
  assert.equal(controlKey({text: ' Reload ', box: [1, 2, 3, 4]}), 'Reload|1,2,3,4');
});

test('only controls of one layer can be drawn over each other', () => {
  const context = vm.createContext({window: {}});
  context.window.window = context.window;
  const overlaps = vm.runInContext(withHelpers('window.__walk.overlaps'), context);
  const box = (left, top, width, height) => ({left, top, width, height, right: left + width, bottom: top + height});
  const element = (name, layer = null, inside = []) => ({name, contains: other => other === element || inside.includes(other),
    closest: () => layer});
  const menu = {name: 'menu'};
  const pageButton = element('page button');
  const otherPageButton = element('another page button');
  const menuItem = element('menu item', menu);
  const nested = element('a button in the page button');
  const parent = element('the page button holding it', null, [nested]);
  const pairs = overlaps([
    {el: pageButton, box: box(0, 0, 100, 48)},
    {el: otherPageButton, box: box(10, 4, 100, 48)},
    {el: menuItem, box: box(0, 0, 100, 48)},
    {el: parent, box: box(0, 200, 300, 48)},
    {el: nested, box: box(10, 204, 44, 44)},
  ]);
  assert.deepEqual([...pairs].map(([a, b]) => `${a.el.name} / ${b.el.name}`), ['page button / another page button']);
});

test('the local test session is a first-party session no server accepts', () => {
  const args = fakeSessionArgs(1_800_000_000);
  assert.equal(args.url, 'https://yemqnhnztlbyxmjxidis.supabase.co');
  assert.equal(args.expiresAt, (1_800_000_000 + 7200) * 1000);
  const [head, body, signature] = args.accessToken.split('.');
  assert.equal(JSON.parse(Buffer.from(head, 'base64url')).alg, 'none');
  const claims = JSON.parse(Buffer.from(body, 'base64url'));
  assert.equal(claims.sub, args.ownerId);
  assert.equal(claims.role, 'authenticated');
  assert.equal(claims.aud, 'authenticated');
  assert.equal(claims.iss, `${args.url}/auth/v1`);
  assert.equal(signature, 'walk');
  const timer = timerState('running', 1_000);
  assert.equal(timer.status, 'running');
  assert.equal(timer.phaseEndsAt, 1_000 + 25 * 60_000);
});

test('walkOrder puts the screens that clear the app last, touchesPrivate finds private browsing', () => {
  const order = walkOrder(doc.screens.filter(entry => entry.area === 'native')).map(entry => entry.id);
  const fresh = doc.screens.filter(entry => entry.open?.fresh).map(entry => entry.id);
  assert.deepEqual(order.slice(-fresh.length), fresh);
  assert.ok(touchesPrivate(byId('browser-private-search')));
  assert.ok(touchesPrivate(byId('browser-private-tabs')));
  assert.ok(!touchesPrivate(byId('browser-menu-history')));
});

test('a pass out of time lists every screen with the reason, and the listed ones with theirs', async () => {
  const entries = ['browser-page', 'browser-error-tls', 'browser-menu'].map(byId);
  const w = {stopReason: () => 'out-of-time', app: {cleared: false, pid: '1', views: 0}, screen: () => ({dpi: 420}),
    sh: () => '', pkg: 'io.github.mymayankyadav.lemma.canary'};
  let calls = 0;
  const rows = await runScreens(w, {doc, entries, device: 'phone', mode: 'night', out: '/nonexistent', onRow: () => { calls += 1; }});
  assert.equal(calls, 0);
  assert.deepEqual(rows.map(item => [item.id, item.status, item.kind]), [['browser-page', 'unreached', 'out-of-time'],
    ['browser-error-tls', 'unreached', 'no-screen'], ['browser-menu', 'unreached', 'out-of-time']]);
  assert.equal(rows[0].compare, 'v12/png/night/v9-b01-toolbar-phone.png');
  assert.match(rows[0].how, /article\.html/);
});

test('the summary keeps its findings table short', () => {
  const screens = Array.from({length: 5}, (_, index) => ({id: `s${index}`, name: 'S', device: 'phone', mode: 'day',
    status: 'reached', frame: null, findings: [{rule: 'target-44', count: 1, examples: ['button']}]}));
  const merged = {summary: {screens: 5, screensReached: 5, captures: 5, reached: 5, unreached: 0, withFrame: 0, withoutFrame: 5,
    reachedWithFrame: 0, reachedWithoutFrame: 5, unreachedWithFrame: 0, unreachedWithoutFrame: 0, unreachedBy: {}, blank: 0,
    secure: 0, discovered: 0, discoveredReached: 0, withFindings: 5, findings: {'target-44': 5}}, screens};
  const text = summaryMarkdown(merged, {findingRows: 2});
  assert.equal((text.match(/^\| s\d \| phone day \|/gm) ?? []).length, 2);
  assert.match(text, /3 more captures with findings are in screens\.json/);
});
