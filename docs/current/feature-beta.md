# Android feature canary evidence

Request `exam-feature-beta-android-integration`. Android base
`9068b54f82451843c454a6e5bdba966010bd7511`. Core sources
`5bde5337f1ca630fde9111eda5820cddeceee9cd`. The [build recipe](../../feature-beta/README.md)
records both source pins alongside each built artifact.

## Offline native appearance build

The same build entry point has an explicit appearance variant for disposable
Android API 30+ testing. It keeps the offline baseline as the default.
Open Settings, choose Appearance, then open the native appearance preview.
The preview uses the current Core mode and family from the screen's local
preferences. Auto follows Android's live Day/Night setting. The native contrast
toggle affects only the current preview.

At split width, bare Settings shows the first pane. Its **Open Appearance**
link navigates to the canonical Appearance route before offering the native
preview. The installed split-width test checks the link and bare-route denial.
It also checks trusted Android touchscreen input on Warm Graphite and Auto,
the resulting saved choices and their corresponding native palettes.

```sh
bash feature-beta/build.sh ../lemma-core /tmp/lemma-appearance \
  --appearance ../lemma-a15 /path/to/gradle-8.13/bin/gradle
bash feature-beta/appearance/device-check.sh /tmp/lemma-appearance emulator-5554 "$ANDROID_HOME/platform-tools/adb"
```

