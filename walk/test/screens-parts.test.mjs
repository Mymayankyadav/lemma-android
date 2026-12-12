// The parts of the walk's screens pass that need no device (VP00 round 2): what the crawl presses, the blank-screenshot
// test, and the native layout findings. Run: node --test walk/test/*.test.mjs
import assert from 'node:assert/strict';
import test from 'node:test';
import {deflateSync} from 'node:zlib';
import {DENY, normalize, pickCandidates, probeOne} from '../screens/crawl.mjs';
import {nativeFindings, parseDump, systemBars} from '../screens/findings.mjs';
import {flatness} from '../screens/png.mjs';

test('the crawl never presses a control that changes data, leaves for good or ends something', () => {
  for (const name of ['Delete account', 'Sign out', 'Save', 'Discard session', 'Pay now', 'Export CSV', 'Start focus', 'Mark done',
    'Block this site']) {
    assert.match(name, DENY, name);
  }
  for (const name of ['More', 'Filter cards', 'Choose date', 'Add a block', 'Display', 'Contents']) assert.doesNotMatch(name, DENY, name);
});

test('pickCandidates takes menus, sheets and pickers once each, and leaves the navigation alone', () => {
  const seen = new Set();
  const list = [
    {label: 'Today', inNav: true, popup: '', expanded: '', type: '', tag: 'a'},
    {label: 'More', popup: 'menu', expanded: 'false', type: '', tag: 'button'},
    {label: 'Delete', popup: 'dialog', expanded: '', type: '', tag: 'button'},
    {label: 'Due date', popup: '', expanded: '', type: 'date', tag: 'input'},
    {label: 'A paragraph link', popup: '', expanded: '', type: '', tag: 'a'},
    {label: 'Filter cards', popup: '', expanded: '', type: '', tag: 'button'},
  ];
  assert.deepEqual(pickCandidates(list, seen, {max: 2}).map(item => item.label), ['More', 'Due date']);
  assert.deepEqual(pickCandidates(list, seen, {max: 5}).map(item => item.label), ['Filter cards']);
  assert.equal(normalize('Actions for Real Analysis 2'), 'actions for *');
});

test('probeOne captures what a control opens and closes it, and skips a route the catalogue lists', async () => {
  const shots = [];
  const logs = [];
  let hash = '#/review';
  let layer = null;
  const ctx = {
    seen: new Set(),
    async eval(expression) {
      if (expression.startsWith('__walk.click(')) {
        if (expression.includes('"Cards"')) hash = '#/cards';
        else layer = {kind: 'menu', label: 'More', text: 'Settings'};
        return 'click';
      }
      if (expression === '__walk.hash()') return hash;
      if (expression === '__walk.layer()') return layer;
      if (expression === '__walk.layers()') return layer ? 1 : 0;
      if (expression === '__walk.controls("layer")') return [];
      if (expression === '__walk.closeTop()') { layer = null; return 'Close'; }
      throw new Error(`unexpected ${expression}`);
    },
    async shot(item) { shots.push(item.screen); },
    async unreached() {},
    async escape() { layer = null; },
    async back() {},
    async wait() {},
    log(text) { logs.push(text); },
    outOfTime: () => false,
    async nativeOverlay() { return false; },
    async goto(path) { hash = `#${path}`; layer = null; },
    known: path => path === '/cards',
  };
  const screen = {id: 'review', path: '/review'};
  assert.equal(await probeOne(ctx, screen, {index: 0, label: 'More'}), 'opened');
  assert.deepEqual(shots, ['review--more']);
  assert.equal(layer, null);
  assert.equal(await probeOne(ctx, screen, {index: 1, label: 'Cards'}), 'navigated');
  assert.deepEqual(shots, ['review--more']);
  assert.match(logs.join('\n'), /a screen of its own/);
  assert.equal(hash, '#/review');
});

/** A PNG of `width` x `height` RGB pixels from colour(x, y). */
function png(width, height, colour) {
  const raw = Buffer.alloc((width * 3 + 1) * height);
  for (let y = 0; y < height; y += 1) {
    for (let x = 0; x < width; x += 1) {
      const [r, g, b] = colour(x, y);
      raw.set([r, g, b], y * (width * 3 + 1) + 1 + x * 3);
    }
  }
  const chunk = (type, body) => {
    const head = Buffer.alloc(8);
    head.writeUInt32BE(body.length);
    head.write(type, 4, 'latin1');
    return Buffer.concat([head, body, Buffer.alloc(4)]);
  };
  const header = Buffer.alloc(13);
  header.writeUInt32BE(width, 0);
  header.writeUInt32BE(height, 4);
  header.set([8, 2, 0, 0, 0], 8);
  return Buffer.concat([Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]), chunk('IHDR', header),
    chunk('IDAT', deflateSync(raw)), chunk('IEND', Buffer.alloc(0))]);
}

