# Android development queue

Review critical failures and actionable findings first. Then consider dependency-ready items with disjoint scopes, after checking current claims in private coordination. Draft and merged states below apply to the listed PRs. Acceptance and authorization gates still apply to any remaining scope.

| Item | State | Entry requirements |
| --- | --- | --- |
| A1 | Merged · #2 | Reviewed upstream Capacitor host and import ancestry |
| A2 | Merged · #3 | A1 |
| A3 | Blocked on upstream artifacts | A1 and published, attested web bundle, contracts and tokens |
| A4 | Merged · #4 | A1 |
| A5 | Draft · local foundation in #7 | A1. Separate Owner and common-signature review for integration |
| A6 | Blocked · restricted | A5 and accepted upstream session, rules and policy contracts |
| A7 | Blocked | Accepted B7 shell. The offline variant requires separate scope approval and a verified hosted validation route |
| A8 | Blocked · restricted | A6, B14 and B15 |
| A9 | Public contract scope dependency-ready | A1 and the merged upstream PlatformPort. Separate approval for restricted native authorization |
| A10 | Merged local outbox · #5 | A4 |
| A11 | Blocked · restricted | A6, B20 and B1 findings to determine the permitted rendering path |
| A12 | Conditional · restricted | Owner selection of a read-only mail integration and approval of its dependency |
| A13 | Awaiting opt-in scope approval | A1 and Owner approval of the data scope |
| A14 | Awaiting opt-in scope approval | A1 and Owner approval of the data scope |
| A15 | Draft · #8 | Upstream Kotlin tokens and the approved Compose stack. Acceptance review pending |

See [queue reconciliation](docs/current/queue-reconciliation.md) for the PR snapshot and current review gates.

## A1 History-preserving import

- **Acceptance** Join the reviewed, filtered Android history and bootstrap history with a merge commit. Retain the import's source and ancestry mapping, production package and `https://localhost/lemma/` origin. Minimum upstream ancestry is `8df847d5040d87ec4f8d7ce4cb77a10b8f888c2e`.
- **Tests** Assemble the community debug variant against pinned web assets. A hosted emulator verifies installed package, launch and secure WebView origin.
- **Scope** Imported Android host, build scripts, settings and A1 import record. Excludes behavior changes, upstream Android pipeline changes and canary work.

## A2 Community shell checks

- **Acceptance** Gradle/JUnit and CI enforce the package and start path, forbidden permissions, build, unit tests, lint, emulator smoke, APK size and dependency verification.
- **Tests** Check that deliberately broken invariants fail. Verify the packaged APK and the installed origin in the hosted smoke job.
- **Scope** Shell invariants, community CI and A2 evidence. Excludes new shell features.

## A3 Pinned assets and bridge compatibility

- **Acceptance** The public build verifies the pinned web bundle, contracts and tokens against SHA-256 and provenance before unpacking. Gate unsupported features on the installed bridge version and show an update message in Settings.
- **Tests** Reject a bad hash and failed provenance check. Exercise matching and incompatible bridge versions and confirm graceful degradation.
- **Scope** Gradle asset task, `artifacts.lock`, bridge compatibility check and evidence. Excludes changes to the upstream web app.

## A4 Notification routing

- **Acceptance** Route the existing financial parser and opt-in activity parsing through one listener. Preserve the 105 synthetic financial cases and drop one-time codes and sign-in notices.
- **Tests** Run the unchanged financial suite and synthetic activity and sensitive-notification rejection cases.
- **Scope** Notification intake, listener manifest entry and evidence. Excludes changes to SMS handling.

## A5 Local signing foundation and interoperability

- **Acceptance** Verify local Android Keystore P-256 result signatures with hardware-backed support where available, plus separate user-authorized rule signatures with per-use confirmation. Registration and shared signature format adoption require separate Owner and security review.
- **Tests** Exercise local key support, per-use authorization, refusal cases and interoperability with synthetic vectors. Passing local or proposal vectors establishes only fixture compatibility.
- **Scope** Local signing module and synthetic evidence. Excludes command handling.

## A6 Session gateway

