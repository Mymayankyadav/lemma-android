# AF2 · Phone data: Health Connect, screen time and IMSc mail

PR #14 continues on `task/AF2-phone-data`. Builder `chat-638291#v4k9` addresses all findings in `R-AF2-7394f78-1` on `7394f7835f04f199100467b6aaae80dd98eac1af`. A13, A14 and A12 remain one complete bundle, in that order, with the Canary packaging and hosts required by Control's 6 December 08:15 UTC note.

## Rework

| Finding | Change | Regression evidence |
| --- | --- | --- |
| B2: expired native sessions lost completed screen-time days | Daily collection uses the stored first-party owner with the same consent and Usage Access checks, independently of token freshness and network availability. Completed aggregate rows are saved privately before upload. A fresh matching session and exact Core acknowledgement are required to drain the queue. | `UsageSyncTest.sevenCompletedDaysSurviveTokenExpiryAndRestartWithRollingEvents` retains seven dates across recreated workers even when the source only retains recent events. Additional fixtures cover expiry during acknowledgement, failed writes, logout/account changes, opt-out/revocation, changed app selections and Core's UTC date bound. |
| B1: a stale pause consumed a later stop | The reducer uses later lifecycle events to decide whether a resume reuses a paused activity or belongs to a separate same-class activity. The query includes available post-midnight context, bounded to one extra day and the current time, while elapsed totals remain capped at the requested day. | `ForegroundUsageTest` verifies 9 minutes for the reported 0–5 and 6–10 intervals, 19 minutes for the same-class handoff, 12 minutes for overlapping instances, and 59 minutes when the next pause/stop is after midnight. `UsageEventWindowTest` checks the real query/reducer boundary. Both app and category rows are asserted. |
| B5: verification codes in IMAP subjects reached Core | Every exported IMSc index row uses the fixed `IMSc mail` subject label. Raw subjects stay inside the native module and cannot affect Core fields or operation IDs; export does not depend on guessing credential patterns. | `LifeMailIndexTest` proves whole-command invariance under arbitrary subjects and preserves message identity and retention. `ImapReadClientTest.redactsCredentialSubjectsBeforeTheyReachIndexCommands` exercises the actual TLS/STARTTLS path with branded, localized, numeric and alphabetic synthetic secrets. Native display-filter and truncation fixtures remain separate. |

The queued usage data contains dates and category/selected-app minute totals, with a SHA-256 history fingerprint for refresh validation. Raw events and activity class names are never persisted. Recent completed days are refreshed so later events can correct a provisional midnight total. The original pre-end history must remain unchanged: partial nonempty queries after raw-event expiry or package removal cannot overwrite a saved total. Acknowledged aggregate snapshots suppress unchanged uploads; uncertain writes stay retryable and corrections cannot move the cursor backwards. The storage is owner/consent-epoch bound, private to the application and excluded from backup. Opt-out, sign-out/account switch and observed permission revocation clear pending/acknowledged data and history fingerprints and invalidate old workers. Removed selected-app rows are filtered before uploading saved totals. Data is pruned only when it falls outside Core's 30-day writer window.

## Installed behavior

| Distribution | Packaging and behavior |
| --- | --- |
| Community | API 24 minimum; no Health, Usage or IMSc module or associated Health/Usage permissions; the AF2 Life bridge calls return `unsupported`. |
| Canary | API 26 minimum; all three libraries through `canaryImplementation`; account-bound native settings, hosts and persisted jobs. Screen-time collection requires API 28. |

Open **Canary phone data** from the app drawer to reach Health Connect, Screen time and IMSc mail. The hub and native settings bind themselves to the initiating signed-in owner. Merely opening settings does not opt in. The existing Canary shortcuts and default activity priority are preserved.

`LemmaApplication` initializes the flavor provider after process recreation. `SessionStore` save/refresh/clear events notify the hosts. Its encrypted IV and ciphertext are read as one preference snapshot, preventing a same-owner refresh from creating an unauthenticated mixed pair that looks signed out and purges pending phone data. The shared HTTP client pins Core's HTTPS origin and rechecks the current first-party session before sending and before acknowledging a write. Expired, anonymous, OAuth-client, mismatched-owner and malformed sessions cannot write. The new stored-owner accessor is used only to preserve local screen-time collection after token expiry. Native session changes revoke live mail views on account replacement or sign-out, dismiss all private dialogs and finish the activity even in split-screen multi-resume. Same-owner refreshes preserve the view; a queued invalidation cannot be reversed by switching back to the old owner.

