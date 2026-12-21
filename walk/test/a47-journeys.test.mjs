import {strict as assert} from 'node:assert'
import {readFileSync} from 'node:fs'
import {spawnSync} from 'node:child_process'
import {test} from 'node:test'
import {journeys, report, template} from '../canary/journeys.mjs'

const build = {core:'1'.repeat(40), android:'2'.repeat(40), kit:'3'.repeat(40),
  plan:3, device:'phone', api:35, theme:'day'}
const legacy = {...build,kit:'28267758724cb9c82e1d235bdd2279730ded23a3'}
const get = (rows,name) => rows.find(row => row.scenario === name)
const pass = row => Object.assign(row, {outcome:'passed', supported:true, duplicateEffects:false,
  dataLeak:false,observed:[...get(journeys,row.scenario).expected]})

test('each device, theme and permission combination starts on hold', () => {
  for (const device of ['phone','tablet']) for (const theme of ['day','night']) {
    const target = {...build,device,theme}
    const rows = template(target)
    const result = report(rows,target)
    assert.equal(result.summary.passed,0)
    assert.equal(result.summary.pending,20)
    assert.equal(result.holds.length,rows.length)
    assert.equal(result.requiresSeparateStaleKitEvidence,true)
    assert.ok(rows.every(row => row.device === device && row.theme === theme && row.kit === target.kit))
    assert.equal(get(rows,'file-loss').permissions.file,'revoked')
    assert.equal(get(rows,'alert-denial').permissions.notifications,'denied')
    assert.equal(get(rows,'signal-denial').permissions.coarse,'denied')
    assert.equal(get(rows,'goal-evidence').permissions.site,'granted')
    assert.equal(get(rows,'goal-evidence').permissions.expense,'granted')
  }
})

test('the old Drive path with new flags off and a stale Kit denial are independent checks', () => {
  const rows = template(legacy)
  assert.deepEqual(get(rows,'legacy').flags,
    {workflows:false,workflowHosts:false,habitGoals:false,customViews:false,tutorWidgets:false})
  assert.equal(get(rows,'stale-kit').flags.workflows,true)
  pass(get(rows,'legacy'))
  pass(get(rows,'stale-kit'))
  const result = report(rows,legacy)
  assert.equal(result.summary.passed,2)
  assert.equal(result.requiresSeparateStaleKitEvidence,false)
  for (const journey of journeys.filter(item => item.integrated)) {
    const forged = structuredClone(rows)
    pass(get(forged,journey.scenario))
    assert.throws(() => report(forged,legacy), /Invalid/)
  }
})

test('scheduled, revoked and absent hosts never inherit one another’s results', () => {
  const rows = template(build)
  const first = get(rows,'codex-pickup')
  const second = get(rows,'claude-pickup')
  assert.equal(first.mode,'scheduled')
  assert.equal(get(rows,'codex-denial').mode,'manual')
  assert.equal(get(rows,'claude-denial').permissions.workspace,'revoked')
  assert.equal(get(rows,'no-host').mode,'unavailable')
  pass(first)
  Object.assign(second,{outcome:'unsupported',supported:false})
  Object.assign(get(rows,'codex-denial'),{outcome:'denied',supported:true,observed:['claim-refused']})
  const result = report(rows,build)
  assert.deepEqual(result.summary,{passed:1,pending:17,denied:1,unsupported:1,failed:0})
  assert.ok(result.holds.includes('claude-pickup'))
  assert.ok(result.holds.includes('codex-denial'))
  first.supported = false
  assert.throws(() => report(rows,build), /Invalid/)
})

test('rejects incomplete records, stale versions and permission or flag substitution', () => {
  for (const change of [rows => rows.pop(),rows => rows.reverse(),rows => { rows[0] = rows[1] },
    rows => { rows[0].core = '4'.repeat(40) },rows => rows[0].plan++,
    rows => { rows[0].flags.workflows = true },rows => { rows[2].permissions.site = 'granted' },
    rows => { rows[1].provider = 'unverified' },rows => { rows[1].mode = 'automated' },
    rows => { rows[1].android = rows[1].kit },rows => { rows[1].outcome = 'passed' },
    rows => pass(rows[1]).observed.pop(), rows => pass(rows[1]).observed.fill('owner-run')]) {
    const rows = template(build)
    change(rows)
    assert.throws(() => report(rows,build),/Invalid/)
  }
  for (const overrides of [{android:'main'},{core:'0'.repeat(40)},{kit:'unknown'},
    {device:'serial'},{plan:0},{api:78},{theme:'user-provided'}]) {
    assert.throws(() => template({...build,...overrides}),/Invalid/)
  }
})

test('pending, failures and duplicate or privacy incidents cannot become implicit passes', () => {
  for (const field of ['duplicateEffects','dataLeak']) {
    const rows = template(build)
    const entry = pass(get(rows,'deletion'))
    entry[field] = true
    assert.throws(() => report(rows,build),/Invalid/)
    entry.outcome = 'failed'
    assert.equal(report(rows,build).summary.failed,1)
    entry.outcome = 'pending'
    assert.throws(() => report(rows,build),/Invalid/)
  }
})

