import {execFileSync} from 'node:child_process'
import {readFileSync} from 'node:fs'
import {pathToFileURL} from 'node:url'

// Every identifier is a closed enum. Do not add owner text, route arguments, screenshots or handles.
const flags = ['workflows', 'workflowHosts', 'habitGoals', 'customViews', 'tutorWidgets']
const scopes = ['notifications', 'workspace', 'file', 'screenTime', 'site', 'coarse', 'expense']
const b52 = '28267758724cb9c82e1d235bdd2279730ded23a3'
const digest = /^[a-f0-9]{40}$/
const spec = (scenario, on, steps, expected, options = {}) => ({
  scenario, on, steps, expected, permissions: {}, mode: 'local', provider: 'none', ...options,
})
const workflows = ['workflows']
const hosts = ['workflows', 'workflowHosts']
const goals = ['habitGoals', 'customViews']
const tutor = ['customViews', 'tutorWidgets']

export const journeys = [
  spec('legacy', [],
    'Disable all five flags. Open the existing Drive task, enter Watch, take over, reopen the native decision and Stop.',
    ['drive-usable', 'no-workflow-controls', 'decision-native', 'stop-reachable']),
  spec('editor', workflows,
    'Open Life, Workflows. Draft, simulate, publish and run a bounded wait on the selected task. Pause, reopen the same run from Companion, then resume once.',
    ['owner-run', 'same-cursor', 'fresh-lease', 'single-output'], {integrated:true}),
  spec('late-reply', workflows,
    'Start a wait. Move to a different tab and try a stale reply. Return with fresh permission, Stop and deliver a second delayed reply.',
    ['wrong-tab-blocked', 'late-result-fenced', 'stop-reachable'], {integrated:true}),
  spec('process-loss', workflows,
    'Interrupt the app before and after a synthetic write. Reopen and inspect pending receipts before attempting another step.',
    ['checkpoint-restored', 'unresolved-visible', 'single-delivery'], {integrated:true}),
  spec('alert-denial', workflows,
    'Deny notifications. Lock and reopen beyond the deadline. Inspect the Workflow Inbox and use the return link.',
    ['no-alert', 'inbox-retained', 'owner-run'], {permissions:{notifications:'denied'}, integrated:true}),
  ...['codex','claude'].flatMap(provider => [
    spec(provider + '-pickup', hosts,
      'Attach a synthetic scheduled workspace and test it once. Claim and report one request, replay its ID, then let another request time out and cancel it.',
      ['single-claim', 'single-report', 'timeout-visible', 'cancelled'],
      {mode:'scheduled', provider, permissions:{workspace:'granted'}}),
    spec(provider + '-denial', hosts,
      'Revoke the workspace grant during pickup. Reopen the same request and check that only authorized manual fallback remains.',
      ['claim-refused', 'scope-preserved', 'manual-only'],
      {mode:'manual', provider, permissions:{workspace:'revoked'}}),
  ]),
  spec('no-host', hosts,
    'Remove the workspace host. Attempt pickup from the active run. Check the manual fallback and Stop.',
    ['host-unavailable', 'no-automatic-wake', 'stop-reachable'], {mode:'unavailable'}),
  spec('stale-kit', workflows,
    'Use the documented B52 build. Open a normal Drive task, attempt workflow controls and return to the baseline task.',
    ['no-workflow-controls', 'drive-usable', 'stop-reachable'], {mode:'unavailable', stale:true}),
  spec('file-samples', workflows,
    'Use the system picker with walk/datasets/walk-handout.pdf and a synthetic local recording. Request pages and a 16-position interval batch. Follow a preview and compare requested and decoded positions.',
    ['pages-rendered', 'decoded-times', 'missing-labelled', 'no-upload'], {permissions:{file:'granted'}, integrated:true}),
  spec('file-loss', workflows,
    'Revoke the file during sampling. Close the tab and inspect the old contact sheet and link after restarting.',
    ['late-result-fenced', 'viewer-unavailable', 'no-retained-handle'], {permissions:{file:'revoked'}, integrated:true}),
  spec('goal-evidence', goals,
    'In Progress create a compound goal from synthetic approved totals. Replay 199.99, 200 and 200.01 in INR against a 200 limit. Change one entry, add an overlap, cross midnight and remove coverage. Inspect evidence and remove its view.',
    ['threshold-exact', 'deduplicated', 'day-split', 'partial-unknown', 'evidence-retained'],
    {permissions:{expense:'granted',screenTime:'granted',site:'granted'}, integrated:true}),
  spec('signal-denial', goals,
    'Deny a foreground area check and read the independent app total. Grant a single reading, lock during the next request and recheck after expiry.',
    ['no-inference', 'app-total-independent', 'fresh-consent', 'screen-lock-fenced'],
    {permissions:{coarse:'denied',screenTime:'granted'}}),
  spec('tutor', tutor,
    'Open a completed Checkpoint Tutor connector reply with the approved slope example. Compare x=2 to slope 4 in the table. Preview, cancel, then insert the chosen values into a draft containing ink and an equation.',
    ['plot-matches-table', 'draft-preserved', 'no-send', 'no-grade', 'citations-usable']),
  spec('offline', tutor,
    'Reopen the authorized text offline. Disable each widget flag independently. Restore flags, remove the binding and reopen an active exam.',
    ['text-accessible', 'no-private-view', 'no-exam-controls', 'draft-preserved'], {mode:'offline'}),
  spec('rollback', flags,
    'In a goal, a run and a Tutor reply try an invalid layout and an over-budget calculation. Revoke the grant, roll back, remove the view and disable all five flags.',
    ['fallback-table', 'scope-rechecked', 'evidence-retained', 'stop-reachable', 'text-accessible'], {integrated:true}),
  spec('deletion', flags,
    'Use a disposable test account with synthetic grants. Sign out during a pending callback. Test deletion only in the isolated test environment, then inspect the reopened app with a different test owner.',
    ['no-old-owner', 'no-late-effect', 'no-private-view', 'grants-cleared'], {integrated:true}),
  spec('accessibility', flags,
    'With TalkBack and 200% text rotate the phone or tablet. Navigate Life, Progress, Inbox and Tutor. Return from a native decision and find Stop by focus order.',
    ['labels-readable', 'focus-restored', 'no-clipping', 'stop-reachable'], {integrated:true}),
  spec('size', flags,
    'Use the existing packaged APK and release size checks on these exact revisions. Record only their result.',
    ['existing-gates-green']),
]

