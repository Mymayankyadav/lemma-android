// A scripted Claude uses only the two public browser tools. The harness supplies the
// live session and a visual locator over the masked JPEG, never raw DOM access.
export const scenes = ['div', 'shadow', 'booking', 'canvas', 'slider', 'search', 'cookies', 'nested', 'infinite'];

export async function driveHardSites({origin, session, read, act, locate}) {
  const snapshot = () => read({op: 'snapshot', session, scope: 'viewport', from: 0});
  async function run(...steps) {
    const answer = await act({session, steps});
    if (answer.results?.length !== steps.length || answer.results.some(row => row.outcome !== 'applied')) {
      throw new Error('A36 Drive refused or interrupted a fixture step');
    }
  }
  const click = async label => {
    const control = (await snapshot()).targets.find(target => target.label === label);
    if (!control) throw new Error('Missing Drive target ' + label);
    // A click or scroll alone selects legacy v1. Include the shortest v3 wait in the
    // same batch so that both effects must be reported under the original deadline.
    await run({click: control.target_ref}, {wait: 100});
  };
  async function point(action, label) {
    const image = await read({op: 'screenshot', session, marks: true});
    const coordinates = await locate(image, label);
    await run({[action]: {screenshot: image.screenshot, ...coordinates}});
  }
  for (const scene of scenes) {
    await run({go: origin + '/a36-hard/index.html?scene=' + scene});
    const initial = await snapshot();
    if (!initial.text.some(({s}) => s.includes('A36-READY-' + scene))) throw new Error('Fixture unavailable ' + scene);
    switch (scene) {
      case 'div': await click('Garden route'); break;
      case 'shadow': await click('Show timetable'); break;
      case 'booking': await click('Choose North dock'); break;
      case 'canvas': await point('tap', 'Show map'); break;
      case 'slider': await point('drag', 'Distance from 10 to 90 percent'); break;
      case 'search': {
        const field = initial.targets.find(target => target.kind === 'field');
        if (!field) throw new Error('Missing search field');
        await run({type: field.target_ref, text: 'waterfall'}, {key: 'Enter'});
        break;
      }
      case 'cookies': await click('Reject optional cookies'); break;
      case 'nested':
        await point('scroll_at', 'Scroll this itinerary down 400 pixels');
        await click('Show last stop');
        break;
      case 'infinite':
        for (let i = 0; i < 12; ++i) {
          if ((await snapshot()).text.some(({s}) => s.includes('A36-DONE-infinite'))) break;
          await run({scroll: 'down'}, {wait: 100});
        }
        break;
    }
    if (!(await snapshot()).text.some(({s}) => s.includes('A36-DONE-' + scene))) throw new Error('No effect ' + scene);
  }
}

// Dedicated instrument target. BrowserEntry runs in a different invocation because Gecko permits
// only one runtime per process and this fixture needs a disposable profile for its HTTPS servers.
import assert from 'node:assert/strict';
import {mkdirSync, readFileSync, writeFileSync} from 'node:fs';
import {resolve} from 'node:path';
import {pathToFileURL} from 'node:url';

export const hardSiteRunner = 'io.github.mymayankyadav.lemma.browser.test/' +
  'io.github.mymayankyadav.lemma.browser.session.A36HardSitesInstrumentation';

export function verifyHardSites(report) {
  if (/INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED|A36_HARD_SITES_FAIL|Process crashed/.test(report)) {
    throw new Error('A36 Android instrumentation failed');
  }
  // Android prefixes the first stream line. Compare whole lines and their order so that
  // "expected A36-DONE" in an exception can never serve as evidence of an actual effect.
  const lines = report.replace(/INSTRUMENTATION_RESULT: stream=/g, '').split(/\r?\n/).map(line => line.trim());
  const expected = scenes.flatMap(scene => ['A36-READY-' + scene, 'A36-DONE-' + scene]);
  expected.push('A36-SEMANTICS-PASS', 'A36_HARD_SITES_PASS', 'INSTRUMENTATION_CODE: -1');
  const observed = lines.filter(line => /^A36-|^A36_HARD_SITES_|^INSTRUMENTATION_CODE:/.test(line));
  for (const [index, marker] of expected.entries()) {
    if (observed[index] !== marker) throw new Error('Missing or out-of-order Android effect ' + marker);
  }
  if (observed.length !== expected.length) throw new Error('Duplicate or unexpected Android effects');
  return scenes.map(scene => ({id: 'a36-' + scene, pass: true, actual: 'A36-DONE-' + scene}));
}

export function runHardSites(path = process.env.INSTRUMENT_OUTPUT) {
  if (!path) throw new Error('INSTRUMENT_OUTPUT must name the raw A36 Android instrumentation result');
  return verifyHardSites(readFileSync(path, 'utf8'));
}

// The workflow ties the Android output to the same head, device and mode as the catalogue.
export function verifyCatalogue(rows, checks, screens = JSON.parse(readFileSync(
    new URL('../screens.json', import.meta.url), 'utf8')).screens) {
  const catalogue = rows.filter(row => row.tasks.includes('A36'));
  assert.equal(catalogue.length, scenes.length);
  assert.equal(checks.length, scenes.length);
  for (const [index, scene] of scenes.entries()) {
    const id = 'a36-' + scene;
    const markers = ['A36-READY-' + scene, 'A36-DONE-' + scene];
    assert.equal(catalogue[index].id, id);
    assert.equal(rows.filter(row => row.id === id).length, 1);
    const views = screens.filter(screen => screen.id === id);
    assert.equal(views.length, 1);
    assert.deepEqual(views[0].nativeEvidence, {runner: 'a36-hard-sites', markers});
    assert.deepEqual(catalogue[index].check.nativeEvidence, {runner: 'a36-hard-sites', markers});
    assert.deepEqual(checks[index], {id, status: 'passed', markers, evidence: markers[1]});
  }
}

export function reportHardSites(outDir, path = process.env.INSTRUMENT_OUTPUT) {
  if (!outDir) throw new Error('Expected the A36 runner artifact directory');
  const rows = JSON.parse(readFileSync(new URL('../checks.json', import.meta.url), 'utf8')).checks;
  const checks = runHardSites(path).map(({id, actual}, i) => ({id, status: 'passed',
    markers: ['A36-READY-' + scenes[i], actual], evidence: actual}));
  verifyCatalogue(rows, checks);
  const report = {runner: 'a36-hard-sites', component: hardSiteRunner, device: process.env.WALK_DEVICE ?? null,
    mode: process.env.DEVICE_MODE ?? null, checks, semantics: 'A36-SEMANTICS-PASS'};
  mkdirSync(outDir, {recursive: true});
  writeFileSync(resolve(outDir, 'a36-hard-sites.json'), JSON.stringify(report, null, 2) + '\n');
  return report;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  console.log(JSON.stringify(reportHardSites(process.argv[2]), null, 2));
  console.log('A36_HARD_SITES_PASS');
}