The build archives A15 `3cdfd5b9da92d9853deea37f5ff40b05b7245240` and compiles
the preview adapter with the same A15 toolchain. The exact Browser B2/B5
verification metadata at `09a2c5ae455b83daf88f73f25a5c868e75327e9b` supplies
the 27 existing annotation extraction entries needed to assemble an AAR.
It also supplies the existing AndroidX artifact entries selected by the
combined host runtime and its companion test classpath.
Its source SHA-256 is
`f5d385d67e9d8a3f352dc75d731002b1cf22ce8454bc90f9abc2ec4f0aa2211a`.
The host verifies the qualified runtime with its existing strict Gradle mode,
records the resolved graph, and records the staged AAR and both APK hashes.
[Qualified Browser pins](https://github.com/Mymayankyadav/lemma-browser/blob/09a2c5ae455b83daf88f73f25a5c868e75327e9b/gradle/verification-metadata.xml)

The separate `io.github.mymayankyadav.lemma.canary.preflight` package keeps
the same bundled HTTPS origin and no Internet permission. Its narrow WebView
channel accepts only a bounded versioned appearance selection from the current
owned main document while the Appearance route is active. Unsupported
transport, invalid input and retired generations leave the native preview
closed. The package verifier checks the single launcher, exact permission
allowlist, offline assets and font licenses. The existing pinned Compose
dependency `androidx.graphics:graphics-path:1.0.1` contributes the only native
library, with arm64-v8a, armeabi-v7a, x86 and x86_64 entries.
Both workflow APKs retain the 70 MiB gate. The appearance build compresses DEX
files, which AGP otherwise stores uncompressed at its API 30 floor.
The installed checks use the
disposable API 36 x86_64 runner. Physical arm64 behavior and later production
or Browser appearance integration remain separate.

## Offline Pad Save As

In the appearance build, open **Settings → Data → Open saved notes**, then choose
a path and checkpoint. **Export Pad backup** opens Android Save As for
`lemma-pad.json`. **Export readable Pad** opens the same picker for
`lemma-pad.html`. Choose a folder on the device's primary internal shared
storage and confirm **Save**. The picker starts in Download. The app reports
success after the local write closes. Cancel and save errors keep the working
notes and ink available. If Android created a document before a failed write
or route change, the selected location can contain an empty or incomplete file.

The canary sends the pinned Core export bytes, capped at 1 MB. Native code
validates the portable JSON structure or the inert HTML template and SVG geometry.
It accepts a single operation from the foreground Pad checkpoint route in the
current bundled main document. The picker owns the destination and gives Android
a temporary grant for that document. The canary uses the system local-only
create picker and checks the platform primary-storage provider and its temporary
grant. It checks that the selected document is a new, empty regular file
before writing, so a picker replacement option cannot overwrite existing content.
Leaving the route or recreating the activity retires the pending request and
its receipt. Cancellation can win before the first write. Once the file write
starts, the writer records its result and sends it only to the still-current
Pad when the app regains focus.

The installed verification reuses the launcher/navigation, native Back, resize
and recovery cases on this same APK before the appearance and Pad checks. The
companion uses synthetic text and touchscreen ink, confirms both formats through
the real system picker, compares the local bytes with the pinned exporter and
round-trips the JSON through Core's strict importer. It checks inert markup,
picker closure and its single cancellation receipt, a controlled local write
failure, retirement on either side of the write boundary and a blocked frame.
The importer fixture is packaged in the companion APK only.

## Offline Pad restore

On the appearance build's Pad screen, choose **Import a Pad JSON backup**,
then select one JSON backup from primary device storage. The preview shows
the saved notes and ink without changing the working Pad or the saved draft.
**Keep current work** dismisses the preview. **Replace working Pad** loads it
into the current editor. **Save draft** explicitly saves it to the checkpoint
you already opened. The existing **Review previous draft** flow remains
available after saving a replacement.

The native Pad document channel uses Android's local-only system open picker
and a temporary read grant for the selected document. It accepts a single
regular JSON file up to 1 MB from the platform's primary storage provider.
It checks the bytes and UTF-8 before forwarding the selected JSON to the
owned Pad. Core's strict importer validates the v1 schema in the actual app.
The WebView's generic file chooser is disabled in this appearance build.
The page never specifies or receives the selected path or URI.

The installed companion exports a synthetic backup using the real Save As
control, selects it in Android's opener and verifies the working and saved
revisions separately. It tests cancellation, malformed and inaccessible
files, retired requests and the actual launcher after a process stop.
The test verifies both the previous saved draft and an independent checkpoint
after reopening.

## Installed offline workflows

The appearance companion runs five isolated scenarios after the existing
launcher, Back, rotation, appearance and Pad Save As checks. Each scenario
starts the same installed APK from its launcher with fresh app data. The
runner retains all five results before starting the required Pad restore and
cold-reopen checks. Android touch
targets the visible controls. Text is entered once through Android after
both Android and the intended WebView editor have focus.

- Study opens Review and Practice, refuses a blank rating, and records one
  explicit Good rating in the visible history.
- Calendar opens Week, Month and Day, chooses a planner period and cancels
  its preview. Tasks checks the scheduled draft's zone and estimate, cancels
  its editor, saves once, then undoes the grouped task and reloads.
- Inbox discards a real unsaved edit and acts on five seeded cards, leaving
  the separate plan pending.
- With Beta enabled through Settings, Money cancels one synthetic draft
  and posts one ₹120 expense to the local demo ledger. It checks the same
  row after reloading, then verifies the default Capture path after opt-out.
- With Beta enabled, text-only Quick Capture checks blank and dirty-cancel
  behavior, saves one waiting item, then reloads, removes and checks it.

The device runner reports each case independently and requires successful
instrumentation and its named marker for all five. Session checks use an
in-place WebView reload and the demo's existing stores. They cover synthetic
offline behavior within that tab session.

## Entry points

Android's sole launcher opens the pinned Core bundle in the local Capacitor host.
The bundle mounts Core's ordinary shell and selects the existing synthetic demo
adapter before opening its navigation. Study paths, Calendar and Pad use the
same screens as Core. Money and the Quick Capture menu are off by default and
are available after turning on Core's existing Settings toggle.

Android Back enters Core's layer and router logic through the local document.
Core can keep an unsaved editor open, go back in the app, or ask Android to
background the task from Today. The activity handles rotation and size changes
with the same WebView. The offline startup uses this Back handler with Core's
production native services disabled.
If Core cannot handle Back during startup or recovery, Android backgrounds the
task and preserves its current route. The companion instrumentation APK tests
an absent handler and a throwing handler without adding a hook to the app APK.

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
- The bundled app's Back handler kept an unsaved Capture draft through a
  viewport change, guarded an unsaved Pad, returned through app history, and
  requested backgrounding at Today. The device test separately exercises
  the Android Back button, activity identity, rotation and screen resizing.
  It also keeps an unsaved Pad value, discards after explicit confirmation,
  and exercises the recovery fallback on the installed app.
- The historical Canary's local navigation regression passed 9 of 9 tests.

## Boundaries and remaining gates

- The demo uses local or tab-scoped storage according to each existing Core adapter.
  Quick Capture retains text within the WebView session. Its demo adapter keeps
  file metadata only. Live accounts, sync, remote tutors, signed-in Money
  handoffs, camera and native share are outside this build.
- Life remains default-off. The feature canary has no notification listener,
  Life data sink, browser kit, browser-agent controls, device authorization or upload transport.
- The software-emulated API 36 guest installed the earlier candidate. Its
  system WebView trapped during initialization, including in a minimal
  offline WebView control. Android UI acceptance needs a working API 36 runner.
- The PR-scoped Feature Canary verification job builds the pinned public sources
  and tests the same debug APK in Chromium and on an API 36 emulator. It prints
  synthetic results and package provenance. Signed owner delivery has a separate
  approval and evidence requirement.
- Independent review of the candidate and the owner-authorized physical phone
  and distribution gates remain separate.
