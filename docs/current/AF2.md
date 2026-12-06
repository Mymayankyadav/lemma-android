# AF2 · Phone data: Health Connect, screen time and IMSc mail

## Rework continuation · 6 December 2026

Builder `chat-638291#v4k9` continues PR #14 for order `R-AF2-7394f78-1` on head `7394f7835f04f199100467b6aaae80dd98eac1af`. The rework covers retained owner-bound daily usage totals across token expiry, pause/resume/stop accounting, and credential-bearing IMAP subject redaction. A13, A14 and A12 remain one bundle, with fresh whole-diff self-review and verification required before the next Ready. The evidence below records the previous continuation and will be refreshed as this round completes.

AF2 continues PR #14 on `task/AF2-phone-data`, completing A13, A14 and A12 in that order. The existing libraries are now integrated under Control's 6 December wiring instructions. The builder for this continuation is `chat-328567#wgz3`.

## Installed behavior

| Distribution | Packaging and behavior |
| --- | --- |
| Community | API 24 minimum, the existing application and identity, no Health/Usage/IMSc dependency, no Health Connect or Usage Access permissions, and `unsupported` for their Life bridge calls. |
| Canary | API 26 minimum, all three libraries through `canaryImplementation`, a Canary application that supplies the signed-in hosts, native settings, and persisted jobs. Screen-time collection requires API 28. |

`LemmaApplication` initializes the flavor's native services on process creation. Canary restores each opted-in periodic job there. `SessionStore` notifies the installed provider after save, token refresh or clear; consented catch-up work can then use a fresh short-lived session. The app never stores a native refresh token. Job workers check the active owner, consent and system permissions before collection and again before upload. The shared HTTPS client pins the trusted Core origin and checks the owner and Auth session before sending and before acknowledging a response. It refuses expired, anonymous and OAuth-client sessions, mismatched origin/issuer/audience/owner claims, redirected responses, and malformed acknowledgements.

`LifeBridgeFacade` exposes Health, Usage and IMSc status/settings through the existing version 3 contract only on Canary. The installed provider controls those capabilities; the shared Activity notification-intake flag stays off. The facade retains the origin/frame/session guard and discards asynchronous replies after a session change. Native setup activities bind themselves to the initiating owner. Visiting a settings screen does not enable collection. Health, background access, history access, Usage Access and the IMSc connection remain explicit user choices.

Open **Canary phone data** from the app drawer to reach Health Connect, Screen time and IMSc mail settings. The hub checks the current Lemma account again when a source is selected. When signed out, choose **Open Lemma** to sign in, then reopen **Canary phone data**.

## Members

- [A13](A13.md): Health Connect aggregates sleep, steps and exercise into a single completed local-day row. `CanaryHealthHost` calls `life_upsert_health_day` and sends missing metrics as JSON nulls. The privacy/rationale activity is packaged only in Canary. Optional background and history permissions stay separate. The cursor resumes only after acknowledgment and advances past days outside Core's 30-day write window.
- [A14](A14.md): Screen time uses UsageStatsManager and uploads only category totals and explicitly listed package names. `CanaryUsageHost` sends the whole day's rows to `life_upsert_usage_day`, which replaces that day transactionally. The row contract supports a 25-hour day. Permission denial, opt-out and account changes prevent reads/uploads.
- [A12](A12.md): IMSc uses the documented `banyan.imsc.res.in:143` endpoint with mandatory, hostname-verified STARTTLS before authentication. The native module alone receives and stores the login, encrypted with Android Keystore. IMAP stays read-only, text bodies use `BODY.PEEK` and an encrypted seven-day cache, and the build strips SMTP/POP3 providers. Metadata uses `life_command` on `life_mail_messages`, with a matching `applied` receipt required before advancing the encrypted UID cursor.

## Verification

`scripts/build-community-android.sh --checks` now stages the three libraries and runs their unit tests and lint, the I9 scanner, both app flavors' JVM tests/lint, and merged-manifest checks. Canary host checks do not require a signing key. The manifest check verifies the API levels, private native settings, job-service permission, Health privacy activity and permission alias, and Community's absence of AF2 permissions/components. `verify-community-android.mjs` also refuses Health or Usage permissions before installing an emulator APK.

