# AF2 · Phone data: Health Connect, screen time and IMSc mail

PR #14 delivers A13, A14 and A12 in order with the Canary packaging and hosts required by Control's 6 December 08:15 UTC note. The branch incorporates the fixes for `R-AF2-7394f78-1` and the merged A7 browser host. [Rework verdict](https://github.com/Mymayankyadav/lemma-android/pull/14#issuecomment-7455436936) · [A7 merge](https://github.com/Mymayankyadav/lemma-android/pull/18)

## Rework

| Finding | Change | Regression evidence |
| --- | --- | --- |
| B2: expired native sessions lost completed screen-time days | Daily collection uses the stored first-party owner with the same consent and Usage Access checks, independently of token freshness and network availability. Completed aggregate rows are saved privately before upload. A fresh matching session and exact Core acknowledgement are required to drain the queue. | `UsageSyncTest.sevenCompletedDaysSurviveTokenExpiryAndRestartWithRollingEvents` retains seven dates across recreated workers even when the source only retains recent events. Additional fixtures cover expiry during acknowledgement, failed writes, logout/account changes, opt-out/revocation, changed app selections and Core's UTC date bound. |
| B1: a stale pause consumed a later stop | The reducer uses later lifecycle events to decide whether a resume reuses a paused activity or belongs to a separate same-class activity. The query includes available post-midnight context, bounded to one extra day and the current time, while elapsed totals remain capped at the requested day. | `ForegroundUsageTest` verifies 9 minutes for the reported 0–5 and 6–10 intervals, 19 minutes for the same-class handoff, 12 minutes for overlapping instances, and 59 minutes when the next pause/stop is after midnight. `UsageEventWindowTest` checks the real query/reducer boundary. Both app and category rows are asserted. |
| B5: verification codes in IMAP subjects reached Core | Every exported IMSc index row uses the fixed `IMSc mail` subject label. Raw subjects stay inside the native module and cannot affect Core fields or operation IDs; export does not depend on guessing credential patterns. | `LifeMailIndexTest` proves whole-command invariance under arbitrary subjects and preserves message identity and retention. `ImapReadClientTest.redactsCredentialSubjectsBeforeTheyReachIndexCommands` exercises the actual TLS/STARTTLS path with branded, localized, numeric and alphabetic synthetic secrets. Native display-filter and truncation fixtures remain separate. |

The queued usage data contains dates and category/selected-app minute totals, with a SHA-256 history fingerprint for refresh validation. Raw events and activity class names are never persisted. Each new Screen time consent period begins with the current local date and uploads it after it completes. It cannot recapture older dates after opt-out or local setup has purged the original history. Recent completed days within that consent period are refreshed so later events can correct a provisional midnight total. The original counted day boundaries, pre-end history and category mapping must remain unchanged: partial nonempty queries after raw-event expiry or package removal cannot overwrite a saved total, and changed package metadata cannot replace a known category with `other`. Time-zone changes cannot reinterpret a saved completed day. Acknowledged aggregate snapshots suppress unchanged uploads; uncertain writes stay retryable and corrections cannot move the cursor backwards. The storage is owner/consent-epoch bound, private to the application and excluded from backup. Opt-out, sign-out/account switch and observed permission revocation clear pending/acknowledged data and history fingerprints and invalidate old workers. Removed selected-app rows are filtered before uploading saved totals. Data is pruned only when it falls outside Core's 30-day writer window.

## Installed behavior

| Distribution | Packaging and behavior |
| --- | --- |
| Community | API 26 minimum inherited from A7. The APK excludes the three AF2 modules and their Health and Usage permissions. The AF2 bridge methods return `unsupported`. |
| Canary | API 26 minimum. All three libraries are packaged through `canaryImplementation` with account-bound native settings, hosts and persisted jobs. Screen-time collection requires API 28. |

