// SPDX-License-Identifier: MPL-2.0
// A37-DRAW-FIRST. Read-only measurement on a single failed head. No dispatch or status credit.
import { appendFileSync, readFileSync } from 'node:fs';
import { api, appendSummary, REPO, repoPath } from './lib.mjs';
import { parseFocused, FOCUSED } from './focused.mjs';

const REPOSITORY = 'Mymayankyadav/lemma-android';
export const HEAD = 'ff4ccbb75be9f15251aa462d988627f9224562c1';
const BASE = '37cdbe6cd7146eed23b6ec263e43c63bec238c49';
const FAILED = 'https://github.com/Mymayankyadav/lemma-android/actions/runs/50486764591';
const DIGEST = '02571a36f203b5dd670c2db9371967a532838189894110b40ce69fa4654cf478';
const LINKS = 'BrowserEntryInstrumentation#linksPreservePersonalTabs,';
const PROFILES = 'A37ProfilesInstrumentation,';
// Watch Ask and Options are inside MiniKit. The suite always executes MiniKit before V12.
const PAIR = 'MiniKitInstrumentation,A35MiniV12Instrumentation';

export function eligible(pr, checks, statuses) {
  const latest = name => checks.filter(c => c.name === name).sort((a, b) => b.id - a.id)[0];
  const gate = latest('gate');
  const focused = statuses.find(s => s.context === FOCUSED);
  return pr.number === 82 && pr.state === 'open' && pr.draft === false &&
    pr.head.repo?.full_name === REPOSITORY && pr.head.ref === 'task/A37-private-default-r' && pr.head.sha === HEAD &&
    pr.base.repo?.full_name === REPOSITORY && pr.base.ref === 'integration/lemma-android' && pr.base.sha === BASE &&
    !pr.labels.some(l => l.name === 'hold') && parseFocused(pr.body)?.tests === LINKS + PROFILES + PAIR &&
    gate?.status === 'completed' && gate.conclusion === 'success' && latest('pr-gate')?.conclusion !== 'failure' &&
    focused?.state === 'failure' && focused.target_url === FAILED;
}

// First the requested contrast, then the same contrast with the accepted links predecessor.
export function samples() {
  const list = [];
  for (const links of [false, true]) {
    for (const mode of ['day', 'night']) {
      for (const profiles of [false, true]) {
        const sample = 'a37-' + (links ? 'links-' : '') + (profiles ? 'profiles' : 'alone');
        const tests = (links ? LINKS : '') + (profiles ? PROFILES : '') + PAIR;
        list.push({ device: 'tablet', mode, shard: 0, sample, tests });
      }
    }
  }
  return list;
}

export async function plan() {
  if (REPO !== REPOSITORY || process.env.GITHUB_REF !== 'refs/heads/main' ||
      process.env.GITHUB_EVENT_NAME !== 'push' || process.env.GITHUB_RUN_ATTEMPT !== '1') {
    throw new Error('Expected the original main push');
  }
  const get = path => api('GET', repoPath(path));
  const checks = await get('/commits/' + HEAD + '/check-runs?per_page=100');
  const statuses = await get('/commits/' + HEAD + '/status?per_page=100');
  const pr = await get('/pulls/82');
  if (!eligible(pr, checks.check_runs, statuses.statuses)) throw new Error('A37 PR, focus, gate or failed run changed');
  const matrix = JSON.stringify({ include: samples() });
  appendFileSync(process.env.GITHUB_OUTPUT, 'draw=true\nsha=' + HEAD + '\nmatrix=' + matrix + '\n');
  appendSummary('A37 #82 ' + HEAD + '. Tablet day and night. Each pair differs only by Profiles. No CI credit.');
}