The test suites cover AndroidX Health Connect fixtures and denied permissions, Usage event fixtures and category/listed-app totals, a local TLS IMAP server including STARTTLS and PEEK, encrypted storage/expiry, exact authenticated writer payloads, account/session changes, and bridge dispatch/refusal behavior. `tests/android/af2-core-contract.mjs` passed all three writers against the actual OS-F1 SQL at `86972d2b6b96705e8996ec400d9f694a4d2a23d9` in isolated PGlite 0.5.13. It verifies daily upsert/replacement, exact mail receipts and replay, date/row bounds, owner RLS and refusal of anonymous and OAuth-client writes. It never connects to production.

| Member Done | Verification |
| --- | --- |
| A13: sleep, steps and exercise only after opt-in; optional background/history permissions; privacy activity; one daily row | `HealthConnectSourceTest`, `HealthConsentTest`, `HealthSettingsTest`, `HealthSyncTest`, `DailyHealthJobTest`, `CanaryHealthModuleTest`, `CanaryHealthHostContractTest`, merged manifests and the actual Core health writer fixture. No heart-rate collection was added. |
| A14: Usage Access only after opt-in; daily category and listed-app minutes | `UsageConsentTest`, `UsageSyncTest`, `CanaryUsageHostTest`, merged manifests and the actual Core usage writer fixture. Fixtures cover denied/revoked access, midnight, locked/screen-off intervals and a 25-hour day. No in-app content is collected. |
| A12: read-only IMAP/PEEK, no SMTP providers, shared mail index, encrypted seven-day bodies and native-only credentials | `ImapReadClientTest`, `MailVaultTest`, `CanaryMailHostTest`, the five I9 boundary tests and the actual Core mail-command fixture. There is no sending path. |

The clean `build-community-android.sh --checks` run passed at `9788e742f7642f106d916fd816490312f332992b`: all 744 Gradle tasks executed successfully, along with all 68 Android web/build-script tests and the I9 source scan. It passed 145 Community JVM tests, 159 Canary JVM tests and 53 library JVM tests (Health 19, Usage 15, Mail 19), with no skipped tests. All five lint reports and all 66 JUnit reports were copied to the output report directory. The merged-manifest and flavor-classpath checks passed. Separate strict-verification runs also passed Canary resource merging and project/external D8 tasks without a signing key. The final Community APK permission/size checker passed at 62,877,618 bytes against the 73,400,320-byte budget, with no AF2 permissions. Its SHA-256 is `e27b763c8600d5bd1fc138e6e4aba9819e6baf7efe793f7f65eaca75ea35ae54`.

The pinned `web-2026.12.06.2` artifact from Core `a64318e74d6c380bcccff302e819fa1b900d148d` passed provenance and hash verification. Its bundle has no phone-data setup callers, so the Canary-only native launcher supplies the complete opt-in path. The three existing Canary shortcuts are unchanged, and the new launcher's lower priority preserves the default activity used for dynamic shortcuts.

Fresh self-review: three rounds by `/root/af2_self_review`, who authored none of the implementation. All five findings were fixed: missing integrated dependency checksums, an unpinned Core destination, an unintended notification-consent expansion, replacement of an existing shortcut, and Community's session-race error instead of `unsupported`. The reviewer independently verified every new checksum, all 98 bridge/I9/gate tests, and all three actual Core SQL writer fixtures. The final review at `9788e742f7642f106d916fd816490312f332992b` found no remaining code blockers.

```sh
bash scripts/build-community-android.sh build/lemma-community-debug.apk --checks
node android/scripts/check-community-apk.mjs build/lemma-community-debug.apk
node --test mail/check-i9.test.mjs bridge/web/port.test.mjs scripts/ci/test/gate-rules.mjs scripts/ci/test/merge-rules.mjs
AF2_CORE_CHECKOUT=/path/to/core PGLITE_MODULE=/path/to/pglite/dist/index.js node tests/android/af2-core-contract.mjs
```

## Completion

Nothing left in the AF2 builder scope. A13, A14 and A12 are complete in this one PR. Commits after the tested source head update only these verification notes and the native setup instructions.

Local device verification: device tests not runnable here (no KVM). The prescribed `full-e2e` emulator check follows review. Per Control's 6 December wiring note, the Owner checks real authenticated uploads and the IMSc mailbox on the POCO after OS-F1 and AF2 merge; the host-contract tests and actual Core SQL fixtures above meet the builder's upload Done.