- **Acceptance** In the fake-transport integration, receive commands only during an authorized session or lookup window, enforce expiry, nonce, session, grant and policy checks, honor Stop, and verify signed results. Real integration requires separate Owner review.
- **Tests** Exercise each rejection, replay and Stop with controlled test transports.
- **Scope** Gateway, message entry point and evidence. Excludes browser rule decisions.

## A7 Browser activity and launcher entry

- **Acceptance** The established shell opens from the separate Lemma Browser launcher entry and the workspace, in its own task with picture-in-picture. Verify supported web intents and Search entry routing.
- **Tests** Check intents, deep links and manifest on the approved path. For any offline variant, first establish approval and a hosted test route, then verify isolated launch and shutdown.
- **Scope** Browser host activity, manifest and evidence. Excludes browser-kit feature implementation.

## A8 Session host

- **Acceptance** The setup sheet and attach controls work with a fixture gateway. Tie session connectivity to browser visibility, keep the screen on while assisted interaction is active, pause on exit or lock, and retain the rule and approval stores.
- **Tests** Verify backgrounding pauses the session and exercise explicit attach and stop against a fake gateway.
- **Scope** Android browser session host and evidence. Excludes server changes and external integrations.

## A9 Versioned native bridge

- **Public host metadata** The Android slice advertises version 1 on the existing LemmaNative registration. Current-Core installed compatibility and restricted authorization remain separate acceptance gates.
- **Acceptance** Extend the typed PlatformPort for the new capabilities, increment the bridge version, and preserve compatibility. Rule changes require separate authorization and local confirmation.
- **Tests** Run contract tests on both sides using synthetic payloads, including unsupported versions and rejected requests.
- **Scope** Native bridge, typed contract conformance and evidence. Excludes new screens and separately authorized runtime actions.

## A10 Activity outbox

- **Acceptance** Persist structured activity records and hashes in an encrypted, owner-bound outbox. Apply a network constraint to delivery. Public merged evidence covers local storage.
- **Tests** Assert the schema rejects raw text, verify encryption and isolation with synthetic records, and exercise any approved transport against a fake endpoint.
- **Scope** Activity outbox and evidence. Excludes the existing financial outbox.

## A11 Limited lookup windows

- **Acceptance** A `specialUse` foreground lookup window has an ongoing notification, Stop and expiry. Use the B1 result to choose an approved rendering mode, with a visible or unlock-required fallback when off-screen rendering is unavailable.
- **Tests** Verify notification entry, Stop and expiry in hosted synthetic tests.
- **Scope** Lookup service and evidence. Excludes recipes and live service configuration.

## A12 Conditional read-only mail integration

- **Acceptance** Subject to separate approval, support read-only indexing and on-demand content with a seven-day encrypted cache. Keep integration-specific setup within authorized review.
- **Tests** Use a local protocol fixture and verify isolation of private state.
- **Scope** Mail module and test evidence. Excludes message sending.

## A13 Opt-in Health Connect aggregates

- **Acceptance** After explicit opt-in, produce one daily aggregate for sleep, steps and exercise and limit outbound records to those aggregates. Keep background and history permissions optional and expose the applicable privacy entry.
- **Tests** Use synthetic Health Connect data and cover disabled and denied permission paths.
- **Scope** Health module and evidence. Excludes heart-rate collection.

## A14 Opt-in usage aggregates

- **Acceptance** After explicit opt-in, request usage access and total daily minutes by application category and explicitly selected app. Limit outbound records to those aggregates.
- **Tests** Use synthetic usage fixtures and cover disabled and denied permission paths.
- **Scope** Usage module and evidence. Excludes in-app content and activity collection.

## A15 Native theme and fonts

- **Acceptance** Use generated `LemmaTokens` and approved Compose building blocks across native theme families and modes. Subset fonts to Latin and follow app theme selection and system Day/Night.
- **Tests** Compare Warm Paper and Warm Graphite screenshots and verify contrast for key pairs.
- **Scope** Native theme, font resources and evidence. Excludes expanding the palette.

## Canary

- #1 is the merged local-only preview. #6 is the separate draft integration PR for the pinned offline app. The current #6 has bounded installed emulator evidence and independent review for that scope.
- Keep the separate app identity and test signing path. Acceptance uses the installed artifact, source provenance, checksum, actual offline workflows and negative boundary checks on the same build. Distribution, production signing, cutover and release each retain their existing authorization gates.
