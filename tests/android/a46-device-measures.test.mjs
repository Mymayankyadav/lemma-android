import assert from 'node:assert/strict'
import {existsSync, readFileSync} from 'node:fs'
import {test} from 'node:test'

const source = 'android/app/src/'
const module = source + 'canary/java/io/github/mymayankyadav/lemma/lifedata/'
const read = path => readFileSync(path,'utf8')
const provider = read(module + 'CanaryDeviceMeasures.java')
const boundary = read(module + 'DeviceMeasures.java')

test('the Canary variant alone declares the optional coarse permission', () => {
  for (const variant of ['main','community','canary']) {
    const manifest = source + variant + '/AndroidManifest.xml'
    const xml = existsSync(manifest) ? read(manifest) : ''
    assert.deepEqual(xml.match(/android\.permission\.ACCESS_\w*LOCATION/g) ?? [],
      variant==='canary' ? ['android.permission.ACCESS_COARSE_LOCATION'] : [])
    if (variant==='canary') for (const feature of ['location','location.network'])
      assert.ok(xml.includes('android:name="android.hardware.' + feature + '" android:required="false"'))
  }
})

test('foreground single-read adapter cannot register a listener, stream or precise permission', () => {
  assert.equal((provider.match(/\.getCurrentLocation\(/g) ?? []).length,1)
  assert.match(provider,/getCurrentLocation\(LocationManager.NETWORK_PROVIDER, signal/)
  assert.match(provider,/permission.launch\(Manifest.permission.ACCESS_COARSE_LOCATION\)/)
  assert.match(provider,/getCurrentState\(\).isAtLeast\(Lifecycle.State.RESUMED\)/)
  assert.match(provider,/power.isInteractive\(\)/)
  assert.match(provider,/keyguard.isKeyguardLocked\(\)/)
  assert.doesNotMatch(provider,/requestLocationUpdates|getLastKnownLocation|ACCESS_(FINE|BACKGROUND)_LOCATION|GPS_PROVIDER/)
})

test('coordinates end inside the one callback, before the caller receives a result', () => {
  assert.equal((provider.match(/fix\.get(Latitude|Longitude)\(\)/g) ?? []).length,2)
  assert.ok(provider.includes('Location.distanceBetween(fix.getLatitude(), fix.getLongitude(),'))
  assert.ok(provider.lastIndexOf('fix.reset()') > provider.indexOf('Location.distanceBetween('))
  assert.ok(provider.indexOf('callback.accept(match)') > provider.lastIndexOf('fix.reset()'))
  assert.doesNotMatch(boundary,/latitude|longitude|distanceBetween|android\.location/i)
  assert.doesNotMatch(provider + boundary,/\bLog\.|println\(|getSharedPreferences|\.write\(|\.putExtra\(|\.toBundle\(|@JavascriptInterface/)
})
