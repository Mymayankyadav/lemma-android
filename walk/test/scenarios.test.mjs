// The parts of the scenarios (walk/screens/scenarios.mjs, A34 and B45) that need no device: the hand-off link, the
// keyboard, the Owner's bug phrases, the drive drawer and the thumbnail test. Run: node --test walk/test/*.test.mjs
import assert from 'node:assert/strict';
import test from 'node:test';
import {deflateSync} from 'node:zlib';
import {chipLabels, claudeLinks, driveDrawer, driveStatesIn, drawerProblems, imeEvidence, imeShown, linkProblems, OWNER_BUGS,
  ownerBugsIn, panelWords, scenarioProblems, scenarios, selectScenarios, thumbnailBox} from '../screens/scenarios.mjs';
import {regionFlatness} from '../screens/png.mjs';

const node = (attrs, box = [0, 0, 100, 100]) => ({...attrs, box});

test('the scenario list is usable and a filter picks scenarios by id or prefix', () => {
  assert.deepEqual(scenarioProblems(), []);
  assert.deepEqual(scenarios.map(item => item.id), ['ask', 'drive', 'return']);
  assert.deepEqual(selectScenarios('').map(item => item.id), ['ask', 'drive', 'return']);
  assert.deepEqual(selectScenarios('drive, re*').map(item => item.id), ['drive', 'return']);
  assert.deepEqual(selectScenarios('today'), []);
  assert.match(scenarioProblems([{id: 'Bad', name: 'a name long enough'}, {id: 'a', name: 'x'}]).join('\n'), /bad id Bad[\s\S]*needs a name/);
  assert.match(scenarioProblems([{id: 'a', name: 'a name long enough'}, {id: 'a', name: 'a name long enough'}]).join('\n'), /repeated id a/);
});

test('claudeLinks reads the hand-off link out of the activity manager events and decodes the question and the page', () => {
  const question = 'Which bridge joins Kestrel Island to Long Island? (walk phone day)';
  const page = 'http://10.0.2.2:8765/images.html';
  const url = `https://claude.ai/new?q=${encodeURIComponent(`${question}\n\nAbout this page: Walk · Images ${page}`).replace(/%20/g, '%20')}`;
  const log = `1700000000.123  1200  1200 I wm_create_activity: [0,1,2,io.github.mymayankyadav.lemma.canary/.browser.BrowserActivity,android.intent.action.VIEW,NULL,${url},0x14000000]\n` +
    '1700000001.000  1200  1200 I wm_new_intent: [0,1,2,x,android.intent.action.VIEW,NULL,https://example.com/,0x0]';
  const [link, ...rest] = claudeLinks(log);
  assert.equal(rest.length, 0);
  assert.equal(link.url, url);
  assert.ok(link.query.startsWith(question));
  assert.deepEqual(linkProblems(link, {question, pageUrl: page}), []);
  assert.match(linkProblems(link, {question: 'Another?', pageUrl: page}).join(), /question is/);
  assert.match(linkProblems(link, {question, pageUrl: 'http://10.0.2.2:8765/article.html'}).join(), /page address/);
  assert.match(linkProblems(undefined, {question, pageUrl: page}).join(), /no VIEW intent/);
  assert.deepEqual(claudeLinks('dat=https://claude.ai/... flg=0x1'), []);
  assert.equal(claudeLinks(`${url}\n${url}`).length, 1);
});

