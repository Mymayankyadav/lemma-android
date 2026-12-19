// SPDX-License-Identifier: MPL-2.0
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { compare, eligible, evidence, HEAD, privateLive, samples } from '../a37-draw.mjs';

const repo = { full_name: 'Mymayankyadav/lemma-android' };
const pair = 'MiniKitInstrumentation,A35MiniV12Instrumentation';
const profile = 'A37ProfilesInstrumentation,';
const links = 'BrowserEntryInstrumentation#linksPreservePersonalTabs,';
const pr = {
  number: 82, state: 'open', draft: false, labels: [], body: 'Focused tests: ' + links + profile + pair,
  head: { repo, sha: HEAD, ref: 'task/A37-private-default-r' },
  base: { repo, sha: '37cdbe6cd7146eed23b6ec263e43c63bec238c49', ref: 'integration/lemma-android' }
};
const gate = { id: 1, name: 'gate', status: 'completed', conclusion: 'success' };
const status = { context: 'browser-device-focused', state: 'failure',
  target_url: 'https://github.com/Mymayankyadav/lemma-android/actions/runs/50486764591' };

test('A37 plan is specific to the same failed head, gated PR, base and accepted focus', () => {
  assert.ok(eligible(pr, [gate], [status]));
  for (const diff of [{ number: 81 }, { draft: true }, { state: 'closed' }, { labels: [{ name: 'hold' }] },
    { head: { ...pr.head, repo: null } }, { head: { ...pr.head, sha: 'a'.repeat(40) } },
    { base: { ...pr.base, sha: 'b'.repeat(40) } }, { body: 'Focused tests: ' + pair },
    { body: pr.body + '\n' + pr.body }]) assert.equal(eligible({ ...pr, ...diff }, [gate], [status]), false);
  for (const diff of [{ state: 'success' }, { target_url: 'wrong-run' }, { context: 'browser-device' }])
    assert.equal(eligible(pr, [gate], [{ ...status, ...diff }]), false);
  for (const bad of [{ id: 2, status: 'in_progress' }, { id: 2, conclusion: 'failure' },
    { id: 2, name: 'pr-gate', conclusion: 'failure' }])
    assert.equal(eligible(pr, [gate, { ...gate, ...bad }], [status]), false);
});

test('A37 clean paired tablets run both themes in the requested order and with the real predecessor', () => {
  const matrix = samples();
  assert.equal(matrix.length, 8);
  assert.ok(matrix.every(x => x.device === 'tablet' && x.shard === 0));
  for (const mode of ['day', 'night']) {
    const group = matrix.filter(x => x.mode === mode);
    assert.equal(new Set(group.map(x => x.sample)).size, 4);
    assert.deepEqual(group.map(x => x.tests), [pair, profile + pair, links + pair, links + profile + pair]);
  }
});

function fixture(entry, failure = false) {
  const { tests, sample, mode } = entry;
  const names = tests.replace('BrowserEntryInstrumentation#', '').split(',');
  const focus = 'focus selected=' + names.length +
    ' total=17 digest=02571a36f203b5dd670c2db9371967a532838189894110b40ce69fa4654cf478 steps=' + names.join(',');
  const lines = [focus, ...names.map(n => failure && n === 'MiniKitInstrumentation' ?
    'fail index=0 step=' + n : 'pass index=0 step=' + n + ' ms=11')].map(s => 'ws LemmaShard: ' + s).join('\n');
  const code = failure ? '1' : '0';
  const leg = 'shard=0\ncount=1\noffset=0\nsharded=false\nsuite=true\nsuite_status=' + code + '\nexit=' + code +
    '\ntests=' + tests;
  const report = { sha: HEAD, mode, sample, tests, mainPid: 9, complete: true, frames: Array(60).fill(2),
    idleSeconds: [0, 33], processes: [{ name: 'main', pid: 9, submits: Array(60).fill(2) }] };
  return { lines, leg, report };
}

test('A37 comparison keeps failed and later passing steps distinct and rejects partial or swapped data', () => {
  const files = new Map();
  for (const e of samples()) {
    const { lines, leg, report } = fixture(e, true);
    assert.deepEqual(evidence(e, leg, lines, report).slice(-2), ['FAIL', 'PASS']);
    assert.throws(() => evidence(e, leg, lines.replace('MiniKitInstrumentation', 'Unknown'), report));
    for (const bad of [{ complete: false }, { mode: 'wrong' }, { frames: [] }, { processes: [] },
      { sha: 'b'.repeat(40) }, { frames: Array(60).fill(0) }])
      assert.throws(() => evidence(e, leg, lines, { ...report, ...bad }));
    const root = 'shards/browser-device-tablet-' + e.mode + '-' + e.sample + '-' + HEAD + '-shard0/';
    files.set(root + 'instrument/a37.json', JSON.stringify(report));
    files.set(root + 'shard/leg.txt', leg);
    files.set(root + 'shard/lines.txt', lines);
  }
  assert.equal(compare(path => files.get(path)).failed, 8);
  files.delete(files.keys().next().value);
  assert.equal(compare(path => files.get(path)).incomplete, 1);
});

