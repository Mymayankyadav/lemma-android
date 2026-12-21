import {readFileSync} from 'node:fs'
import {test} from 'node:test'
import assert from 'node:assert/strict'

const source = path => readFileSync(path, 'utf8')
const pkg = 'io/github/mymayankyadav/lemma/browser/'

test('the adapter set, not its runtime check, decides whether the landed Drive workflow path stays', () => {
  assert.match(source('app/browser/session/kit-b52/InstalledJourneySources.kt'), /const val LEGACY_KIT = true/)
  assert.match(source('app/browser/session/kit-b56/InstalledJourneySources.kt'), /const val LEGACY_KIT = false/)
})

test('the legacy adapter keeps discovery and binding and creates no schedule source', () => {
  const controller = source('app/browser/src/canary/java/'+pkg+'features/DriveTaskController.kt')
  const browser = source('app/browser/src/canary/java/'+pkg+'BrowserActivity.kt')
  assert.match(controller, /val legacy = InstalledJourneySources\.LEGACY_KIT\s*val admission = ActiveJourney\.workflows\(target\.owner\)\s*if \(!WorkflowGates\.discovery\(legacy, admission != null\)\) return/)
  assert.doesNotMatch(controller, /ActiveJourney\.workflows\(target\.owner\) \?: return/)
  assert.match(controller, /WorkflowGates\.admissionCurrent\(legacy, ActiveJourney\.workflows\(target\.owner\) === admission\)/)
  assert.match(controller, /val source = if \(!WorkflowGates\.schedules\(legacy\)\) null/)
  assert.match(controller, /if \(source != null\) area\.addView\(scheduleRow\)/)
  assert.match(controller, /WorkflowGates\.sharedCompanion\(InstalledJourneySources\.LEGACY_KIT\)\) companionBinding else taskCompanion/)
  assert.match(controller, /private val companionBinding by lazy\(LazyThreadSafetyMode\.NONE\) \{ createCompanion\(\)\.also\(controls::prepare\) \}/)
  assert.match(browser, /\.getOrNull\(\) \?: WorkflowGates\.withoutControls\(InstalledJourneySources\.LEGACY_KIT\)\s*if \(host\.controls == null\) \{/)
})

test('one owner binds the Companion workflow link and the search handoff follows it', () => {
  const controller = source('app/browser/src/canary/java/'+pkg+'features/DriveTaskController.kt')
  assert.equal(controller.match(/SelectedRunKit\.bind\(/g)?.length, 1)
  assert.match(controller, /private val taskCompanion by lazy \{\s*createCompanion\(\)\.also \{ binding ->\s*runKit = SelectedRunKit\.bind\(binding,/)
  assert.match(controller, /private fun runBar\(seat: WorkflowSeat\) = if \(WorkflowGates\.sharedCompanion\(InstalledJourneySources\.LEGACY_KIT\)\)\s*companion\(\) != null && ActiveJourney\.workflows\(seat\.owner\) != null\s*else runKit\?\.mounted\(seat\.task, seat\.session\) == true/)
  assert.match(controller, /return runBar\(anchor\) && enabled\(\) &&/)
  assert.match(controller, /if \(!enabled\(\) \|\| !runBar\(check\.seat\)\) return RunBlock\.PHONE/)
  assert.match(controller, /WorkflowGates\.admissionCurrent\(legacy, ActiveJourney\.workflows\(check\.seat\.owner\) === admission\)/)
})