const fail = () => { throw new Error('Invalid or sensitive journey record') }
const exact = (value, fields) => {
  if (!value || typeof value !== 'object' || Array.isArray(value) ||
      Object.keys(value).length !== fields.length || fields.some(key => !Object.hasOwn(value,key))) fail()
}
const isRevision = value => typeof value === 'string' && digest.test(value) && !/^0+$/.test(value)
const matches = (first,second) => typeof first === 'object' && first !== null && !Array.isArray(first) &&
  (exact(first,Object.keys(second)), Object.entries(second).every(([key,value]) => first[key] === value))

export function template(build) {
  exact(build, ['kit','android','core','plan','device','api','theme'])
  if (![build.kit,build.android,build.core].every(isRevision) || !['phone','tablet'].includes(build.device) ||
      !['day','night'].includes(build.theme) || !Number.isInteger(build.plan) || build.plan < 1 || build.plan > 2147483647 ||
      !Number.isInteger(build.api) || build.api < 26 || build.api > 36) fail()
  return journeys.filter(j => !j.stale || build.kit === b52).map(j => ({
    ...build, scenario:j.scenario, flags:Object.fromEntries(flags.map(flag => [flag,j.on.includes(flag)])),
    permissions:Object.fromEntries(scopes.map(scope => [scope,j.permissions[scope] ?? 'unused'])),
    provider:j.provider, mode:j.mode, outcome:'pending', supported:null, observed:[], duplicateEffects:null, dataLeak:null,
  }))
}

/** Validate the entire packet before printing any result. Only known, ordered evidence codes are accepted. */
export function report(records,build) {
  const required = template(build)
  if (!Array.isArray(records) || records.length !== required.length) fail()
  const summary = {passed:0, pending:0, denied:0, unsupported:0, failed:0}
  const holds = []
  required.forEach((expected,i) => {
    const item = records[i], spec = journeys.find(j => j.scenario === expected.scenario)
    exact(item,Object.keys(expected))
    for (const key of [...Object.keys(build),'scenario','provider','mode']) if (item[key] !== expected[key]) fail()
    if (!matches(item.flags,expected.flags) || !matches(item.permissions,expected.permissions) ||
        !Object.hasOwn(summary,item.outcome) || typeof item.outcome !== 'string' ||
        !Array.isArray(item.observed) || new Set(item.observed).size !== item.observed.length ||
        item.observed.some(code => !spec.expected.includes(code))) fail()
    if (![item.duplicateEffects,item.dataLeak,item.supported].every(value => [null,false,true].includes(value))) fail()
    if (item.outcome === 'unsupported' && item.supported !== false) fail()
    if (item.outcome === 'passed' && (item.supported !== true || item.duplicateEffects !== false || item.dataLeak !== false ||
        item.observed.length !== spec.expected.length || (spec.integrated && build.kit === b52) ||
        (spec.stale && build.kit !== b52))) fail()
    if (item.outcome === 'pending' && (item.supported !== null || item.observed.length || item.duplicateEffects !== null || item.dataLeak !== null)) fail()
    if ((item.dataLeak || item.duplicateEffects) && item.outcome !== 'failed') fail()
    summary[item.outcome]++
    if (item.outcome !== 'passed') holds.push(item.scenario)
  })
  return {summary,holds,requiresSeparateStaleKitEvidence:build.kit !== b52}
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  try {
    const [command,core,plan,device,api,theme,file] = process.argv.slice(2)
    const git = (...args) => execFileSync('git',args,{encoding:'utf8',stdio:['ignore','pipe','ignore']}).trim()
    const build = {core,plan:Number(plan),device,api:Number(api),theme,android:git('rev-parse','HEAD'),
      kit:git('show','HEAD:app/browser/kit.sha')}
    if(command==='steps') process.stdout.write(JSON.stringify(journeys,null,2)+'\n')
    else if(command==='template') process.stdout.write(JSON.stringify(template(build),null,2)+'\n')
    else if(command==='check') {
      const result = report(JSON.parse(readFileSync(file === '-' ? 0 : file,'utf8')),build)
      process.stdout.write(JSON.stringify(result,null,2)+'\n')
      if(result.holds.length) process.exitCode=2
    } else fail()
  } catch {
    process.stderr.write('Invalid or sensitive journey record. No field values were printed.\n')
    process.exitCode=1
  }
}
