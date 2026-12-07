#!/usr/bin/env bash
set -euo pipefail

# Compare the real installed Gradle packaging task with the exact B23 task.
# Neither task needs the Android SDK. Keep Gradle state in this disposable fixture.
: "${LEMMA_BROWSER_KIT_REPOSITORY:?Set this to a local lemma-browser checkout with B23 fetched}"
: "${GRADLE:?Set this to a Gradle 8.13 executable}"
test_dir=$(cd -- "$(dirname -- "$0")" && pwd)
fixture=$(mktemp -d "${TMPDIR:-/tmp}/a19-assets-XXXXXX")
trap 'rm -rf -- "$fixture"' EXIT
b23=c606fc32e1e06179b0af931c25c276c5b260335c
git -C "$LEMMA_BROWSER_KIT_REPOSITORY" archive "$b23" secure-fill guard-extension/pagemap | tar -xf - -C "$fixture"
mkdir "$fixture/browser-core" "$fixture/tmp"
cp "$test_dir/../secure-fill-kit.gradle" "$fixture/browser-core/installed.gradle"
python3 - "$fixture" <<'PY'
from pathlib import Path
import sys
root = Path(sys.argv[1])
upstream = (root / 'secure-fill/build.gradle').read_text().split('def core = project')[0]
(root / 'browser-core/upstream.gradle').write_text(upstream + '''
tasks.register('upstreamSecureFillAssets', SecureFillPageMapAssets) {
    pageMapAssets.set(new File(projectDir.parentFile, 'guard-extension/pagemap'))
    secureFillAssets.set(new File(projectDir.parentFile, 'secure-fill/web'))
    pageMapOverrides.set(new File(projectDir.parentFile, 'secure-fill/page-map-overrides.json'))
    outputDirectory.set(layout.buildDirectory.dir('expected'))
}
''')
(root / 'browser-core/settings.gradle').write_text("rootProject.name = 'a19-assets-fixture'\n")
PY
cat > "$fixture/browser-core/build.gradle" <<'GRADLE'
apply from: 'installed.gradle'
apply from: 'upstream.gradle'
tasks.register('verifyInstalledAssets') {
    dependsOn 'installedSecureFillAssets', 'upstreamSecureFillAssets'
    doLast {
        def actual = layout.buildDirectory.dir('generated/a19/assets').get().asFile
        def expected = layout.buildDirectory.dir('expected').get().asFile
        def relativeFiles = { dir -> fileTree(dir).files.collect { dir.toPath().relativize(it.toPath()).toString() }.sort() }
        if (relativeFiles(actual) != relativeFiles(expected)) throw new GradleException('Asset set differs from B23')
        relativeFiles(expected).each { name ->
            if (new File(actual, name).bytes != new File(expected, name).bytes) {
                throw new GradleException("Installed B23 asset differs: ${name}")
            }
        }
        println "Installed secure-fill assets match B23 byte for byte (${relativeFiles(expected).size()} files)"
    }
}
GRADLE
JAVA_OPTS="-Djava.io.tmpdir=$fixture/tmp" "$GRADLE" --offline --no-daemon --console=plain -g "$fixture/gradle-home" \
    "-Dorg.gradle.jvmargs=-Xmx128m -Djava.io.tmpdir=$fixture/tmp" -Dorg.gradle.vfs.watch=false \
    -p "$fixture/browser-core" verifyInstalledAssets
