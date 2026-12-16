## Android main host repair: AB74's existing host fixes, so the host AndroidTest and lint build on main

Android main (`69288f3`) does not build the browser host's AndroidTest sources or pass its lint. Four files are replaced by their versions in AB74's published history (commit `b799b46e`, identical in AB74-3 `708a07fa`); no new code is written here:

- `SiteAccessNavigationInstrumentation.kt`: reads the ACT receipt's `results` array (AB74 `73304c93`), because `GeckoKitSeat.run` returns `CommandGateway.Outcome`, not `List<StepResult>`.
- `SiteAccessApprovalInstrumentation.java`: AB74's `4154eff8` delta (the `DriveLifecycle` constructor now takes the passkey-prompt owner) plus the `b799b46e` unsupported-fill refusal case.
- `BrowserFillApprovalPrompt.java`: declines below API 30 before key preparation and cancels at the deferred prompt, so the API 28–30 calls are guarded (host `minSdk` 26).
- `app/browser/src/main/AndroidManifest.xml`: declares `USE_BIOMETRIC`, a permission the app already declares; `app/browser/test/manifest_test.py` on main already allows exactly that.

Nothing else from AB74 is included (no workflow, kit pin, session patch or other doc). When this merges, AB74-3 true-merges main and drops its duplicate changes.
