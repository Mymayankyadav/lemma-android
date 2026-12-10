## A26 browser menu and captures

### B30 personal menu actions

Make a card copies the selected quote, page title, and source address to a sensitive
clipboard item. It opens the existing Capture shortcut and prompts the owner to choose
Card and paste. Kit checks the tab profile at dispatch. Closing an attachment clears
each menu callback only while the attachment still owns it.

Open in mini browser uses A24 Dock. Preview uses A24 Float. The link menu opens the
long-pressed target, and the page menu opens the current page. Both use
`MiniBrowserLayer.peek`, the existing tutor-link entry to `MiniBrowserKitAdapter`
and the Personal tab registry.

A24's existing full-to-mini return accepts an already-open tab ID and restores its
previous mode. For a menu link, BrowserActivity closes the feature attachment and
releases the selected Personal view before launching MainActivity. A refused start
restores the full view and its features. A successful start finishes BrowserActivity.
The address stays in process behind a single-use Binder. MainActivity accepts the
local menu ticket, waits for resume and successful A24 readiness, and rechecks
Personal display permission. A pause, replacement intent, or guarded transfer
retires the ticket. A24 retains its workspace lock, PiP, and surface protection.

### Capture contract for Control

The app packages Core `a595d236607c389b98634f1de0112c2048c1679c` from
`android/artifacts.lock` (`web-2026.12.07.2`). Native `ShareIntake.capture` and
`LemmaNativePlugin.shareTake` deliver ordinary Android text shares to
`src/platform/share.ts`. Core clips the combined subject and body at 500 characters
and can route prices or product links to Money. In `src/platform/start.ts` the Capture
shortcut opens the generic sheet. The card editor at `/cards?new=1` takes no initial
front, back, or source fields. A23's Ask route opens a Companion draft.

Save to notes returns false because the native contract has no note-write operation
or confirmation that a note was saved. Automatic card prefill and direct note saving
need typed Core inputs for the quote, title, and address, with a saved result for notes.

### Verification

- 122 existing Node bridge and browser-entry tests passed with `node --test bridge/web/port.test.mjs tests/android/a7-browser-bridge.test.mjs`.
- Nine existing source-manifest tests passed with `python -B -m unittest discover -s app/browser/test -p manifest_test.py`.
- JDK 21 parsed all four changed Java sources in Java 17 language mode. `git diff --check` passed.
- The separate embedded web compatibility test could not start in this checkout because `jsdom` is absent. Android builds, Gradle unit tests, JVM compilation of the Kotlin code, and device runs await Control's Android environment.

`A26MenuMiniTicketTest` checks one-use delivery and revocation before delivery.
`A26MenuHooksInstrumentation`, called by the browser-host runner, exercises actual
Kit row dispatch, the card clip, both mini modes, Private exclusions, and ownership-safe
close. Run the browser-host device checks with `:browser-host:connectedCanaryDebugAndroidTest`.

The existing Canary app playback runner also executes `A26MenuMiniDevice`. The fixture
long-presses a loopback link, selects Preview with a cold MainActivity, then selects
Open in mini browser with a warm MainActivity. It checks the full browser finishes and
the selected Personal tab has the expected destination, title, and mode. Use the
existing `-PlemmaCanaryDeviceFixtures=true` Canary debug and test APKs on a PiP-capable
device, then run `adb shell am instrument -w io.github.mymayankyadav.lemma.canary.test/io.github.mymayankyadav.lemma.MiniPlaybackInstrumentation`.
