## A27 B37 Personal image provenance

Control's 11 December decision keeps Kit `03b8c589770f35c6279b848e1e17c4f6595daad1`. This branch installs its photo-source lookup on the enrolled Personal browser. The installation captures the active account's audit database, the owner and phone, the pinned rules and approval keys, and a connection-scoped OS-L60 lease reader. An unbound shell keeps its existing media menu. Private and supervised shells receive no image-source hook.

### Release authority

The account worker parses one policy, group list and grant mirror for each lease epoch and revision. It passes the policy through the existing signed-edit verifier using a detached copy of permanent owner edits. The most restrictive applicable site or group decision caps each READ or UPLOAD, including inherited decisions. The worker loads the phone's sealed signed grant store with no Drive session. For an unlisted publisher, a grant must be active locally and have the same origin, duration, keys, exact statement and both signatures in the authenticated phone mirror. The Kit rechecks the signature against the enrolled phone at decision time.

Each synchronous Kit callback checks the connection's in-memory lease again. A missing lease, changed epoch, replaced enrollment, owner Stop, changed rule or grant generation, or pending matching local revocation refuses release. The callback never opens SQLite, unseals a file, fetches policy or waits for a worker. Settings fences pending local selectors before waking the command receiver and keeps the fence through durable revocation, including when the Settings reply times out. Every lookup has a fresh run identity. A lookup reads only in the visible Personal seat. Kit retains its separate one-use owner tap and held-request check for a Lens upload. Losing the activity, ordinary tab, mount or owner retires the lookup. While foreground, the host checks the seat and Stop ticket every 200 ms and fences release synchronously even between checks.

### What it saw

The BF3 destination writes `provenance_read`, `provenance_upload` and `provenance_denied` to `SiteAccessBinding.AccountAccess.audit`. The history stores the origin, event, time and an opaque retry key for a denial. It discards paths, queries, reasons and image data. A successful SQLite insert commits before PRE_RELEASE returns. A failed write withholds the receipt. Rows enter the existing owner-visible history with the delivered bit already set, keeping them outside A20 grant delivery. Existing grant and revoke keys and rows retain their semantics.

The stable BF3 routes belong to the captured owner and phone. On retirement their sinks accept only pending denials. A late retry opens the original account database for that denial even after sign-out. Its unique event key deduplicates a lost acknowledgment. Closing the old mount twice cannot replace a new mount's sinks.

### Verification

| Check | Evidence |
| --- | --- |
| Pinned Kit and live rules | `app/browser/siteaccess/test/run-provenance-policy.sh <lemma-browser>` passed five JUnit cases on JDK 21. They exercise a null lease, site and inherited group Blocks, exact signed persistent grants, missing/mismatched/revoked mirrors, Drive exclusion, pending and committed local revocation, owner/phone mismatch, and a Lens vote held over an epoch change. |
| SQLite and acknowledgment | `app/browser/siteaccess/test/run-provenance-audit.sh` passed, including a failed write, origin redaction, owner switch with a pending denial, retry after a lost response and A20 outbox isolation. The host test executed the production insert against SQLite databases. The normal Canary JUnit site-access entry point passed five tests. |
| Existing A20 and Kit wiring | `app/browser/siteaccess/test/run-host-tests.sh` passed the 48-class API-30 check, eight approval-sheet and four native-focus cases, and the grant store and coordinator suites. `node --test app/browser/session/test/build-wiring.test.mjs` with the pinned checkout passed six tests. |
| API linkage | Standalone Java/Kotlin host compilation covered the real gateway API, account binding, owner history, mount, Kit installer, lookup policy and rule engine. It used framework API classes and compile-only substitutes for unrelated Gecko, shell and Android UI surfaces. |
| Installed scenarios | `A26MediaInstrumentation` retains the unbound-shell assertion and adds a bound-shell check with the actual account journal, a fixture lease, Personal/private menu assertions and cleanup. `SiteAccessAuditInstrumentationChecks` adds original-owner SQLite reopen and dedup coverage. Device execution remains for Control. |

### Integration

This branch and `a27/b37-lease` start at Android `79285b52aff95011c292c19aaf730f15e9d53ac0`. Both commit the same `SiteAccessLease.java` blob, `15d3b720e76eb5ed2e8f9a08684bb52593c17ef7`. Peer review checked the exact RPC body and first-party credentials, raw policy/group/grant fields, private-channel epoch messages, confirmed-join bootstrap, age and invalidation checks, and scoped lease/Stop accessors at lease head `d2a61d2e6ae36c967d670f86defd40b0cf888100`. A local combined checkout passed the gateway, lease, session and rule-concurrency host regressions. Both Android branches are needed for the installed feature. Core's OS-L60 RPC and broadcasts must be deployed for a valid lease. No further Control design decision is pending. No Gradle build, APK test or emulator/device run was performed in this workspace.

Control's device checks should hold a GET across a site or group Block, then repeat across a grant revocation. For Lens, revoke while the consent sheet is open and verify the POST stays held. Switch owners while BF3 has a pending denial, then open each owner's history and confirm exactly one typed row under the original owner and phone. Check Stop, backgrounding, Personal/private menus, and the existing grant/revoke history on the installed Canary.

### Changed files

| Area | Files |
| --- | --- |
| Personal shell | `BrowserActivity.kt`, `features/BrowserFeatures.kt`, `features/BrowserMediaProvenance.kt`, `features/BrowserProvenanceMount.kt`, `features/BrowserProvenancePolicy.kt`, `features/BrowserProvenanceAudit.kt` |
| Session and rules | `BrowserSessionPane.java`, `BrowserRuleSnapshot.java`, `RuleStore.java`, `SiteAccessBinding.kt`, `SiteAccessHistoryDialog.kt` |
| Grant and audit store | `SiteGrantStore.java`, `SiteAccessCoordinator.java`, `AndroidSiteAccessAudit.java`, `ProvenanceAudit.java`, `CompanionGrantReads.java` |
| Gateway contract | `SiteAccessLease.java` |
| Canary JVM tests and standalone runners | `ProvenancePolicyTest.java`, `ProvenanceGrantFixture.java`, `ProvenanceAuditChecks.java`, `SiteAccessHostSuitesTest.java`, `run-provenance-policy.sh`, `run-provenance-audit.sh` |
| Device checks and handoff | `A26MediaInstrumentation.kt`, `SiteAccessAuditInstrumentationChecks.java`, `docs/current/A27-b37-provenance.md` |