test('only a new protected observer planner on main enables capture, with no status path', () => {
  const workflow = readFileSync(new URL('../../../.github/workflows/browser-device.yml', import.meta.url), 'utf8');
  assert.match(workflow, /branches: \[main\]\s+paths: \[scripts\/ci\/a35-order.mjs, scripts\/ci\/a37-draw.mjs, scripts\/ci\/a37-window.mjs\]/);
  assert.ok(workflow.includes("if [[ $window == $'A\\tscripts/ci/a37-window.mjs' ]]"));
  assert.ok(workflow.includes("[[ -z $change && $draw == $'M\\tscripts/ci/a37-draw.mjs' ]]"));
  assert.ok(workflow.includes("elif [[ $draw == $'A\\tscripts/ci/a37-draw.mjs' ]]"));
  assert.ok(workflow.includes("if: github.event_name == 'push' && needs.order-plan.outputs.draw == 'true'"));
  assert.match(workflow, /if: .*github.event_name == 'workflow_dispatch' && inputs.pr != ''/);
  const observer = readFileSync(new URL('../a37/A37DrawObserver.java', import.meta.url), 'utf8');
  assert.doesNotMatch(observer, /\.sleep\(|\.wait\(|\.post\(|waitForIdle|runOnMainSync|\.invalidate\(|postFrameCallback/);
});

test('Private death and boundary-straddling samples do not count as live', () => {
  const report = { processes: [{ name: 'lemma_private', pid: 2829 }], processEventsNs: [[90000000, 'died', 2829, 'lemma_private']],
    censusNs: [[-1, 1, [2829]], [1000, 1001, [17]], [59_999_999_999, 60_000_000_001, [2829]]] };
  assert.equal(privateLive(report), false);
  report.censusNs.push([3000, 3100, [17, 2829]]);
  assert.equal(privateLive(report), true);
});

test('A37 recorder bins actual frame times, de-duplicates queue wrappers and rejects lost trace coverage', () => {
  const root = fileURLToPath(new URL('../a37/', import.meta.url));
  const result = spawnSync('python3', ['-B', '-'], { cwd: root, encoding: 'utf8', timeout: 5000, input: String.raw`
import capture as c
import os
os.environ.update(MODE='night', TESTS='pair', DRAW_SAMPLE='a37-alone')
def line(pid, thread, ts, action):
    return f"     {thread}-{pid+1}   ( {pid}) [001] ...1  {ts}: tracing_mark_write: {action}\n"
log = ' W LemmaDraw: begin pid=10 bootNs=100000000000 monoNs=90000000000\n'
log += ' W LemmaDraw: frame ns=1000000000 drops=0\n W LemmaDraw: idle ns=2000000000\n'
log += ' W LemmaDraw: frame ns=59999999999 drops=0\n W LemmaDraw: frame ns=60000000000 drops=0\n'
sampling = [(99*c.NS, 99*c.NS, {12:'lemma_private'})] + [
    (t*c.NS, t*c.NS, {10:'main', 30:'gpu', 40:'tab1'}) for t in range(100,161)]
trace = '# entries-in-buffer/entries-written: 14/14   #P:2\n'
trace += line(80,'other','99.999010','B|80|before')
trace += line(80,'other','99.999020','E').replace('[001]', '[000]')
trace += line(10,'test','100.000010','B|10|A37DrawingStart') + line(10,'test','100.000015','E')
trace += line(10,'RenderThread','100.001515','B|10|queueBuffer') + line(10,'RenderThread','100.001549','E|10')
trace += line(30,'Renderer','100.900000','B|30|queueBuffer') + line(30,'Renderer','101.001000','B|30|queueBuffer')
trace += line(30,'Renderer','101.001010','E') + line(30,'Renderer','101.001022','E|30')
trace += line(40,'binder:40_2','101.002010','B|40|queueBuffer') + line(40,'binder:40_2','101.002110','E')
trace += line(80,'other','160.001000','B|80|after')
trace += line(80,'other','160.002000','E').replace('[001]', '[000]')
def report(t=trace, rows=sampling, lines=log):
    return c.summarize(lines, rows, t.encode(), [])
r = report()
assert r['trace']['firstByCpuNs'] == {1:99999010000, 0:99999020000}
assert r['trace']['lastByCpuNs'] == {1:160001000000, 0:160002000000}
assert r['trace']['allCpusBracketWindow']
assert r['complete'] and r['frames'][1] == 1 and r['frames'][-1] == 1 and sum(r['frames']) == 2, r
assert r['privateBeforeNs'] == [[-c.NS, [12]]] and r['idleSeconds'] == [2]
assert [sum(p['submits']) for p in r['processes']] == [1,1,0]
assert r['processes'][1]['submits'][1] == 1
assert c.PROC.match('  33 ' + c.PACKAGE + ':lemma_private').groups() == ('33', 'lemma_private')
assert c.PROC.match('  33 ' + c.PACKAGE + '.other') is None
events = '  89.500  123  22 I am_proc_start: [0,17,10123,' + c.PACKAGE + ':lemma_private,test]\n'
events += ' 90.235 123 22 I am_proc_died: [0,17,' + c.PACKAGE + ':lemma_private,ignored]'
assert list(c.lifecycle(events, 90*c.NS)) == [
    [-500000000,'start',17,'lemma_private'], [235000000,'died',17,'lemma_private']]
for t in [trace.replace('14/14','13/14'), trace.replace('#P:2','#P:3'), trace.replace('[000]','[001]'),
          trace.replace('99.999020','100.000200'), trace.replace('160.002000','159.000000'), trace.replace('A37DrawingStart','other'), '', trace+'LOST 10']:
    bad = report(t)
    assert not bad['complete'] and all(p['submits'] is None for p in bad['processes'])
assert not report(rows=sampling[:-1])['complete']
assert not report(lines=log.replace('drops=0','drops=1'))['complete']
` });
  assert.ifError(result.error);
  assert.equal(result.status, 0, result.stderr);
});
