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
