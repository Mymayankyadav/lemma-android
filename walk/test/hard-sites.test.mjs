import assert from 'node:assert/strict';
import {mkdtempSync, readFileSync, rmSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import test from 'node:test';
import {hardSiteRunner, scenes, reportHardSites, runHardSites, verifyCatalogue, verifyHardSites} from '../drive/hard-sites.mjs';

const checks = JSON.parse(readFileSync(new URL('../checks.json', import.meta.url), 'utf8')).checks
  .filter(entry => entry.tasks.includes('A36'));
const report = 'INSTRUMENTATION_RESULT: stream=' +
  scenes.map(scene => 'A36-READY-' + scene + '\nA36-DONE-' + scene).join('\n') +
  '\nA36-SEMANTICS-PASS\nA36_HARD_SITES_PASS\n\nINSTRUMENTATION_CODE: -1\n';

test('A36 requires all nine guarded effects and an Android success result', () => {
  assert.equal(checks.length, 9);
  const rows = verifyHardSites(report);
  assert.deepEqual(rows.map(row => row.id), checks.map(entry => entry.id));
  for (const [index, row] of rows.entries()) {
    assert.ok(checks[index].check.ui.all.includes(row.actual));
    assert.throws(() => verifyHardSites(report.replace(row.actual, '')), /Missing/);
    assert.throws(() => verifyHardSites(report.replace(row.actual, 'Expected ' + row.actual)), /Missing/);
    assert.throws(() => verifyHardSites(report.replace(row.actual, row.actual + '\n' + row.actual)));
  }
  assert.throws(() => verifyHardSites(report.replace('A36_HARD_SITES_PASS', 'A36_HARD_SITES_FAIL')));
  assert.throws(() => verifyHardSites(report.replace('CODE: -1', 'CODE: 0')));
});

test('A36 Canary test assets survive the app-only Android archive and equal the walk byte for byte', () => {
  for (const name of ['booking.html', 'index.html', 'site.js']) {
    const walk = new URL('../fixtures/a36-hard/' + name, import.meta.url);
    const apk = new URL('../../app/browser/src/androidTest/assets/a36-hard/' + name, import.meta.url);
    assert.deepEqual(readFileSync(apk), readFileSync(walk), name);
  }
});

test('A36 registers its isolated test APK component and consumes the workflow result', () => {
  const registry = JSON.parse(readFileSync(new URL('../device-runners.json', import.meta.url), 'utf8'));
  const entry = registry.filter(row => row.id === 'a36-hard-sites');
  assert.deepEqual(entry, [{id: 'a36-hard-sites', tasks: ['A36'], component: hardSiteRunner,
    verifier: 'walk/drive/hard-sites.mjs'}]);
});

test('A36 verifies the raw device log including semantic projection and child-frame evidence', t => {
  const dir = mkdtempSync(join(tmpdir(), 'a36-log-'));
  t.after(() => rmSync(dir, {recursive: true, force: true}));
  const path = join(dir, 'instrument.txt');
  writeFileSync(path, report);
  assert.equal(runHardSites(path).length, 9);
  const result = reportHardSites(dir, path);
  assert.deepEqual(JSON.parse(readFileSync(join(dir, 'a36-hard-sites.json'), 'utf8')), result);
  assert.equal(result.component, hardSiteRunner);
  const views = JSON.parse(readFileSync(new URL('../screens.json', import.meta.url), 'utf8')).screens;
  const screen = views.find(row => row.id === 'a36-div');
  assert.throws(() => verifyCatalogue(checks, result.checks, views.filter(row => row !== screen)));
  assert.throws(() => verifyCatalogue(checks, result.checks, [...views, screen]));
  assert.throws(() => verifyCatalogue(checks, result.checks,
    views.map(row => row === screen ? {...screen, nativeEvidence: {runner: 'other'}} : row)));
  for (const [index, scene] of scenes.entries()) {
    const markers = ['A36-READY-' + scene, 'A36-DONE-' + scene];
    assert.deepEqual(result.checks[index], {id: checks[index].id, status: 'passed', evidence: 'A36-DONE-' + scene, markers});
    assert.deepEqual(checks[index].check.nativeEvidence, {runner: 'a36-hard-sites', markers});
    assert.equal(checks[index].check.nativeEvidence.runner, result.runner);
    for (const delta of [{id: 'other'}, {status: 'failed'}, {markers: []}, {markers: markers.slice().reverse()},
        {markers: [markers[0], ...markers]}, {evidence: markers[0]}]) {
      const wrong = result.checks.map((row, i) => i === index ? {...row, ...delta} : row);
      assert.throws(() => verifyCatalogue(checks, wrong));
    }
  }
  assert.throws(() => verifyCatalogue([...checks, checks[0]], result.checks));
  assert.throws(() => verifyCatalogue(checks.slice(1), result.checks));
  assert.throws(() => verifyCatalogue(checks.slice().reverse(), result.checks));
  for (const marker of ['A36-SEMANTICS-PASS', 'A36-DONE-booking', 'A36-DONE-shadow']) {
    writeFileSync(path, report.replace(marker, ''));
    assert.throws(() => runHardSites(path), /Missing/);
  }
});

test('A36 advertises both guarded pages on the named loopback with per-port certificate overrides', () => {
  const fixtures = new URL('../../app/browser/session/src/androidTest/java/io/github/mymayankyadav/lemma/browser/session/', import.meta.url);
  const walk = readFileSync(new URL('A36HardSitesInstrumentation.kt', fixtures), 'utf8');
  const server = readFileSync(new URL('OwnerLinkLoopback.kt', fixtures), 'utf8');
  assert.match(walk, /host = OwnerLinkHost\.HARD_SITES\)\.use\(::walk\)/);
  assert.match(server, /host: OwnerLinkHost = OwnerLinkHost\.DEFAULT/);
  for (const path of ['source', 'catalogue']) assert.ok(server.includes('Page(certificate.tls, host, "/' + path + '")'));
  assert.ok(server.includes('createServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))'));
  assert.ok(server.includes('host.address(server.localPort, path)'));
  assert.ok(server.includes('File(profile, "cert_override.txt").writeText(listOf(source, destination)'));
  assert.ok(server.includes('${it.host}:${it.port}\\tOID.2.16.840.1.101.3.4.2.1\\t${certificate.fingerprint}\\tMU\\t'));
});