test('imeShown reads the keyboard from the input method and window dumps', () => {
  assert.equal(imeShown('  mImeWindowVis=0x3 mShowRequested=true'), true);
  assert.equal(imeShown('  mImeWindowVis=0x0 mInputShown=false'), false);
  assert.equal(imeShown('mInputShown=true'), true);
  assert.equal(imeShown('isInputViewShown=true'), true);
  const windows = 'Window #3 Window{1a2b u0 InputMethod}:\n    mViewVisibility=0x0 mHaveFrame=true\n    isVisible=true\n  Window #4 Window{3c u0 Other}:\n';
  assert.equal(imeShown('', windows), true);
  assert.equal(imeShown('', windows.replace('isVisible=true', 'isVisible=false')), false);
  assert.equal(imeShown('', windows.replace('mViewVisibility=0x0', 'mViewVisibility=0x8')), false);
  assert.equal(imeShown('', ''), false);
  assert.match(imeEvidence('  mImeWindowVis=0x0\nother', windows), /mImeWindowVis=0x0 \| Window #3 Window\{1a2b u0 InputMethod\}:/);
});

test("the Owner's bug phrases are found in labels, and nothing else is", () => {
  assert.deepEqual(OWNER_BUGS.map(bug => bug.text), ['Could not send your question.', 'Could not prepare this attachment.',
    'The attached chat is unavailable.']);
  assert.deepEqual(ownerBugsIn(['Claude', 'Opened Claude with your question.', 'Walk · Article']), []);
  assert.deepEqual(ownerBugsIn(['Claude · not attached', 'Could not send your question.']), ['Could not send your question.']);
});

test('chips, the panel and the drive drawer are read from a dump', () => {
  const all = [
    node({'resource-id': 'x:id/companion_panel'}, [0, 1000, 1000, 2000]),
    node({text: 'Claude · not attached · Hand-off', 'resource-id': 'x:id/companion_state'}, [0, 1010, 900, 1060]),
    node({text: 'Opened Claude with your question.'}, [0, 1100, 900, 1160]),
    node({'content-desc': 'Remove Whole page'}, [0, 1200, 300, 1260]),
    node({'content-desc': 'Remove Whole page'}, [0, 1200, 300, 1260]),
    node({'content-desc': 'Remove Element'}, [300, 1200, 600, 1260]),
    node({text: 'Outside the panel'}, [0, 100, 300, 160]),
  ];
  assert.deepEqual(chipLabels(all), ['Remove Whole page', 'Remove Element']);
  assert.deepEqual(panelWords(all), ['Claude · not attached · Hand-off', 'Opened Claude with your question.', 'Remove Whole page', 'Remove Element']);
  assert.deepEqual(panelWords([node({text: 'x'})]), []);

  const drawer = [
    node({text: 'Let Claude drive', class: 'android.widget.TextView'}),
    node({text: 'Walk task phone day', class: 'android.widget.EditText'}),
    node({text: 'Cancel', class: 'android.widget.Button'}),
    node({text: 'Start', class: 'android.widget.Button'}),
    node({text: 'Rules preset', class: 'android.widget.TextView'}),
  ];
  assert.deepEqual(driveDrawer(drawer), {heading: true, field: 'Walk task phone day', start: true, cancel: true, presets: true});
  assert.deepEqual(drawerProblems(drawer, 'Walk task phone day'), []);
  assert.match(drawerProblems(drawer, 'Another task').join(), /holds "Walk task phone day", not "Another task"/);
  assert.match(drawerProblems([], 'x').join(), /drawer is gone[\s\S]*Task field is gone/);
  // The Menu row of the same name is a menu entry, not the drawer's heading.
  assert.equal(driveDrawer([node({text: 'Let Claude drive', class: 'android.widget.LinearLayout'})]).heading, false);
  assert.deepEqual(drawerProblems(drawer.filter(item => !['Start', 'Cancel'].includes(item.text)), 'Walk task phone day', {buttons: false}), []);
  assert.match(drawerProblems(drawer.filter(item => item.text !== 'Start'), 'Walk task phone day').join(), /lost its Start or Cancel/);
});

test('driveStatesIn keeps the order the host showed its states in, once each', () => {
  let seen = driveStatesIn(['Task', 'Starting session…']);
  seen = driveStatesIn(['Claude is driving', 'Stop', 'Starting session…'], seen);
  seen = driveStatesIn(['Session ended'], seen);
  assert.deepEqual(seen, ['Starting session…', 'Claude is driving', 'Session ended']);
});

function png(width, height, colourAt) {
  const raw = Buffer.alloc(height * (width * 3 + 1));
  for (let y = 0; y < height; y += 1) {
    for (let x = 0; x < width; x += 1) {
      const [r, g, b] = colourAt(x, y);
      raw.set([r, g, b], y * (width * 3 + 1) + 1 + x * 3);
    }
  }
  const crc = buffer => {
    let value = ~0;
    for (const byte of buffer) {
      value ^= byte;
      for (let bit = 0; bit < 8; bit += 1) value = (value >>> 1) ^ (0xedb88320 & -(value & 1));
    }
    return ~value >>> 0;
  };
  const chunk = (type, data) => {
    const head = Buffer.alloc(8);
    head.writeUInt32BE(data.length, 0);
    head.write(type, 4, 'latin1');
    const tail = Buffer.alloc(4);
    tail.writeUInt32BE(crc(Buffer.concat([head.subarray(4), data])), 0);
    return Buffer.concat([head, data, tail]);
  };
  const header = Buffer.alloc(13);
  header.writeUInt32BE(width, 0);
  header.writeUInt32BE(height, 4);
  header.set([8, 2, 0, 0, 0], 8);
  return Buffer.concat([Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]), chunk('IHDR', header),
    chunk('IDAT', deflateSync(raw)), chunk('IEND', Buffer.alloc(0))]);
}

test('regionFlatness tells a blank thumbnail from a drawn one, inside a box of the screenshot', () => {
  // A white screen with a text-like pattern in the lower half only.
  const screen = png(200, 200, (x, y) => y < 100 ? [250, 249, 245] : [(x * 7) % 256, (y * 13) % 256, (x * y) % 256]);
  const blank = regionFlatness(screen, [0, 0, 200, 100]);
  assert.equal(blank.blank, true);
  assert.equal(blank.colour, '#faf9f5');
  const drawn = regionFlatness(screen, [0, 100, 200, 200]);
  assert.equal(drawn.blank, false);
  assert.ok(drawn.colours > 50);
  assert.equal(regionFlatness(screen, [0, 0, 4, 4]).unread, true);
  assert.equal(regionFlatness(screen, [150, 50, 400, 150]).blank, false, 'the box is clipped to the screen and holds both halves');
  // The black page of the Owner's report.
  assert.equal(regionFlatness(png(100, 100, () => [0, 0, 0]), [0, 0, 100, 100]).colour, '#000000');
  assert.equal(regionFlatness(png(100, 100, () => [0, 0, 0]), [0, 0, 100, 100]).blank, true);
});

test('thumbnailBox is the top 112 dp of a tab card, clipped to the card', () => {
  const card = {box: [40, 500, 540, 1100]};
  assert.deepEqual(thumbnailBox(card, 420), [40, 500, 540, 500 + 294]);
  assert.deepEqual(thumbnailBox({box: [0, 0, 100, 100]}, 420), [0, 0, 100, 100]);
});
