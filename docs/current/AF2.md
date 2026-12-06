# AF2 · Phone data: Health Connect, screen time and IMSc mail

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

The test suites cover AndroidX Health Connect fixtures and denied permissions, Usage event fixtures and category/listed-app totals, a local TLS IMAP server including STARTTLS and PEEK, encrypted storage/expiry, exact authenticated writer payloads, account/session changes, and bridge dispatch/refusal behavior. `tests/android/af2-core-contract.mjs` runs actual Core SQL in isolated PGlite from a supplied Core checkout; it never connects to production. It exercises the mail command and daily writers when present and explicitly reports an older Core checkout without the daily writers.

```sh
bash scripts/build-community-android.sh build/lemma-community-debug.apk --checks
node android/scripts/check-community-apk.mjs build/lemma-community-debug.apk
node --test mail/check-i9.test.mjs bridge/web/port.test.mjs scripts/ci/test/gate-rules.mjs scripts/ci/test/merge-rules.mjs
AF2_CORE_CHECKOUT=/path/to/core PGLITE_MODULE=/path/to/pglite/dist/index.js node tests/android/af2-core-contract.mjs
```

The integrated build and fresh full-diff self-review are running in this continuation. Their final results will be recorded before Ready. Device tests are not runnable here (no KVM); the prescribed `full-e2e` emulator check follows review. Per the latest Control note, the Owner checks real authenticated uploads and the IMSc mailbox on the POCO after OS-F1 and AF2 merge.