export function evidence({ tests, mode, sample }, leg, lines, report) {
  const names = tests.replace('BrowserEntryInstrumentation#', '').split(',');
  const focus = 'focus selected=' + names.length + ' total=17 digest=' + DIGEST + ' steps=' + names.join(',');
  const events = lines.split(/\r?\n/).filter(s => s.includes(' LemmaShard: '))
    .map(s => s.slice(s.indexOf(' LemmaShard: ') + 13).trim()).filter(s => !s.startsWith('why '));
  const fields = leg.trim().split(/\r?\n/);
  const status = fields[5]?.match(/^suite_status=(\d+)$/)?.[1];
  const expected = ['shard=0', 'count=1', 'offset=0', 'sharded=false', 'suite=true', 'suite_status=' + status,
    'exit=' + status, 'tests=' + tests];
  if (!status || expected.join('\n') !== fields.join('\n') || events.length !== names.length + 1 ||
      events[0] !== focus) throw new Error('Missing or inconsistent focus evidence');
  const outcomes = names.map((name, i) => {
    if (events[i + 1] === 'fail index=0 step=' + name) return 'FAIL';
    if (new RegExp('^pass index=0 step=' + name + ' ms=[0-9]+$').test(events[i + 1])) return 'PASS';
    throw new Error('Missing or reordered step');
  });
  if ((status === '0') === outcomes.includes('FAIL')) throw new Error('Step and suite results disagree');
  const bins = a => Array.isArray(a) && a.length === 60 && a.every(v => Number.isSafeInteger(v) && v >= 0);
  if (report.sha !== HEAD || report.mode !== mode || report.sample !== sample || report.tests !== tests ||
      !report.complete || !bins(report.frames) || !report.frames.some(Boolean) ||
      !Array.isArray(report.idleSeconds) || !report.processes?.some(p => p.pid === report.mainPid && p.name === 'main') ||
      !report.processes.every(p => bins(p.submits))) throw new Error('Missing or incomplete drawing evidence');
  return outcomes;
}

export function privateLive(report) {
  const ids = new Set(report.processes.filter(p => p.name === 'lemma_private').map(p => p.pid));
  if (!ids.size) return false;
  return report.censusNs.some(([first, last, pids]) =>
    first >= 0 && last < 60_000_000_000 && pids.some(pid => ids.has(pid)));
}

export function compare(read) {
  const rows = ['| Sample | Theme | Steps | App window FPS | Main idle seen | Private PID in live census |',
    '| --- | --- | --- | --- | --- | --- |'];
  let failed = 0, incomplete = 0;
  for (const entry of samples()) {
    const { sample, mode } = entry;
    const dir = 'shards/browser-device-tablet-' + mode + '-' + sample + '-' + HEAD + '-shard0/';
    const prefix = '| ' + sample + ' | ' + mode + ' | ';
    try {
      const report = JSON.parse(read(dir + 'instrument/a37.json'));
      const outcomes = evidence(entry, read(dir + 'shard/leg.txt'), read(dir + 'shard/lines.txt'), report);
      if (outcomes.includes('FAIL')) failed++;
      const fps = (report.frames.reduce((a, b) => a + b, 0) / 60).toFixed(2);
      // Android can log process death after cleanup has already seen the PID disappear.
      // Retain events as evidence, but never describe a death notification as a live sample.
      const seen = privateLive(report);
      rows.push(prefix + [outcomes.join(' '), fps, report.idleSeconds.length > 0, seen].join(' | ') + ' |');
    } catch {
      incomplete++;
      rows.push(prefix + 'INCOMPLETE | — | — | — |');
    }
  }
  return { rows, failed, incomplete };
}

if (import.meta.url === 'file://' + process.argv[1]) {
  if (process.argv[2] === 'plan') await plan();
  else if (process.argv[2] === 'result') {
    const { rows, failed, incomplete } = compare(path => readFileSync(path, 'utf8'));
    const output = rows.join('\n') + '\n\nFailed legs ' + failed + ', incomplete legs ' + incomplete +
      '. See instrument/a37.json for one-second bins by PID, liveness samples and trace coverage. ' +
      'Window frames and producer submissions are different measurements. No pass credit.';
    appendSummary('## A37 drawing on ' + HEAD + '\n\n' + output);
    console.log(output);
    if (failed || incomplete || process.env.LEGS !== 'success') process.exitCode = 1;
  } else throw new Error('Expected plan or result');
}