`LifeBridgeFacade` dispatches the seven existing Health, Usage and IMSc methods only on Canary, preserving the origin/frame/session guard and refusing stale asynchronous responses. The shared notification-intake flag remains off.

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
| A12: encrypted seven-day bodies on demand and native-only password | `ImscMailActivity` accepts the password in its secure native dialog; `MailVault` uses Android Keystore AES-GCM storage. `MailVaultTest` covers encryption, tampering, account isolation, expiry, replacement and disconnect. Five I9 boundary tests cover the native/web bridges, Canary and shared assets. No sending path exists. |

Member notes: [A13](A13.md), [A14](A14.md), [A12](A12.md).

## Tests run in this continuation

- The dependency-free Node bridge, I9 and gate suites pass all 98 tests with a writable workspace `TMPDIR`.
- The native display filter passes 35 standalone Java assertions. All 11 checked-in mail methods (five `MailCredentialTest`, two `LifeMailIndexTest`, four `MailSessionTest`) pass 70 assertions in a standalone runner. The production session guard, exporter, message and host compile with JSON-map/JUnit doubles; the IMAP retention constant is read from production source. These checks prove subject-independent export and exercise the moved, corrected truncation fixture; they do not substitute for the real JSON/Angus/local-IMAP Gradle fixture.
- All 36 checked-in Usage fixture methods pass in a standalone Java runner: 2 consent tests, 26 sync/accounting/retention tests, 4 reducer regressions and 4 event-window tests. It compiles the production Usage host, consent, settings, sync, daily job, reducer and event-window code with Java 17 source/target and minimal Android/JUnit surfaces. Regressions failed before their fixes and pass after them, including restart, late correction, unchanged-row suppression, uncertain writes, missing-history retry after consent reset, retention of known totals through empty or partial history, fingerprint stability and consent cleanup. The full Canary host/session contract tests remain committed for Gradle.
- Both checked-in `SessionStoreTest` methods pass in a standalone JVM runner with real AES-GCM and preference interleaving. The race regression failed with an authentication-tag mismatch before the fix. A wider production `SessionStore`/`LifeDataSessionClient`/Usage consent and restoration fixture now preserves seven queued days and their cursor during concurrent refresh; the preceding implementation lost all seven. Android surfaces and JSON parsing in that wider local fixture are test doubles.
- Six production Health-host receipt boundary checks pass with transport and JSON-map test doubles: five invalid/mismatched receipts fail and the exact day succeeds. This is a narrow host check, not the full Android/JSON integration suite.
- `node mail/check-i9.mjs`, `bash -n scripts/build-community-android.sh` and `git diff --check` pass.

### Suites unavailable here

`bash scripts/build-community-android.sh <apk> --checks` cannot run in this environment: the Android SDK, Gradle distribution and project npm/Gradle dependencies are absent, and only about 36 MB of disk was free at inspection. This includes both app-flavor JVM/lint suites, the Health/Usage/Mail Gradle suites (including the local IMAP server), Android web/build tests, merged-manifest checks and APK packaging. No build was produced, so the packaged APK permission/size check cannot run either. No downloads were retried.

`node tests/android/af2-core-contract.mjs` was not rerun: this environment has neither PGlite nor a Core fixture checkout. The writer contract is unchanged. The ordered reviewer independently passed all three real Core writer fixtures at the reviewed prior head against Core `2ac2d270a5c7528f7dd155930554c41b8ee2a05e`, as recorded in the Rework verdict. The same verdict records the complete prior Android build, all 357 JVM tests, 68 web/build tests, five lint reports and packaged-APK checks passing. Those are prior-head results, not results for this continuation.

Device tests not runnable here (no KVM). Per the Builder environment exception, unavailable suites are listed for CI's `pr-gate`; the prescribed `full-e2e` emulator check follows review.

## Self-review

Each round uses a fresh subagent who authored none of the code and reviews the whole diff against main under `REVIEW.md`. The builder fixed all three blockers from round 1, both blockers from round 2, both blockers from round 3, all three blockers from round 4 the session-refresh race from round 5 and both round-6 blockers, with regression tests. The round-3 API compatibility concern was independently withdrawn after checking D8's built-in backport. A new fresh reviewer will check the updated complete diff; the final round result will be recorded before Ready.

## Completion

The three Rework findings are implemented with regression tests. Final available checks and fresh whole-diff self-review are in progress. Per the Control note, the Owner checks real authenticated uploads and the IMSc mailbox on the POCO after OS-F1 and AF2 merge.
