# Android feature canary

This private testing build packages the real Lemma Core application at
`5bde5337f1ca630fde9111eda5820cddeceee9cd`. Its Android base is
`9068b54f82451843c454a6e5bdba966010bd7511`. Use only synthetic data.

The Android launcher opens the bundled app at `https://localhost/lemma/?demo=1`
inside the separate `io.github.mymayankyadav.lemma.canary` package. The build
forces Core's existing demo adapter and omits environment files and settings
for hosted services. The package declares no Internet, notification, SMS,
camera or storage permission. The host registers no Lemma-specific native plugins,
external entry points or backups.

## Build and verify

Use Java 21, Node.js 22 with npm, Python 3.10+, git, and Android SDK platform 36,
Build Tools 36.0.0, platform-tools and the Android SDK command-line tools.
Set `ANDROID_HOME` and `JAVA_HOME`. Use committed checkouts for both repositories.

```sh
git -C ../lemma-core checkout --detach 5bde5337f1ca630fde9111eda5820cddeceee9cd
bash feature-beta/build.sh ../lemma-core /tmp/lemma-feature-canary
(cd /tmp/lemma-feature-canary && sha256sum -c SHA256SUMS)
```

The script checks the Core pin, builds from the two committed trees, runs TypeScript,
the Core Android web build and strict Gradle lint and assembly. It checks the
signed APK's package, launcher, permissions, entry modules and security settings.
`sources.json` records the full commits and `signer.txt` identifies the local debug
certificate. Local debug signatures and therefore APK digests can differ by builder.
Use an empty emulator for local installation. Upgrading the previously distributed
canary requires the same signing certificate.

Run the actual launcher on a disposable API 36 emulator with no account or private data.
The test enables airplane mode and clears the canary package on that emulator.
Keep the generated `Lemma-Feature-Canary-Test.apk` beside the app APK. Its
instrumentation runs the synthetic Back recovery cases on the installed app.

```sh
python3 feature-beta/tests/device-smoke.py /tmp/lemma-feature-canary/Lemma-Feature-Canary.apk emulator-5554
```

The companion test extracts and opens the APK's compiled bundle over loopback Chromium
with the pinned Core checkout's Playwright. It runs richer application flows in a fresh
browser profile with synthetic input and blocks external traffic. Pass an installed
Chromium path as the final argument or omit it to use Playwright's bundled Chromium.

```sh
(cd ../lemma-core && npm ci)
node feature-beta/tests/web-entry.mjs /tmp/lemma-feature-canary/Lemma-Feature-Canary.apk ../lemma-core /usr/bin/chromium
```

See [feature evidence](../docs/current/feature-beta.md) for coverage and pending gates.
