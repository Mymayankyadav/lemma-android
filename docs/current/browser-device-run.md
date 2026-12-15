## browser-device: the browser host's device tests on an emulator

`.github/workflows/browser-device.yml` (started by hand: sha, devices, modes) builds the app and runs `:browser-host:connectedCanaryDebugAndroidTest` on an Android 35 emulator, on the phone (Pixel 7) and on the tablet (2360×1640), by day and by night. That runs `BrowserEntryInstrumentation` and every task fixture it calls (A32, A35's mini browser, A37's profiles).

Until now no workflow ran these tests: phone-walk builds the Canary APK and walks screens, and pr-gate runs JVM unit tests. This run is evidence for a task's device Done lines; it never blocks a merge. The emulator boots while the app builds. Each pre-test `adb shell` command is retried up to five times, because the shell service can refuse a command right after boot. The JUnit results, the test report, logcat and the emulator log are kept for 7 days.
