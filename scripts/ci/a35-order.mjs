// SPDX-License-Identifier: MPL-2.0
// One read-only experiment on the failed A35 head. Never updates focused or merge statuses.
import { appendFileSync, readFileSync } from 'node:fs';
import { api, appendSummary, REPO, repoPath } from './lib.mjs';
import { parseFocused, FOCUSED } from './focused.mjs';

const REPOSITORY = 'Mymayankyadav/lemma-android';
export const HEAD = '5d61d599e4d4d7288d882a3eee2e5919a5b4d5e9';
const BASE = '93424fb588f4892586b9e72662dbe7011165149a';
const FAILED = `https://github.com/${REPOSITORY}/actions/runs/50306462787`;
const SUITE_DIGEST = '8abcefaab8ce249fe183bc32c4982518acf47ad35b3d10205224f03e2f42c2f0';
const KIT = 'MiniKitInstrumentation';
const V12 = 'A35MiniV12Instrumentation';
const PAIR = `${KIT},${V12}`;

// Never take a ref, test name or matrix fragment from the PR.
export function eligible(pr, checks, statuses) {
  const latest = name => checks.filter(c => c.name === name)
    .sort((a, b) => b.id - a.id)[0];
  const gate = latest('gate');
  const focused = statuses.find(s => s.context === FOCUSED);
  return pr.number === 68 && pr.state === 'open' && pr.draft === false &&
    pr.head.repo?.full_name === REPOSITORY && pr.head.ref === 'task/A35-mini-browser' && pr.head.sha === HEAD &&
    pr.base.repo?.full_name === REPOSITORY && pr.base.ref === 'integration/lemma-android' && pr.base.sha === BASE &&
    !pr.labels.some(l => l.name === 'hold') && parseFocused(pr.body)?.tests === PAIR &&
    gate?.status === 'completed' && gate.conclusion === 'success' && latest('pr-gate')?.conclusion !== 'failure' &&
    focused?.state === 'failure' && focused.target_url === FAILED;
}

export function samples() {
  const cases = [];
  for (const [name, tests] of [['mini', KIT], ['v12', V12], ['pair', PAIR]]) {
    for (const repeat of [1, 2, 3]) {
      for (const device of ['phone', 'tablet']) {
        for (const mode of ['day', 'night']) {
          cases.push({ sample: `a35-${name}-${repeat}`, tests, device, mode, shard: 0 });
        }
      }
    }
  }
  return cases;
}

async function plan() {
  if (REPO !== REPOSITORY || process.env.GITHUB_REF !== 'refs/heads/main' ||
      process.env.GITHUB_EVENT_NAME !== 'push' || process.env.GITHUB_RUN_ATTEMPT !== '1') {
    throw new Error('Expected the original main push');
  }
  const get = path => api('GET', repoPath(path));
  const checks = await get(`/commits/${HEAD}/check-runs?per_page=100`);
  const statuses = await get(`/commits/${HEAD}/status?per_page=100`);
  const pr = await get('/pulls/68');
  if (!eligible(pr, checks.check_runs, statuses.statuses)) throw new Error('A35 head, scope or gate no longer matches');
  const matrix = JSON.stringify({ include: samples() });
  appendFileSync(process.env.GITHUB_OUTPUT, `sha=${HEAD}\nmatrix=${matrix}\n`);
  appendSummary(`A35 #68 at ${HEAD} runs each named step alone and both in suite order, three samples each.`);
}

export function artifact({ device, mode, sample }) {
  return `browser-device-${device}-${mode}-${sample}-${HEAD}-shard0`;
}

// Record each step separately, including a pass after a failure. Reject missing, duplicate or reordered results.
export function evidence({ tests }, leg, lines) {
  const names = tests.split(',');
  const expected = `focus selected=${names.length} total=16 digest=${SUITE_DIGEST} steps=${tests}`;
  const events = lines.split(/\r?\n/).filter(line => line.includes(' LemmaShard: '))
    .map(line => line.slice(line.indexOf(' LemmaShard: ') + ' LemmaShard: '.length).trim())
    .filter(line => !line.startsWith('why '));
  const fields = leg.trim().split(/\r?\n/);
  const status = fields[5]?.match(/^suite_status=(\d+)$/)?.[1];
  const header = ['shard=0', 'count=1', 'offset=0', 'sharded=false', 'suite=true',
    `suite_status=${status}`, `exit=${status}`, `tests=${tests}`];
  if (!status || header.join('\n') !== fields.join('\n') || events.length !== names.length + 1 ||
      events[0] !== expected) throw new Error('Missing or inconsistent focus evidence');
  const outcomes = names.map((name, i) => {
    const event = events[i + 1];
    if (event === `fail index=0 step=${name}`) return 'FAIL';
    if (new RegExp(`^pass index=0 step=${name} ms=[0-9]+$`).test(event)) return 'PASS';
    throw new Error('Missing or out-of-order step');
  });
  if ((status === '0') === outcomes.includes('FAIL')) throw new Error('Step and suite results disagree');
  return outcomes;
}

export function compare(read) {
  const rows = ['| Sample | Device | Mode | MiniKit | A35MiniV12 |', '| --- | --- | --- | --- | --- |'];
  let incomplete = 0;
  let failed = 0;
  for (const entry of samples()) {
    const { sample, tests, device, mode } = entry;
    let outcomes;
    try {
      const root = `shards/${artifact(entry)}/shard`;
      outcomes = evidence(entry, read(`${root}/leg.txt`), read(`${root}/lines.txt`));
      if (outcomes.includes('FAIL')) failed++;
    } catch {
      incomplete++;
      outcomes = tests.split(',').map(() => 'INCOMPLETE');
    }
    const result = name => outcomes[tests.split(',').indexOf(name)] || '—';
    rows.push(`| ${sample} | ${device} | ${mode} | ${result(KIT)} | ${result(V12)} |`);
  }
  return { rows, failed, incomplete };
}

if (import.meta.url === `file://${process.argv[1]}`) {
  if (process.argv[2] === 'plan') await plan();
  else if (process.argv[2] === 'result') {
    const { rows, failed, incomplete } = compare(path => readFileSync(path, 'utf8'));
    appendSummary(`## A35 order comparison at ${HEAD}\n\n${rows.join('\n')}\n\n${failed} failed legs and ${incomplete} incomplete legs.`);
    console.log(rows.join('\n'));
    if (failed || incomplete || process.env.LEGS !== 'success') process.exitCode = 1;
  } else throw new Error('Expected plan or result');
}
