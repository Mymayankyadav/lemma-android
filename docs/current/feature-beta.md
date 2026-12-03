# Android feature canary evidence

Request `exam-feature-beta-android-integration`. Android base
`9068b54f82451843c454a6e5bdba966010bd7511`. Core sources
`5bde5337f1ca630fde9111eda5820cddeceee9cd`. The [build recipe](../../feature-beta/README.md)
records both source pins alongside each built artifact.

## Entry points

Android's sole launcher opens the pinned Core bundle in the local Capacitor host.
The bundle mounts Core's ordinary shell and selects the existing synthetic demo
adapter before opening its navigation. Study paths, Calendar and Pad use the
same screens as Core. Money and the Quick Capture menu are off by default and
are available after turning on Core's existing Settings toggle.

## Local checks

- Core typecheck and Android web bundle, then strict Gradle lint and debug
  assembly. The packaged APK passed signature, entry, permission, and launcher
  checks. AndroidX's package-scoped receiver permission was the only declaration.
- A clean Chromium profile opened the compiled assets extracted from the APK.
  It opened Today, a seeded study path, Calendar and Tasks. A Pad draft survived
  reload and stayed scoped to its checkpoint. Money required the Settings opt-in
  and kept a synthetic ledger entry after reload. Quick Capture kept a synthetic
  text entry after reload. A live-mode query did not change the demo adapter,
  and the run observed no external requests.
- The historical Canary's local navigation regression passed 9 of 9 tests.

## Boundaries and remaining gates

- The demo uses local or tab-scoped storage according to each existing Core adapter.
  Quick Capture retains text within the WebView session. Its demo adapter keeps
  file metadata only. Live accounts, sync, remote tutors, signed-in Money
  handoffs, camera and native share are outside this build.
- Life remains default-off. The feature canary has no notification listener,
  Life data sink, browser kit, browser-agent controls, device authorization or upload transport.
- The existing hosted jobs build either the historical static Canary or the
  community APK. A hosted test for this candidate needs an owner-approved private
  build-and-test workflow for the pinned source and emulator recipe, with restricted
  artifact access and no release publishing.
- Independent review of the candidate and the owner-authorized physical phone
  and distribution gates remain separate.