test('rejects unstructured evidence, private fields and arbitrary codes anywhere in the report', () => {
  for (const change of [row => { row.notes = 'private' },row => { row.permissions.address = 'private' },
    row => { row.flags.owner = true },row => { row.observed = ['private'] },row => { row.scenario = 'private' }]) {
    const rows = template(build)
    change(rows.at(-1))
    assert.throws(() => report(rows,build),error => !error.message.includes('private'))
  }
})

test('CLI reads this exact pin and head, holds an untested matrix and never echoes an invalid record', () => {
  const invoke = (action,input) => spawnSync(process.execPath,
    ['walk/canary/journeys.mjs',action,build.core,'3','phone','35','day','-'],{input,encoding:'utf8'})
  const first = invoke('template')
  assert.equal(first.status,0)
  const rows = JSON.parse(first.stdout)
  assert.equal(rows[0].kit,readFileSync('app/browser/kit.sha','utf8').trim())
  assert.match(rows[0].android,/^[a-f0-9]{40}$/)
  const held = invoke('check',first.stdout)
  assert.equal(held.status,2)
  assert.equal(JSON.parse(held.stdout).summary.passed,0)
  rows.at(-1).notes = 'private-placeholder'
  const refused = invoke('check',JSON.stringify(rows))
  assert.equal(refused.status,1)
  assert.equal(refused.stdout,'')
  assert.ok(!refused.stderr.includes('private-placeholder'))
})

test('Canary selects at most one adapter and the old Kit keeps Drive without workflow bindings', () => {
  const source = path => readFileSync('app/browser/'+path,'utf8')
  const build = source('build.gradle')
  assert.match(build,/supportsJourneys \? 'session\/kit-b56' : 'session\/kit-b52'/)
  for (const member of ['bindWorkflowObservations','mountWorkflowBar','bindSiteActivity','bindWorkflows',
    'ResourceTabSwitcher','LocalResourceTabs','DriveWorkflowHost','DriveWorkflowBar']) assert.ok(build.includes(member))
  const baseline = source('session/kit-b52/InstalledWorkflowKit.kt')
  assert.doesNotMatch(baseline,/\.bindWorkflow|\.mountWorkflow|\.bindSiteActivity/)
  assert.match(baseline,/fun prepare\(host: DriveTaskCompanionHost\) = Unit/)
  const mounted = source('session/kit-b56/InstalledWorkflowKit.kt')
  for (const hook of ['host.bindWorkflows','authority.approvedKit','seat.bindWorkflowObservations',
    'host.mountWorkflowBar','owner::stop','WorkflowAlarms.openRun','live.ownerPaused','it.epoch == initial.epoch']) {
    assert.ok(mounted.includes(hook))
  }
})

test('the owner hook registers history erasure before enabling measurement and retires every session', () => {
  const pkg = 'io/github/mymayankyadav/lemma/'
  const app = readFileSync('android/app/src/canary/java/'+pkg+'lifedata/CanaryLemmaApplication.java','utf8')
  const sources = readFileSync('app/browser/session/kit-b56/InstalledJourneySources.kt','utf8')
  const baseline = readFileSync('app/browser/session/kit-b52/InstalledJourneySources.kt','utf8')
  assert.match(app,/LocalSites\.install\(this, SessionStore::version\);\s*InstalledJourneySources\.install\(\);\s*updateSiteOwner\(\);/)
  assert.match(app,/void phoneDataSessionChanged\(\) \{\s*JourneyAccess\.revoke\(\);/)
  assert.match(app,/!authority\.current\(identity\.owner\(\), identity\.sessionId\(\)\)/)
  assert.match(sources,/fun install\(\) = installSiteActivityKit \{\s*active\(\)\?\.sites/)
  assert.match(baseline,/fun install\(\) = Unit/)
  assert.doesNotMatch(baseline,/installSiteActivityKit|bindLocalFiles|LocalTabAdapter/)
  assert.doesNotMatch(app+sources,/@JavascriptInterface/)
})

test('Personal viewing goes through the picker, closes on grant loss and prevents covered page access', () => {
  const activity = readFileSync('app/browser/src/canary/java/io/github/mymayankyadav/lemma/browser/BrowserActivity.kt','utf8')
  const sources = readFileSync('app/browser/session/kit-b56/InstalledJourneySources.kt','utf8')
  assert.match(activity,/selected = selected != null && !localTabVisible/)
  assert.match(activity,/fun companionPage[^{]*\{\s*if \(localTabVisible \|\|/)
  assert.match(activity,/fun provenanceTab[^{]*\{\s*if \(localTabVisible \|\|/)
  for (const hook of ['activity.bindLocalFiles','host.choose','host.capture','grant.files','active() === grant',
    'if (!admitted()) return close()', 'original != selectedTabRef()', 'worker.shutdown()', 'retired()']) {
    assert.ok(sources.includes(hook))
  }
  assert.doesNotMatch(sources,/pickTaskFile|\.putExtra\(|\.takePersistableUriPermission\(|\.loadUri\(/)
})
