import {readFileSync} from 'node:fs'
import {test} from 'node:test'
import assert from 'node:assert/strict'

const android = 'android/app/src/canary/java/io/github/mymayankyadav/lemma/'
const source = path => readFileSync(path, 'utf8')

test('Canary starts settings checks only after session installation and positive Kit registration', () => {
  const app = source(android+'lifedata/CanaryLemmaApplication.java')
  const lifecycle = source(android+'lifedata/JourneyLifecycle.java')
  const browser = source('app/browser/src/canary/java/io/github/mymayankyadav/lemma/browser/BrowserActivity.kt')
  const legacy = source('app/browser/session/kit-b52/InstalledJourneySources.kt')
  const linked = source('app/browser/session/kit-b56/InstalledJourneySources.kt')
  assert.match(legacy,/fun ready\(\) = false/)
  assert.match(linked,/verified = JourneyKitCheck\.linked\(LocalSites\.installed\?\.kit != null\)/)
  assert.match(app,/InstalledJourneySources\.install\(\);\s*updateSiteOwner\(\);\s*if \(InstalledJourneySources\.ready\(\)\) journeyLifecycle = new JourneyLifecycle\(this, sessions\);/)
  assert.match(app,/JourneyAccess\.revoke\(\);\s*if \(journeyLifecycle != null\) journeyLifecycle\.sessionChanged\(\);/)
  for (const hook of ['sessions.currentSession()', 'new CoreAccess(', 'new CanaryJourneyOwner(',
      'SessionStore::version', 'InstalledJourneySources::ready', 'app::bindJourneySources',
      'app.registerActivityLifecycleCallbacks(this)', 'if (started == 0) return;', 'owner.refresh()']) {
    assert.ok(lifecycle.includes(hook), hook)
  }
  assert.ok(browser.includes('journeySubscription = JourneyAccess.observe'))
  assert.ok(browser.includes('journeySubscription?.close()'))
  assert.ok(browser.includes('siteWindow?.refresh()'))
  assert.ok(browser.includes('InstalledJourneySources.mount('))
  assert.doesNotMatch(lifecycle, /@JavascriptInterface|\.getIntent\(|getStringExtra|\.putExtra\(/)
})

test('the installed promise uses the workspace guard, native selection and scoped sources', () => {
  const facade = source('android/app/src/main/java/io/github/mymayankyadav/lemma/bridge/LifeBridgeFacade.java')
  const app = source(android+'lifedata/CanaryLemmaApplication.java')
  const manager = source(android+'lifedata/CanaryLocalMeasures.java')
  const chooser = source(android+'lifedata/DeviceSelection.java')
  const site = source('app/browser/session/src/main/kotlin/io/github/mymayankyadav/lemma/browser/activity/SiteSettings.kt')
  assert.match(facade, /@PluginMethod\s+public void localMeasure\(PluginCall call\) \{\s+invoke\("localMeasure", call\);/)
  assert.match(facade, /"localMeasure" -> resolvePhoneData\(bridge, method, call\);/)
  assert.match(facade, /private void resolvePhoneData\([\s\S]+?withWorkspace\(bridge,[\s\S]+?provider\.phoneDataCall\([\s\S]+?destroyed \|\| !current\.getAsBoolean\(\)/)
  assert.match(app, /case "localMeasure" -> measures\.call\(activity, arguments, current, reply\);/)
  for (const hook of ['sessions.currentIdentity(', 'stamp == SessionStore.version()', 'window == generation',
      'JourneyAccess.habits(', 'JourneyAccess.sharing(', 'SiteMeasures.approveShare(', 'SiteMeasures.readShare(',
      'SiteMeasures.remove(', 'SiteMeasures.approve(', 'SiteMeasures.read(', 'app.deviceMeasures(',
      'source.approve(', 'source.read(', 'source.remove(', 'siteGrants.clear()', 'source.close()']) {
    assert.ok(manager.includes(hook), hook)
  }
  // A renewed token is announced like any other change, so the bindings learn which session is stored now.
  assert.match(manager, /user = stored\(\);\s*main\.post\(\(\) -> \{\s*siteGrants\.clear\(\);\s*siteGrants\.follow\(user\);\s*retire\(\);/)
  assert.match(manager, /return sessions\.siteIdentity\(\);/)
  assert.match(site, /fun approveShare\([\s\S]*?\) = confirm\(activity, owner, sessionId, requested, expiresAt, true\)/)
  assert.match(site, /fun readShare\([\s\S]*?\) = project\(activity, owner, sessionId, requested, grant, true\)/)
  for (const hook of ['settings.apps()', 'settings.access()', 'FLAG_SECURE', 'setSaveEnabled(false)',
      'setFilterTouchesWhenObscured(true)', 'IME_FLAG_NO_PERSONALIZED_LEARNING', 'host.hasWindowFocus()']) {
    assert.ok(chooser.includes(hook), hook)
  }
  assert.doesNotMatch(chooser, /getIntent\(|\.putExtra\(|JSONArray|JSONObject|[.](?:get|opt)Double\(|\bLog\./)
})

test('native run selection mounts the exact executor and signed schedule before returning a runner', () => {
  const pkg = 'io/github/mymayankyadav/lemma/browser/'
  const controller = source('app/browser/src/canary/java/'+pkg+'features/DriveTaskController.kt')
  const browser = source('app/browser/src/canary/java/'+pkg+'BrowserActivity.kt')
  const adapter = source('app/browser/session/kit-b56/InstalledWorkflowKit.kt')
  const participant = source('app/browser/session/src/main/kotlin/'+pkg+'drive/WorkflowAlarms.kt')
  for (const hook of ['ActiveJourney.workflows(target.owner)', 'WorkflowDiscovery(target, port, ::valid)',
      'NativeSchedule(target, port, ::valid', 'WorkflowAlarms.schedules(source,', 'source.optIn(isChecked)',
      'Needs input', 'activity.bindWorkflow(', 'runtime.attach(runner)', 'Workflow Inbox', 'clearSchedule()']) {
    assert.ok(controller.includes(hook), hook)
  }
  assert.match(adapter,/runtime as\? NativeWorkflowSession \?: return null/)
  assert.match(adapter,/NativeWorkflowAdapter\(session,/)
  assert.match(browser,/if \(host\.controls == null\) \{[\s\S]+?host\.close\(\)[\s\S]+?return null[\s\S]+?host\.observeSchedule\(\)/)
  assert.match(participant,/!authority\.alertsAllowed\(\)/)
  assert.match(participant,/authority\.quietUntil\(\)/)
  assert.match(participant,/Manifest\.permission\.POST_NOTIFICATIONS/)
})

test('native workflow Stop retires local measure reads before the asynchronous stop receipt', () => {
  const pkg = 'io/github/mymayankyadav/lemma/browser/'
  const drive = 'app/browser/session/src/main/kotlin/'+pkg+'drive/'
  const host = source(drive+'AndroidWorkflowHost.kt')
  const browser = source('app/browser/src/canary/java/'+pkg+'BrowserActivity.kt')
  const panel = source('app/browser/src/canary/java/'+pkg+'features/DriveTaskController.kt')
  const kit = source('app/browser/session/kit-b56/InstalledWorkflowKit.kt')
  const manager = source(android+'lifedata/CanaryLocalMeasures.java')
  assert.match(panel, /button\("Stop run"\) \{ stopRun\(bound\) \}/)
  assert.match(panel, /private fun stopRun\(bound: NativeWorkflowSession\) \{\s*if \(session !== bound\) return\s*session = null\s*localStop\.visibility = View\.GONE\s*activity\.releaseWorkflow\(bound\.device\.run, true\)/)
  assert.match(browser, /if \(stop\) active\.stop\(\) else active\.close\(\)/)
  assert.match(kit, /controls\.attach\([\s\S]*?owner::stop\)/)
  assert.match(host, /fun stop\(\) \{\s*closed = true\s*runner\.retire\(\)\s*JourneyAccess\.stopWorkflow\(binding\.owner\)[\s\S]*?CompletableFuture\.runAsync \{\s*runner\.stop\(\)\s*runner\.syncStop\(\)/)
  assert.equal(host.match(/JourneyAccess\.stopWorkflow\(/g)?.length, 2)
  assert.match(manager, /current = \(\) -> call\.current\(reads\) &&/)
  assert.match(manager, /done = result -> host\.runOnUiThread\(\(\) -> \{\s*if \(!current\.getAsBoolean\(\)\)/)
  assert.match(manager, /siteGrants\.put\(call, scope,[\s\S]*?window, System\.currentTimeMillis\(\), reads\)/)
  assert.ok(manager.includes('MeasureSources.site(reading, reads, done);'))
  assert.ok(manager.includes('sources.put(token, source, reads, host::runOnUiThread);'))
})

test('terminal detach closes the same measure window without turning suspend into remote Stop', () => {
  const pkg = 'io/github/mymayankyadav/lemma/browser/'
  const drive = 'app/browser/session/src/main/kotlin/'+pkg+'drive/'
  const host = source(drive+'AndroidWorkflowHost.kt')
  const runtime = source(drive+'NativeWorkflowSession.kt')
  const panel = source('app/browser/src/canary/java/'+pkg+'features/DriveTaskController.kt')
  assert.match(runtime, /projection\.state in terminal -> end\([\s\S]*?private fun end\([\s\S]*?finish\(\)/)
  assert.match(panel, /runtime = NativeWorkflowSession\([\s\S]*?activity\.releaseWorkflow\(device\.run, false\)/)
  const close = host.slice(host.indexOf('override fun close()'), host.indexOf('fun stop()'))
  assert.match(close, /runner\.retire\(\)[\s\S]*?JourneyAccess\.stopWorkflow\(binding\.owner\)\s*runtime\?\.cancel\(run\)[\s\S]*?runner\.suspendForOwner\(\)/)
  assert.doesNotMatch(close, /runner\.(?:stop|syncStop)\(/)
})

test('workspace Stop authenticates before dispatch and needs no measure source or feature', () => {
  const manager = source(android+'lifedata/CanaryLocalMeasures.java')
  assert.match(manager, /Predicate<Identity> authenticated = candidate -> \(stamp & 1L\) == 0 && workspace\.getAsBoolean\(\) &&\s*sessions\.currentIdentity\(candidate\.owner\(\), candidate\.sessionId\(\)\) && stamp == SessionStore\.version\(\);\s*if \(call\.stopping\(\)\) \{\s*send\.accept\(call\.stopWorkflow\(authenticated\)\);\s*return;\s*\}\s*Identity user = call\.identity\(\);/)
  assert.match(manager, /current = \(\) -> call\.current\(reads\) && authenticated\.test\(user\) &&/)
})
