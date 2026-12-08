// @vitest-environment node
import { spawnSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { dirname, join, resolve } from 'node:path'
import { afterEach, expect, it } from 'vitest'

const script = resolve('scripts/build-community-android.sh')
const androidRevision = 'a'.repeat(40)
const signingCertificate = 'fixture certificate bytes'
const signingDigest = createHash('sha256').update(signingCertificate).digest('hex')
const productionDigest = 'fcd9af06d1e48061346f73a6009f6ef8f127c46a667e0e8f80414e38236b5196'
const fixtures: string[] = []

afterEach(() => {
  for (const path of fixtures.splice(0)) rmSync(path, { recursive: true, force: true })
})

function write(path: string, contents: string, mode = 0o644) {
  mkdirSync(dirname(path), { recursive: true })
  writeFileSync(path, contents, { mode })
}

function fixture(buildTools = ['36.0.0']) {
  const root = mkdtempSync(join(tmpdir(), 'lemma-build-script-'))
  fixtures.push(root)
  const bin = join(root, 'bin')
  const archive = join(root, 'archive')
  const sdk = join(root, 'Android SDK')
  const jdk = join(root, 'JDK')
  const output = join(root, 'out', 'lemma test.apk')
  const trace = join(root, 'trace')
  const keystore = 'fixture signing key'
  const signing = {
    ANDROID_KEYSTORE_FILE: keystore,
    ANDROID_KEYSTORE_PASSWORD: 'fixture-store-password',
    ANDROID_KEY_ALIAS: 'fixture-alias',
    ANDROID_KEY_PASSWORD: 'fixture-key-password',
  }

  function command(path: string, body: string) {
    write(path, `#!/usr/bin/env bash\nset -euo pipefail\n${body}\n`, 0o755)
  }

  // Run the real shell entrypoint with local stand-ins for Git, npm, Gradle and the signing tools.
  const withoutSigning = '[[ ! -v ANDROID_KEYSTORE_FILE && ! -v ANDROID_KEYSTORE_PASSWORD && ! -v ANDROID_KEY_ALIAS && ! -v ANDROID_KEY_PASSWORD ]]'
  command(join(bin, 'git'), `
${withoutSigning}
echo "git $3" >> "$FIXTURE_TRACE"
case "$3" in
  init|checkout|rm) ;;
  fetch) printf '%s\\n' "\${@: -1}" > "$2/pinned-web-source" ;;
  rev-parse)
    case "$4" in
      --show-toplevel) printf '%s\\n' "$FIXTURE_REPO" ;;
      HEAD) echo "$FIXTURE_REVISION" ;;
      FETCH_HEAD) cat "$2/pinned-web-source" ;;
      *:android/app/firebase.properties) echo '40fa0092da0e3107953b8b7531ad1755fcc8d545' ;;
      *) exit 2 ;;
    esac ;;
  archive)
    [[ " $* " == *' app/browser '* && " $* " == *' tests '* && " $* " == *' scripts/build-community-android.sh '* ]]
    [[ " $* " == *' health usage mail bridge '* ]]
    tar -cf - -C "$FIXTURE_ARCHIVE" android app/browser health usage mail ;;
  cat-file) echo 'applicationId=community-fixture' ;;
  *) exit 2 ;;
esac`)

  command(join(bin, 'npm'), `
${withoutSigning}
echo "npm $*" >> "$FIXTURE_TRACE"
if [[ $1 == ci ]]; then
  mkdir -p node_modules/.bin
  cp "$FIXTURE_VITEST" node_modules/.bin/vitest
fi`)
  command(join(bin, 'vitest'), `${withoutSigning}\necho "vitest $*" >> "$FIXTURE_TRACE"`)

  command(join(archive, 'app', 'browser', 'prepare-kit.sh'), `
${withoutSigning}
[[ $# == 2 && $1 == */android/.gradle/browser-kit && $2 == --online ]]
[[ -f "$(dirname "$0")/kit.sha" && -f "$(dirname "$0")/kit-host.patch" ]]
echo prepare-browser-kit >> "$FIXTURE_TRACE"`)
  write(join(archive, 'app', 'browser', 'kit.sha'), 'fixture revision')
  write(join(archive, 'app', 'browser', 'kit-host.patch'), 'fixture patch')
  command(join(archive, 'app', 'browser', 'test', 'check.sh'), `
${withoutSigning}
[[ $# == 3 && $1 == --apk && -f $2 && ! -e $FIXTURE_OUTPUT ]]
case "$(cat "$2")" in
  CanaryRelease) [[ $3 == --expect-enabled ]] ;;
  CommunityDebug|CommunityRelease) [[ $3 == --expect-disabled ]] ;;
  *) exit 2 ;;
esac
echo "check-browser-apk $3" >> "$FIXTURE_TRACE"`)

  command(join(jdk, 'bin', 'keytool'), `
echo keytool >> "$FIXTURE_TRACE"
[[ $# == 7 && $1 == -exportcert && $2 == -keystore && $3 == "$FIXTURE_KEYSTORE" ]]
[[ $4 == -storepass:env && $5 == ANDROID_KEYSTORE_PASSWORD && $6 == -alias && $7 == fixture-alias ]]
[[ $ANDROID_KEYSTORE_PASSWORD == fixture-store-password && ! -v ANDROID_KEY_PASSWORD ]]
[[ \${FIXTURE_FAILURE:-} != keytool ]]
printf '%s' "$FIXTURE_CERTIFICATE"`)

  command(join(archive, 'android', 'gradlew'), `
echo "gradlew $GITHUB_RUN_NUMBER $*" >> "$FIXTURE_TRACE"
case "\${@: -1}" in
  :app:assembleCanaryRelease)
    [[ ! -e app/firebase.properties && $ANDROID_KEYSTORE_FILE == "$FIXTURE_KEYSTORE" ]]
    [[ $ANDROID_KEYSTORE_PASSWORD == fixture-store-password && $ANDROID_KEY_ALIAS == fixture-alias && $ANDROID_KEY_PASSWORD == fixture-key-password ]]
    variant=CanaryRelease
    report=canaryRelease
    apk=canary/release/app-canary-release.apk ;;
  :app:assembleCommunityDebug)
    ${withoutSigning}
    [[ $(< app/firebase.properties) == applicationId=community-fixture ]]
    variant=CommunityDebug
    report=communityDebug
    apk=community/debug/app-community-debug.apk ;;
  :app:assembleCommunityRelease)
    [[ $(< app/firebase.properties) == applicationId=community-fixture && $ANDROID_KEYSTORE_FILE == "$FIXTURE_KEYSTORE" ]]
    [[ $ANDROID_KEYSTORE_PASSWORD == fixture-store-password && $ANDROID_KEY_ALIAS == fixture-alias && $ANDROID_KEY_PASSWORD == fixture-key-password ]]
    variant=CommunityRelease
    report=communityRelease
    apk=community/release/app-community-release.apk ;;
  *) exit 2 ;;
esac
if [[ \${FIXTURE_FAILURE:-} == gradle ]]; then
  echo 'fixture Gradle signing failure' >&2
  exit 1
fi
apk=app/build/outputs/apk/$apk
mkdir -p "$(dirname "$apk")" "app/build/test-results/test\${variant}UnitTest" app/build/reports
printf '%s\\n' "$variant" > "$apk"
touch "app/build/test-results/test\${variant}UnitTest/TEST-Fixture.xml" "app/build/reports/lint-results-$report.html"
mkdir -p app/build/test-results/testCanaryReleaseUnitTest
touch app/build/test-results/testCanaryReleaseUnitTest/TEST-Canary.xml app/build/reports/lint-results-canaryRelease.html
for module in health usage mail; do
  mkdir -p "../$module/build/test-results/testDebugUnitTest" "../$module/build/reports"
  touch "../$module/build/test-results/testDebugUnitTest/TEST-Fixture.xml" "../$module/build/reports/lint-results-debug.html"
done`)

  for (const version of buildTools) command(join(sdk, 'build-tools', version, 'apksigner'), `
echo "apksigner $1 $2 (${version})" >> "$FIXTURE_TRACE"
[[ $# == 3 && $1 == verify && $2 == --print-certs && -f $3 && ! -e $FIXTURE_OUTPUT ]]
[[ \${FIXTURE_FAILURE:-} != apksigner ]]
signer=\${FIXTURE_SIGNER:-Signer #1}
printf '%s certificate DN: %s\\n' "$signer" "\${FIXTURE_SIGNER_DN:-CN=Canary Fixture}"
printf '%s certificate SHA-256 digest: %s\\n' "$signer" "$FIXTURE_SIGNER_DIGEST"
if [[ -n \${FIXTURE_SECOND_SIGNER:-} ]]; then printf '%s\\n' "$FIXTURE_SECOND_SIGNER"; fi`)

  write(join(archive, 'android', 'artifacts.lock'), '{"release":null}')
  write(join(archive, 'android', 'buildSrc', 'lemma-artifacts.mjs'), 'export const readLock = JSON.parse\n')
  mkdirSync(join(archive, 'android', 'app'))
  for (const module of ['health', 'usage', 'mail']) mkdirSync(join(archive, module))
  write(join(archive, 'mail', 'check-i9.mjs'),
    `import {appendFileSync} from 'node:fs'; appendFileSync(process.env.FIXTURE_TRACE, 'i9\\n');`)
  write(join(root, keystore), 'fixture file, not an actual keystore')
  write(trace, '')

  function run(args: string[], overrides: NodeJS.ProcessEnv = {}, signer: Partial<typeof signing> = signing) {
    const env = { ...process.env }
    for (const name of Object.keys(signing)) delete env[name]
    return spawnSync('bash', [script, ...args], {
      cwd: root,
      encoding: 'utf8',
      env: {
        ...env, ...signer,
        PATH: `${bin}:${process.env.PATH}`,
        TMPDIR: root,
        JAVA_HOME: jdk,
        ANDROID_HOME: sdk,
        GITHUB_RUN_NUMBER: '73',
        FIXTURE_REPO: resolve('.'),
        FIXTURE_ARCHIVE: archive,
        FIXTURE_TRACE: trace,
        FIXTURE_OUTPUT: output,
        FIXTURE_VITEST: join(bin, 'vitest'),
        FIXTURE_REVISION: androidRevision,
        FIXTURE_KEYSTORE: join(root, keystore),
        FIXTURE_CERTIFICATE: signingCertificate,
        FIXTURE_SIGNER_DIGEST: signingDigest,
        ...overrides,
      },
    })
  }

  function runPinnedRelease(flags: string[], overrides: NodeJS.ProcessEnv = {}) {
    // Stand in for the production certificate hash to reach APK verification without the production key.
    command(join(bin, 'sha256sum'), `
if [[ $# == 0 ]]; then
  [[ $(cat) == "$FIXTURE_CERTIFICATE" ]]
  printf '%s  -\\n' '${productionDigest}'
else
  exec /usr/bin/sha256sum "$@"
fi`)
    return run([output, '--release', ...flags], { FIXTURE_SIGNER_DIGEST: productionDigest, ...overrides })
  }

  return {
    root, output, run, runPinnedRelease, signing,
    trace: () => readFileSync(trace, 'utf8'),
    outputExists: () => [output, `${output}.sources.json`, `${output}.reports`].some(existsSync),
  }
}

it('fails before staging when any canary signing variable is unset or empty', () => {
  const f = fixture()
  for (const name of Object.keys(f.signing) as (keyof typeof f.signing)[]) {
    const unset: Partial<typeof f.signing> = { ...f.signing }
    delete unset[name]
    for (const signer of [unset, { ...f.signing, [name]: '' }]) {
      const result = f.run([f.output, '--canary', '--checks'], {}, signer)
      expect(result.status).toBe(2)
      expect(result.stderr).toContain(`Canary signing requires ${name}`)
    }
  }
  expect(f.trace()).toBe('')
  expect(f.outputExists()).toBe(false)
})

it('rejects missing output, unknown options and repeated flags before staging', () => {
  const f = fixture()
  for (const args of [[], ['--canary'], [f.output, '--unknown'], [f.output, '--checks', '--checks']]) {
    const result = f.run(args)
    expect(result.status).toBe(2)
    expect(result.stderr).toContain('Usage:')
  }
  expect(f.trace()).toBe('')
})

it.each([['--canary', '--checks'], ['--checks', '--canary']])(
  'builds and verifies canary release with %s %s', (...flags) => {
    const f = fixture()
    const result = f.run([f.output, ...flags])
    expect(result.status, result.stderr).toBe(0)
    expect(result.stdout).toContain(`Signer #1 certificate SHA-256 digest: ${signingDigest}`)
    expect(f.trace()).toMatch(/prepare-browser-kit\nnpm ci\n/)
    expect(f.trace()).toContain('vitest run tests/unit/android --exclude tests/unit/android/android-shell.test.ts')
    expect(f.trace()).toContain('gradlew 73 --no-daemon :app:testCanaryReleaseUnitTest :app:lintCanaryRelease :app:checkDistributionManifests ' +
      ':health:testDebugUnitTest :health:lintDebug :usage:testDebugUnitTest :usage:lintDebug :mail:testDebugUnitTest :mail:lintDebug :app:assembleCanaryRelease')
    expect(f.trace()).toContain('i9\n')
    expect(f.trace()).toContain('apksigner verify --print-certs')
    expect(f.trace()).toContain('check-browser-apk --expect-enabled')
    expect(readFileSync(f.output, 'utf8').trim()).toBe('CanaryRelease')
    expect(JSON.parse(readFileSync(`${f.output}.sources.json`, 'utf8')).android).toBe(androidRevision)
    expect(existsSync(`${f.output}.reports/junit/TEST-Fixture.xml`)).toBe(true)
    expect(existsSync(`${f.output}.reports/lint-results-canaryRelease.html`)).toBe(true)
  },
)

it('rejects missing and invalid canary run numbers before staging', () => {
  const f = fixture()
  for (const runNumber of [undefined, '', '0', '000', '-1', '+1', '1.5', 'nightly', ' 73']) {
    const result = f.run([f.output, '--canary', '--checks'], { GITHUB_RUN_NUMBER: runNumber })
    expect(result.status).toBe(2)
    expect(result.stderr).toContain('GITHUB_RUN_NUMBER must be a positive integer')
  }
  expect(f.trace()).toBe('')
  expect(f.outputExists()).toBe(false)
})

it('builds canary without checks and keeps the caller run number', () => {
  const f = fixture(['9.0.0', '35.0.0'])
  const result = f.run([f.output, '--canary'], { GITHUB_RUN_NUMBER: '00073' })
  expect(result.status, result.stderr).toBe(0)
  expect(f.trace()).toContain('gradlew 00073 --no-daemon :app:assembleCanaryRelease\n')
  expect(f.trace()).toContain('apksigner verify --print-certs (35.0.0)')
  expect(f.trace()).not.toMatch(/vitest|check-browser-apk/)
  expect(existsSync(f.output)).toBe(true)
  expect(existsSync(`${f.output}.reports`)).toBe(false)
})

// Build-tools 37 names the signer by scheme. The first canary run failed on it with build-tools 37.0.0 on the runner.
it.each([
  ['build-tools 36', 'Signer #1', signingDigest],
  ['build-tools 37', 'V3.0 Signer:', signingDigest],
  ['build-tools 37 with signers numbered', 'V2 Signer #1:', signingDigest],
  ['an upper-case digest', 'V3.0 Signer:', signingDigest.toUpperCase()],
])('reads the signing certificate from apksigner output of %s', (_, signer, digest) => {
  const f = fixture(['36.0.0', '37.0.0'])
  const result = f.run([f.output, '--canary'], { FIXTURE_SIGNER: signer, FIXTURE_SIGNER_DIGEST: digest })
  expect(result.status, result.stderr).toBe(0)
  expect(f.trace()).toContain('apksigner verify --print-certs (37.0.0)')
  expect(result.stdout).toContain(`Signer #1 certificate SHA-256 digest: ${signingDigest}`)
  expect(readFileSync(f.output, 'utf8').trim()).toBe('CanaryRelease')
})

it.each([
  ['a missing signing certificate', { FIXTURE_FAILURE: 'keytool' }, /Could not read the requested canary signing certificate/],
  ['a Gradle signing failure', { FIXTURE_FAILURE: 'gradle' }, /fixture Gradle signing failure/],
  ['an APK apksigner cannot verify', { FIXTURE_FAILURE: 'apksigner' }, /signature verification failed/],
  ['a different signer', { FIXTURE_SIGNER_DIGEST: 'b'.repeat(64) }, /does not match the requested signing key/],
  ['an Android debug signer', { FIXTURE_SIGNER_DN: 'O=Android, CN=Android Debug, C=US' }, /signed with an Android debug certificate/],
  ['a build-tools 37 debug signer', { FIXTURE_SIGNER: 'V3.0 Signer:', FIXTURE_SIGNER_DN: 'C=US, O=Android, CN=Android Debug' }, /signed with an Android debug certificate/],
  ['a build-tools 37 different signer', { FIXTURE_SIGNER: 'V3.0 Signer:', FIXTURE_SIGNER_DIGEST: 'b'.repeat(64) }, /does not match the requested signing key/],
  ['a second signer with another certificate', {
    FIXTURE_SIGNER: 'V2 Signer #1:', FIXTURE_SECOND_SIGNER: `V2 Signer #2: certificate SHA-256 digest: ${'c'.repeat(64)}`,
  }, /does not match the requested signing key/],
  ['apksigner output without a certificate digest', { FIXTURE_SIGNER_DIGEST: '' }, /does not match the requested signing key/],
] as const)('publishes nothing for %s', (_, overrides, diagnostic) => {
  const f = fixture()
  const result = f.run([f.output, '--canary'], overrides)
  expect(result.status).toBe(1)
  expect(result.stderr).toMatch(diagnostic)
  expect(f.outputExists()).toBe(false)
})

it('keeps the community debug command, run number and reports without signing', () => {
  const f = fixture()
  const result = f.run([f.output, '--checks'])
  expect(result.status, result.stderr).toBe(0)
  expect(f.trace()).toMatch(/prepare-browser-kit\n(?:git [^\n]+\n)*npm ci\n/)
  expect(f.trace()).toContain('gradlew 0 --no-daemon :app:testCommunityDebugUnitTest :app:lintCommunityDebug :app:checkDistributionManifests ' +
    ':app:testCanaryReleaseUnitTest :app:lintCanaryRelease :health:testDebugUnitTest :health:lintDebug ' +
    ':usage:testDebugUnitTest :usage:lintDebug :mail:testDebugUnitTest :mail:lintDebug ' +
    ':app:assembleCommunityRelease :app:assembleCommunityDebug')
  expect(f.trace()).toContain('check-browser-apk --expect-disabled')
  expect(f.trace()).not.toMatch(/keytool|apksigner/)
  expect(readFileSync(f.output, 'utf8').trim()).toBe('CommunityDebug')
  expect(existsSync(`${f.output}.reports/lint-results-communityDebug.html`)).toBe(true)
  expect(existsSync(`${f.output}.reports/canary/junit/TEST-Canary.xml`)).toBe(true)
  for (const module of ['health', 'usage', 'mail']) {
    expect(existsSync(`${f.output}.reports/${module}/junit/TEST-Fixture.xml`)).toBe(true)
    expect(existsSync(`${f.output}.reports/${module}/lint-results-debug.html`)).toBe(true)
  }
})

it('rejects conflicting or repeated release options before staging', () => {
  const f = fixture()
  for (const flags of [['--release', '--canary'], ['--canary', '--release'], ['--release', '--release']]) {
    const result = f.run([f.output, ...flags])
    expect(result.status).toBe(2)
    expect(result.stderr).toContain('Usage:')
  }
  expect(f.trace()).toBe('')
  expect(f.outputExists()).toBe(false)
})

it('requires all community release signing variables before staging', () => {
  const f = fixture()
  for (const name of Object.keys(f.signing) as (keyof typeof f.signing)[]) {
    const unset: Partial<typeof f.signing> = { ...f.signing }
    delete unset[name]
    for (const signer of [unset, { ...f.signing, [name]: '' }]) {
      const result = f.run([f.output, '--release'], {}, signer)
      expect(result.status).toBe(2)
      expect(result.stderr).toContain(`Community release signing requires ${name}`)
    }
  }
  expect(f.trace()).toBe('')
  expect(f.outputExists()).toBe(false)
})

it('rejects missing and non-positive community release run numbers before staging', () => {
  const f = fixture()
  for (const runNumber of [undefined, '', '0', '000', '-1', '1.5']) {
    const result = f.run([f.output, '--release'], { GITHUB_RUN_NUMBER: runNumber })
    expect(result.status).toBe(2)
    expect(result.stderr).toContain('GITHUB_RUN_NUMBER must be a positive integer')
  }
  expect(f.trace()).toBe('')
  expect(f.outputExists()).toBe(false)
})

it('rejects a generated CN=Lemma keystore at the production certificate pin', () => {
  const f = fixture()
  const keystore = join(f.root, 'throwaway.p12')
  const keytool = process.env.JAVA_HOME ? join(process.env.JAVA_HOME, 'bin', 'keytool') : 'keytool'
  const generated = spawnSync(keytool, [
    '-genkeypair', '-storetype', 'PKCS12', '-keystore', keystore, '-alias', 'throwaway',
    '-keyalg', 'RSA', '-dname', 'CN=Lemma', '-storepass', 'fixture-password', '-validity', '1',
  ], { encoding: 'utf8' })
  expect(generated.status, generated.stderr).toBe(0)
  const result = f.run([f.output, '--release'], { JAVA_HOME: process.env.JAVA_HOME }, {
    ANDROID_KEYSTORE_FILE: keystore,
    ANDROID_KEYSTORE_PASSWORD: 'fixture-password',
    ANDROID_KEY_ALIAS: 'throwaway',
    ANDROID_KEY_PASSWORD: 'fixture-password',
  })
  expect(result.status).toBe(1)
  expect(result.stderr).toContain('Community release signing certificate does not match the pinned production certificate')
  expect(f.trace()).toBe('')
  expect(f.outputExists()).toBe(false)
})

it.each(['Signer #1', 'V3.0 Signer:'])('builds community release with a single pinned APK signer (%s)', (signer) => {
  const f = fixture()
  const result = f.runPinnedRelease(['--checks'], { FIXTURE_SIGNER: signer })
  expect(result.status, result.stderr).toBe(0)
  expect(f.trace()).toMatch(/^keytool\ngit /)
  expect(f.trace()).toMatch(/gradlew 73 .* :app:assembleCommunityRelease\n/)
  expect(f.trace()).toContain('apksigner verify --print-certs')
  expect(f.trace()).toContain('check-browser-apk --expect-disabled')
  expect(result.stdout).toContain(`Signer #1 certificate SHA-256 digest: ${productionDigest}`)
  expect(readFileSync(f.output, 'utf8').trim()).toBe('CommunityRelease')
})

it.each([
  ['a different certificate', { FIXTURE_SIGNER_DIGEST: signingDigest }],
  ['no certificate digest', { FIXTURE_SIGNER_DIGEST: '' }],
  ['a second signer with the same certificate', { FIXTURE_SECOND_SIGNER: `Signer #2 certificate SHA-256 digest: ${productionDigest}` }],
  ['a second signer with a different certificate', { FIXTURE_SECOND_SIGNER: `Signer #2 certificate SHA-256 digest: ${signingDigest}` }],
])('publishes no community release APK with %s', (_, overrides) => {
  const f = fixture()
  const result = f.runPinnedRelease([], overrides)
  expect(result.status).toBe(1)
  expect(result.stderr).toContain('Community release APK must have exactly one signer with the pinned production certificate')
  expect(f.trace()).toContain('apksigner verify --print-certs')
  expect(f.outputExists()).toBe(false)
})
