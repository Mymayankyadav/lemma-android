## bug #74: the browser host's device tests compile again

`SiteAccessNavigationInstrumentation` read `GeckoKitSeat.run(work, steps)` as `List<StepResult>`. Since AB34 (#38) it returns the ACT receipt, `CommandGateway.Outcome`. So `:browser-host:compileCanaryDebugAndroidTestKotlin` failed, and no browser-host device test could run. Nothing compiled that source set until `browser-device.yml` (#71).

The check is the same as before, read from the receipt. An assistant's click on the owner-only link must come back as the single row `refused`/`denied` (the old `BLOCKED`) or `paused` (the old `PAUSED`), never `applied`.

## Passkey window focus

The old Java fixture also passed a Boolean supplier to a removed four-argument `DriveLifecycle` constructor. The current constructor takes a supplier of the active `PasskeyPrompt` and a foreground callback. The fixture now presents a Kit prompt for the bundled general-site test rule and waits for the real tap guard. The Kit's signer remains pending while a test dialog owns focus. The actual Site Access sheet receives the delayed fixture signature. Neither a Drive approval nor an enrolled key is needed for this window test.

The Java fixture calls the two public JVM constructors that Kotlin emits for `ApprovalSummary` and `RuleRequest`. Both take an unboxed `String` for the Kotlin `Origin` value class and a trailing `DefaultConstructorMarker`. The Java compiler hides these synthetic constructors. The fixture looks up their exact public parameter lists. A changed signature fails the test. The Kit's own rule evaluation supplies the requirement to `PasskeyPrompt.open`.

The first dialog makes Gecko unavailable without pausing the Kit. The sheet holds the completion until focus returns. A second dialog opens before the new Kit prompt starts signing and must pause with `LEFT`. Once the second prompt starts signing, detaching Gecko posts the first `LEFT` after view traversal. The fixture waits for the main queue to drain and asserts that Activity pause revokes availability and adds the second `LEFT`. Both prompts are cancelled during cleanup.

The default browser-device workflow builds this source set and invokes `BrowserEntryInstrumentation`. The separate focus journey uses the repository's `app/browser/siteaccess/test/device-fixture.init.gradle` runner selection on an unlocked device. Local compilation alone does not exercise window focus on a phone.

## Browser approval on older Android releases

The host supports API 26, but the approval prompt needs the API 30 authenticator selection. `BrowserFillApprovalPrompt.sign` declines on API 26–29 before it touches the main loop, prepares an enrollment key or schedules a worker. The asynchronous `show` entry also refuses on these versions through the existing cancellation and key cleanup path. Android 11 and newer keep the same per-use crypto object, confirmation, enrollment, focus and deadline checks. `AndroidSiteGrantSigner` retains its existing API 30 guard.

The host library now declares the same `USE_BIOMETRIC` permission as the app so that lint can check both biometric calls in the library. The app's permission list is unchanged. Control's manifest check permits only that existing permission in the host's main manifest and none in its other manifests.

On devices running API 26–29 the Site Access instrumentation now also asserts immediate fill refusal and fails if a worker or prompt callback runs. A local JVM probe ran the production signing entry with simulated SDK values 26, 27, 28 and 29. All four declined before reaching an Android framework stub. The original implementation reached the main-loop lookup at API 29.

## Device continuation · chat-511426#jr5c

On b799b46 the siteaccess journey (49609479961) reached the five-second
browser-focus assertion. The workflow wakes the emulator before the Gradle
build. The test Activity now requests display wake at creation, attaches a
content root before its first resume and keeps its own window awake while
the fixture replaces the content. It never dismisses a lock or grants focus
in code. Each sheet still requires real attachment, resume and window focus
within five seconds. The check also rejects a finishing or destroyed host.
Failure reports the Activity and display state without page or user data.
The diagnostic distinguishes a sleeping device from a lost window, which
the previous assertion could not do.

The separate BrowserEntry run 49609109709 reported zero tests. A device
rerun and the runner log are required to establish the cause. No change to
the assertions or the production approval path is made in this continuation.
