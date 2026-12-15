## bug #74: the browser host's device tests compile again

`SiteAccessNavigationInstrumentation` read `GeckoKitSeat.run(work, steps)` as `List<StepResult>`. Since AB34 (#38) it returns the ACT receipt, `CommandGateway.Outcome`. So `:browser-host:compileCanaryDebugAndroidTestKotlin` failed, and no browser-host device test could run. Nothing compiled that source set until `browser-device.yml` (#71).

The check is the same as before, read from the receipt. An assistant's click on the owner-only link must come back as the single row `refused`/`denied` (the old `BLOCKED`) or `paused` (the old `PAUSED`), never `applied`.
