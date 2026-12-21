# Canary journey records

Use a disposable test owner and supplied synthetic fixtures on an approved test build. This local tool prints the plan, prepares empty evidence rows and validates results. It has no device, account or provider access. Keep unredacted diagnostics outside the records. Never include message text, screenshots, real dates, file names, account or tab identifiers, domain names, coordinates, approval material or security details.

## Prepare one matrix cell

Use the checked-out Android revision that produced the APK, its unchanged Kit pin and the exact core SHA that the device loads. Check the actual build manifest against these revisions before starting. Set the positive integer plan revision to the version used in the test account. Use the API level actually installed. The following shell variables stand for these verified values.

```sh
node walk/canary/journeys.mjs steps
node walk/canary/journeys.mjs template "$CORE_SHA" "$PLAN_VERSION" phone "$API" day > "$RECORD"
node walk/canary/journeys.mjs check "$CORE_SHA" "$PLAN_VERSION" phone "$API" day "$RECORD"
```

Use a fresh local record for every phone or tablet and day or night combination on each supported API in the device matrix. Repeat on the stale B52 build to record the unavailable controls. Keep each run separate. The Android SHA and Kit pin come from Git. Reusing a result on another build fails validation. Each row fixes the initial flag settings, permission under test, provider and mode. Unused permissions are outside the scenario. Changes during a scenario, such as revoking a grant, are explicit steps.

## Walk the steps

1. First do the legacy row on every build with all five new flags off. Keep the native Drive task and baseline flag enabled. Use synthetic, reversible work. Confirm Watch, takeover, native decisions and Stop still work.
2. Follow each row from the `steps` command. Use the named feature settings and prepare only the listed grants. Reset owner state between cases. Use a bounded wait followed by a single reversible result. Compare the run checkpoint and receipt count across pause, restart and replay. Check the native decision and unresolved receipt before any retry.
3. For each supported workspace use a disposable synthetic file inside the granted folder and another outside it. Confirm that the second file is inaccessible. Repeat claim, report, expiry, cancellation and grant revocation independently. An unconfigured workspace or unsupported provider stays on hold.
4. Use the included handout and a test recording made for the walk. Compare target positions to decoded samples. Remove the grant, close the tab and check that the old link and previews cannot reopen. Use synthetic totals, a fixed day boundary and the threshold sequence in the goal row. Read the evidence before and after removing the view.
5. In Tutor, use a trusted completed Checkpoint reply with a quadratic plot. Change the parameter and reopen the same reply before repeating with the flags disabled. Compare the text alternative, citations and unsent draft. Test bad layouts, calculation limits, grant changes, sign-out and rollback in the goal, run and Tutor placements.
6. Repeat the accessibility, offline, denied-alert, process-loss and isolated deletion cases. Check each generated row for duplicate effects and leaks after callbacks have drained. Use existing package size and release checks for the exact APK.

## Record only observed outcomes

Keep untouched rows `pending`. Set `supported` to true only after confirming the tested capability or expected refusal on this exact build. For an unsupported mode set it to false and use `unsupported`. Record unexpected refusals as `denied`, mismatches as `failed`, and expected denials as `passed` only when all the refusal checks succeeded. Copy only the matching observed check codes from `steps` into `observed`. Leave unverified duplicate and privacy checks null. A verified incident requires `failed` and the corresponding boolean set to true. A pass requires each expected code once and both checks explicitly false.

Exit 1 rejects malformed or potentially sensitive evidence without printing its contents. Exit 2 reports held scenarios. Exit 0 confirms the submitted rows for this cell only. Other devices, themes, stale Kit evidence, CI and the owner walk still need independent confirmation. B52 can never certify integrated control rows. No record in this repository is a device pass.
