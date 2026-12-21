import assert from 'node:assert/strict'
import {existsSync, readFileSync} from 'node:fs'
import {test} from 'node:test'

const source = 'android/app/src/'
const module = source + 'canary/java/io/github/mymayankyadav/lemma/lifedata/'
const read = path => readFileSync(path,'utf8')
const provider = read(module + 'CanaryDeviceMeasures.java')
const boundary = read(module + 'DeviceMeasures.java')

test('the Canary variant alone declares precise and approximate location, never background', () => {
  for (const variant of ['main','community','canary']) {
    const manifest = source + variant + '/AndroidManifest.xml'
    const xml = existsSync(manifest) ? read(manifest) : ''
    assert.deepEqual(xml.match(/android\.permission\.ACCESS_\w*LOCATION/g) ?? [],
      variant==='canary' ? ['android.permission.ACCESS_COARSE_LOCATION','android.permission.ACCESS_FINE_LOCATION'] : [])
    assert.doesNotMatch(xml,/BACKGROUND_LOCATION|foregroundServiceType="[^"]*location/)
    if (variant==='canary') for (const feature of ['location','location.network','location.gps'])
      assert.ok(xml.includes('android:name="android.hardware.' + feature + '" android:required="false"'))
  }
})

test('foreground single-read adapter asks once for precise or approximate and cannot register a listener or stream', () => {
  assert.equal((provider.match(/\.getCurrentLocation\(/g) ?? []).length,1)
  assert.match(provider,/getCurrentLocation\(provider, signal/)
  // A grant ended between the check and the call gives no reading instead of a crash.
  assert.match(provider,/getCurrentLocation\(provider, signal[^;]*;\s+\} catch \(SecurityException \w+\) \{[^}]*callback\.accept\(null\)/)
  // Fused only for a precise grant; an approximate grant keeps the network provider.
  assert.match(provider,/accuracy == Accuracy.PRECISE && Build.VERSION.SDK_INT >= 31\s+&& manager.isProviderEnabled\(LocationManager.FUSED_PROVIDER\)\s+\? LocationManager.FUSED_PROVIDER : LocationManager.NETWORK_PROVIDER/)
  // One system sheet offering both; no second request that would ask an approximate grant up to precise.
  assert.equal((provider.match(/\.launch\(/g) ?? []).length,1)
  assert.match(provider,/permission.launch\(new String\[\] \{\s+Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION\}\)/)
  assert.match(provider,/new ActivityResultContracts.RequestMultiplePermissions\(\)/)
  assert.doesNotMatch(provider,/ActivityResultContracts.RequestPermission\(\)|shouldShowRequestPermissionRationale/)
  assert.match(provider,/getCurrentState\(\).isAtLeast\(Lifecycle.State.RESUMED\)/)
  assert.match(provider,/power.isInteractive\(\)/)
  assert.match(provider,/keyguard.isKeyguardLocked\(\)/)
  assert.doesNotMatch(provider,/requestLocationUpdates|getLastKnownLocation|ACCESS_BACKGROUND_LOCATION|GPS_PROVIDER/)
})

test('coordinates end inside the one callback, before the caller receives a result', () => {
  assert.equal((provider.match(/fix\.get(Latitude|Longitude)\(\)/g) ?? []).length,2)
  assert.ok(provider.includes('Location.distanceBetween(fix.getLatitude(), fix.getLongitude(),'))
  assert.ok(provider.lastIndexOf('fix.reset()') > provider.indexOf('Location.distanceBetween('))
  assert.ok(provider.indexOf('callback.accept(match)') > provider.lastIndexOf('fix.reset()'))
  assert.doesNotMatch(boundary,/latitude|longitude|distanceBetween|android\.location/i)
  assert.doesNotMatch(provider + boundary,/\bLog\.|println\(|getSharedPreferences|\.write\(|\.putExtra\(|\.toBundle\(|@JavascriptInterface/)
})