test('flatness tells a screenshot that painted nothing from a real one', () => {
  const flat = flatness(png(60, 120, () => [250, 250, 250]));
  assert.equal(flat.blank, true);
  assert.equal(flat.colour, '#fafafa');
  const busy = flatness(png(60, 120, (x, y) => [(x * 7) % 256, (y * 5) % 256, ((x + y) * 3) % 256]));
  assert.equal(busy.blank, false);
});

const node = (attrs, children = '') => {
  const text = Object.entries(attrs).map(([key, value]) => `${key}="${value}"`).join(' ');
  return children ? `<node ${text}>${children}</node>` : `<node ${text} />`;
};
const pkg = 'io.github.mymayankyadav.lemma.canary';

test('nativeFindings reports small, unnamed, overlapping and misplaced controls outside the page', () => {
  const xml = `<hierarchy rotation="0">${node({class: 'android.widget.FrameLayout', package: pkg, bounds: '[0,0][1080,2400]'}, [
    node({class: 'android.widget.ImageButton', package: pkg, clickable: 'true', 'content-desc': 'Menu', bounds: '[0,200][80,280]'}),
    node({class: 'android.widget.ImageButton', package: pkg, clickable: 'true', 'content-desc': '', text: '', bounds: '[900,200][1080,380]'}),
    node({class: 'android.widget.Button', package: pkg, clickable: 'true', text: 'Open', bounds: '[100,600][500,760]'}),
    node({class: 'android.widget.Button', package: pkg, clickable: 'true', text: 'Close', bounds: '[120,610][480,750]'}),
    node({class: 'android.widget.Button', package: pkg, clickable: 'true', text: 'Edge', bounds: '[900,1000][1200,1200]'}),
    node({class: 'android.widget.Button', package: pkg, clickable: 'true', text: 'Low', bounds: '[100,2340][600,2400]'}),
    node({class: 'android.widget.LinearLayout', package: pkg, clickable: 'true', bounds: '[0,1300][1080,1500]'},
      node({class: 'android.widget.TextView', package: pkg, text: 'A row named by its title', bounds: '[40,1320][1000,1400]'})),
    node({class: 'android.webkit.WebView', package: pkg, bounds: '[0,1600][1080,2200]'},
      node({class: 'android.view.View', package: pkg, clickable: 'true', bounds: '[0,1600][10,1610]'})),
  ].join(''))}</hierarchy>`;
  const findings = Object.fromEntries(nativeFindings(xml, {screen: {width: 1080, height: 2400, dpi: 420},
    bars: {statusBottom: 140, navTop: 2337}, pkg}).map(item => [item.rule, item]));
  assert.equal(findings['target-48'].count, 2);
  assert.match(findings['target-48'].examples[0], /Menu.*30 x 30 dp/);
  assert.equal(findings.unnamed.count, 1);
  assert.equal(findings.overlap.count, 1);
  assert.equal(findings['off-screen'].count, 1);
  assert.equal(findings['under-bars'].count, 1);
  assert.equal(parseDump(xml).filter(item => item.web).length, 2);
});

test('nativeFindings reports a blank screenshot of a screen whose dump has labels', () => {
  const xml = `<hierarchy>${['A', 'B', 'C', 'D'].map((text, i) => node({package: pkg, text, bounds: `[0,${i * 100}][500,${i * 100 + 90}]`})).join('')}</hierarchy>`;
  assert.deepEqual(nativeFindings(xml, {blank: {blank: true, colour: '#000000', share: 1}}).map(item => item.rule), ['blank']);
  assert.deepEqual(nativeFindings(xml, {blank: {blank: false}}), []);
});

test('systemBars reads the status and navigation bars from dumpsys window', () => {
  const text = '  InsetsSource type=statusBars frame=[0,0][1080,136] visible=true\n' +
    '  InsetsSource type=navigationBars frame=[0,2337][1080,2400] visible=true\n';
  assert.deepEqual(systemBars(text), {statusBottom: 136, navTop: 2337});
  assert.deepEqual(systemBars(''), {statusBottom: undefined, navTop: undefined});
});