Long-press the Lemma Canary icon and choose **Phone data** (until lemma-android #47 this was a separate **Canary phone data** icon in the app drawer) to reach Health Connect, Screen time and IMSc mail. The hub and native settings bind themselves to the initiating signed-in owner. Merely opening settings does not opt in. The existing Canary shortcuts and default activity priority are preserved.

`LemmaApplication` initializes the flavor provider after process recreation. `SessionStore` save/refresh/clear events notify the hosts. Its encrypted IV and ciphertext are read as one preference snapshot, preventing a same-owner refresh from creating an unauthenticated mixed pair that looks signed out and purges pending phone data. The shared HTTP client pins Core's HTTPS origin and rechecks the current first-party session before sending and before acknowledging a write. Expired, anonymous, OAuth-client, mismatched-owner and malformed sessions cannot write. The new stored-owner accessor is used only to preserve local screen-time collection after token expiry. Native session changes revoke live mail views on account replacement or sign-out, dismiss all private dialogs and finish the activity even in split-screen multi-resume. Same-owner refreshes preserve the view; a queued invalidation cannot be reversed by switching back to the old owner. Login, inbox and body dialogs each set `FLAG_SECURE` on their own window before display; the CI boundary checks reject bypassing that protection.

`LifeBridgeFacade` dispatches the seven existing Health, Usage and IMSc methods only on Canary, preserving the origin/frame/session guard and refusing stale asynchronous responses. The combined capability response advertises A7's browser alongside the installed phone-data capabilities. Browser launch uses A7's existing validation and workspace guard. The shared notification-intake flag remains off.

## Every member's Done

| Member and Done line | Implementation and evidence |
| --- | --- |
| A13: sleep, steps and exercise only after Health opt-in | `HealthConsent`, `HealthConnectSource` and `HealthSync`; `HealthConnectSourceTest` uses the AndroidX aggregate fixture, and `HealthSyncTest` covers denial, revocation, account changes, retries and local-day bounds. Raw records stay in Health Connect; no heart rate is collected. |
| A13: optional background/history permissions and privacy activity | Separate controls in `HealthSettingsActivity`, feature availability and denial tests in `HealthSettingsTest`/`CanaryHealthModuleTest`, plus the Health manifest's privacy/rationale activity and permission alias. |
| A13: one daily row uploaded | `CanaryHealthHost` sends `life_upsert_health_day` with explicit nulls for unavailable metrics and requires a receipt naming the exact day; `CanaryHealthHostContractTest` checks payload, auth and missing/mismatched receipts. `DailyHealthJobTest` checks acknowledgement/cursors. Actual Core SQL fixture evidence is recorded below. |
| A14: Usage Access only after opt-in | `ScreenTimeSettingsActivity`, `UsageSettings` and `UsageConsentTest`; opening the screen does not request access or enable collection. |
| A14: daily category and listed-app minute rows | `DailyUsageJob`, `ForegroundUsage`, owner-bound persisted `UsageConsent.PendingDays` and `UsageSync`; fixtures cover 25-hour days, overlapping apps, screen-off/lock periods, midnight, denied/revoked permissions and all rework cases above. No in-app content is collected. |
| A14: one row per day/dimension/key | `CanaryUsageHostTest` checks the whole-day `life_upsert_usage_day` payload, empty replacement, bounds, duplicate rejection and exact receipt. `LifeDataSessionClientTest` verifies that expiry preserves local identity while blocking all three phone-data writers. |
| A12: read-only IMAP with BODY.PEEK and no SMTP | `ImapReadClient` requires hostname-verified TLS/STARTTLS, opens INBOX read-only and enables PEEK. The Angus packaging includes only IMAP providers. `ImapReadClientTest` uses a local TLS/STARTTLS server and checks upgrade refusal, envelope-only indexing, PEEK and provider exclusions. |
| A12: Gmail-compatible index rows | `LifeMailIndex` writes `life_mail_messages` through `life_command`; a matching applied operation receipt is required before the encrypted UID cursor advances. `CanaryMailHostTest` and the local IMAP fixture cover payload/auth, incremental UIDs, UIDVALIDITY changes and failed acknowledgements. |
| A12: encrypted seven-day bodies on demand and native-only password | `ImscMailActivity` accepts the password in its secure native dialog; `MailVault` uses Android Keystore AES-GCM storage. `MailVaultTest` covers encryption, tampering, account isolation, expiry, replacement and disconnect. Nine I9 boundary tests cover the native/web bridges, Canary, shared assets, logging sinks, the exact authentication-only password use, disabled debug output and package-private credential types. No sending path exists. |

Member notes: [A13](A13.md), [A14](A14.md), [A12](A12.md).

## Verification

- `bash scripts/build-community-android.sh <apk> --checks` passed on Android `f645f84b685c3076344dbdfa4210e361c698db8a`. It ran 68 web/build tests and 440 JVM tests (150 Community, 166 Canary, 34 Health, 59 Usage and 31 Mail). All five lint reports, the two merged manifests, I9 and the A7 browser intent and manifest checks passed. The Android build verified the hashes and signed provenance of `web-2026.12.06.2`.
- `node android/scripts/check-community-apk.mjs <apk>` passed. The Community APK measured 62,917,173 bytes against a 73,400,320-byte budget. Its manifest excludes Health Connect and Usage Access permissions. A7's packaged-browser check verified the disabled Community browser.
- `:app:mergeCanaryReleaseJavaResource`, `:app:mergeDexCanaryRelease`, `:app:mergeCanaryReleaseNativeLibs` and `:app:checkCanaryReleaseDuplicateClasses` passed. All three AF2 modules appear in the Canary release DEX and are absent from the Community APK. The configured Canary release signing guard requires the private keystore, and the Canary debug variant is disabled.
- `bash android/gradlew -p <health|usage|mail> testDebugUnitTest lintDebug assembleDebug` passed for all three libraries, including the actual TLS/STARTTLS IMAP fixture and the three Rework regressions.
- `node --test mail/check-i9.test.mjs bridge/web/port.test.mjs scripts/ci/test/gate-rules.mjs scripts/ci/test/merge-rules.mjs tests/android/a7-browser-bridge.test.mjs` passed 119 tests, including the nine I9 and three I2 checks.
- `node tests/android/af2-core-contract.mjs` with PGlite 0.5.13 and the merged OS-F1 checkout at `276e9e61852c1d5f51ec515a538c3e3651727d1e` passed all three writer contracts, including owner isolation, exact receipts, 25-hour daily aggregates and transactional Usage replacement. [Merged Core SQL](https://github.com/Mymayankyadav/lemma/pull/1987)
- The scope gate passed on the integration commit. All 93 paths are inside AF2's published scope. [Scope gate](https://github.com/Mymayankyadav/lemma-android/actions/runs/47684503077)

Device tests not runnable here (no KVM). The existing `full-e2e` workflow runs the installed Community package and WebView smoke after review.

## Self-review

The fresh `af2_c14_review` subagent reviewed the complete diff at `f645f84` against the spec and the Rework verdict and found no blockers. It independently reran 119 Node tests and the three merged Core SQL fixtures. The previous builder's fixes, narrower fixture runs and self-review rounds are recorded at the hand-off commit. [Previous hand-off](https://github.com/Mymayankyadav/lemma-android/blob/dd8f744ed0e68104a2de297c9a2bd4ed0255e6af/docs/current/AF2.md)

## Completion

Nothing left for the AF2 implementation. As specified by Control, the Owner checks real authenticated uploads and the IMSc mailbox on the POCO after AF2 and OS-F1 merge. [AF2 Done criteria](https://github.com/Mymayankyadav/lemma-control/blob/main/specs/AF2.md)
