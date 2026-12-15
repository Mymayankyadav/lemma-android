## bug #74: the browser host's device tests compile again

`SiteAccessNavigationInstrumentation` read `GeckoKitSeat.run(work, steps)` as `List<StepResult>`. Since AB34 (#38) it returns the ACT receipt, `CommandGateway.Outcome`. So `:browser-host:compileCanaryDebugAndroidTestKotlin` failed, and no browser-host device test could run. Nothing compiled that source set until `browser-device.yml` (#71).

The check is the same as before, read from the receipt. An assistant's click on the owner-only link must come back as the single row `refused`/`denied` (the old `BLOCKED`) or `paused` (the old `PAUSED`), never `applied`.

## Passkey window focus

The old Java fixture also passed a Boolean supplier to a removed four-argument `DriveLifecycle` constructor. The current constructor takes a supplier of the active `PasskeyPrompt` and a foreground callback. The fixture now presents a Kit prompt for the bundled general-site test rule and waits for the real tap guard. The Kit's signer remains pending while a test dialog owns focus. The actual Site Access sheet receives the delayed fixture signature. Neither a Drive approval nor an enrolled key is needed for this window test.

The Java fixture calls the two public JVM constructors that Kotlin emits for `ApprovalSummary` and `RuleRequest`. Both take an unboxed `String` for the Kotlin `Origin` value class and a trailing `DefaultConstructorMarker`. The Java compiler hides these synthetic constructors. The fixture looks up their exact public parameter lists. A changed signature fails the test. The Kit's own rule evaluation supplies the requirement to `PasskeyPrompt.open`.

The first dialog makes Gecko unavailable without pausing the Kit. The sheet holds the completion until focus returns. A second dialog opens before the new Kit prompt starts signing and must pause with `LEFT`. Once the second prompt starts signing, detaching Gecko posts the first `LEFT` after view traversal. The fixture waits for the main queue to drain and asserts that Activity pause revokes availability and adds the second `LEFT`. Both prompts are cancelled during cleanup.

The default browser-device workflow builds this source set and invokes `BrowserEntryInstrumentation`. The separate focus journey uses the repository's `app/browser/siteaccess/test/device-fixture.init.gradle` runner selection on an unlocked device. Local compilation alone does not exercise window focus on a phone.
