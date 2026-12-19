## browser-device: the browser host's device tests on an emulator

`.github/workflows/browser-device.yml` (started by hand: sha, devices, modes) builds the app on the same stage as `scripts/build-community-android.sh` (the locked web source with the commit's Android files and the pinned Kit), and runs `:browser-host:connectedCanaryDebugAndroidTest` on an Android 35 emulator, on the phone (Pixel 7) and on the tablet (2360×1640), by day and by night. That runs `BrowserEntryInstrumentation` and every task fixture it calls (A32, A35's mini browser, A37's profiles).

Until now no workflow ran these tests: phone-walk builds the Canary APK and walks screens, and pr-gate runs JVM unit tests. This run is evidence for a task's device Done lines; it never blocks a merge. The emulator boots while the app builds. Each pre-test `adb shell` command is retried up to five times, because the shell service can refuse a command right after boot. The JUnit results, the test report, logcat and the emulator log are kept for 7 days.

**Registered runners** (15 Dec 2026). A task can register its own instrumentation entry and verifier in `walk/device-runners.json`, as `[{"id", "tasks", "component", "verifier"}]`. After the suite (input `suite`, default on), each job installs the browser-host test APK. For each runner selected by the `runners` input (`all`, `none` or ids), it runs `adb shell am instrument -w -r <component>` into `build/runners/<id>/instrument.txt`. Then it runs `node <verifier> build/runners/<id>` with `ANDROID_SERIAL`, `INSTRUMENT_OUTPUT` and `DEVICE_MODE` set. A runner passes only when the instrumentation ends OK (`INSTRUMENTATION_CODE: -1`, no failure) and the verifier exits 0. `build/runners/**` is kept as the artifact.

## One Gradle invocation (15 Dec 2026)

With `suite` on, browser-device no longer assembles the test APK in a separate Gradle run: `connectedCanaryDebugAndroidTest` builds it. The first build regenerates the Kit's Room schema outputs, so a second invocation failed prepare-kit's source check (QUESTION7742723657). With `suite` off, the build step still assembles the APK for the registered runners.

## Focus journey input (15 Dec 2026)

browser-device takes `journey` (none or siteaccess). With `siteaccess`, the suite run adds `--init-script app/browser/siteaccess/test/device-fixture.init.gradle`, the existing script that swaps in SiteAccessApprovalInstrumentation and its test manifest. Everything else in the run stays the same (lemma-control #1433, QUESTION7742860420).
