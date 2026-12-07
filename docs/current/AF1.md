# AF1 Gateway, Watch and Drive host, lookup service

[PR #23](https://github.com/Mymayankyadav/lemma-android/pull/23) contains A6, A8 and A11 in that order. Agent `chat-036534#qo48` continues `task/AF1-gateway-watch-drive-lookup`.

## Installed application wiring

This round implements Rework `R-AF1-d26f7ef-1` under [Control’s 7 Dec 09:41 UTC note](https://github.com/Mymayankyadav/lemma-control/blob/206971f/specs/AF1.md). The review scope is the wiring and diff since `d26f7ef94bdb5cbf23a1cfe1ac162189a22d8ad3`. The members stay in this one PR.

| Member | Installed path and Done evidence |
| --- | --- |
| A6 | Staging includes `gateway/`; Gradle compiles the gateway, A5 keys and shared A9 verifier. Canary installs `AndroidLifeGateway` and the FCM Life handler at application startup, including a process started for push delivery. The first-party owner session enrolls the two keys with the exact installed defaults revision. Checked Realtime/FCM dispatch, expiry, nonce, device/session/grant/policy checks and exact signed upload retain the existing boundary. The fake-Core rejection and Stop drills plus production phone-operation transport regressions are in [A6.md](A6.md). |
| A8 | Canary compiles the session Java/Kotlin sources and the guarded Kit APIs. Its browser Activity mounts the setup/attach pane and real session seat, with native rule and approval stores. Supervision controls the Realtime lease and Drive screen-on flag; leaving, locking, touch and Stop withdraw authority. Copy and Open Claude share the attach text. Background/attach, cancellation/update-required and command-fence regressions are in [A8.md](A8.md). |
| A11 | Staging includes `app/lookup`; the Canary app depends on its Gradle module and merges the private approval Activity and `specialUse` service. A verified request notification opens the production runtime, owner confirmation captures A6 authority before Core I/O, and only a verified grant can start the ongoing countdown and Stop surface. The installed contract pin still requires signed `unsupported` without a renderer; the locked fallback remains **Unlock to let Claude read**. Notification/start/Stop/expiry, stale owner and unavailable-Core tests are in [A11.md](A11.md). |

The Kit pin is `9d09f43da7661edcf8a522626d61bbab47a26292`, the fetched `lemma-browser/main` revision. `session/prepare-kit.sh` verifies that revision and the host integration patches on every use. The Gradle adaptation embeds the Kit’s existing production rule, guard, agent, lookup and approval sources and assets using the dependencies approved by D5. The shell patch retains Android link handling and in-memory Gecko checkpoints for personal tabs. The seat integration exposes owner-state changes, preserves the live page across pause, requires fresh Core/rule/guard authority for Give back, and lets the host own the Watch/Drive screen-on distinction. Installed Drive opts into strict GET handling and an audited, one-use owner-selected opening load; standalone Kit defaults stay unchanged. The cache test rejects a modified `StepRunner`.

## Core rollout and notifications

The app calls the OS-F3 table/RPC contract with the signed-in owner token. It does not use a service credential, create a local grant, or substitute a fake Core. At inspected Core PR [#1991](https://github.com/Mymayankyadav/lemma/pull/1991), head `43f1291a7de39281cf7c493a85c843f06a858a0d`, session creation/state writes, `life_register_browser_attach` and `life_phone_decide_access` remain restricted. Unavailable operations show **This feature needs a Lemma update** and leave authority closed. Per Control, the unmerged Core dependency does not hold this wiring round.

Canary accepts its separate Firebase Android client values through `CANARY_FCM_APPLICATION_ID`, `CANARY_FCM_API_KEY`, `CANARY_FCM_PROJECT_ID`, `CANARY_FCM_SENDER_ID`, or local `android/app/canary-firebase.properties` for a direct Gradle build. The staged builder receives the environment values. No credentials or client values were invented or committed. The values populate separate `LIFE_FCM_*` fields; Canary’s existing timer `FCM_*` fields remain blank. A named Firebase installation initializes directly from Life’s options without a default app or timer token; registration refuses a collision with an existing timer token and binds the Life token to the enrolled A5 app device. Missing push configuration is reported in the browser UI and does not grant access. Active supervised windows also use Realtime.

## Tests run

The final PR body records the exact head’s checks and fresh self-review rounds. Available verification includes:

- The A6 gateway/Core transport/enrollment, A8 session/rule concurrency and A11 lookup host suites, including the new installed-runtime refusal and cancellation cases.
- A5 exact-byte device-result verification with all 14 published Java/OpenSSL vectors.
- The Kotlin command fence against the actual Kit `StepRunner` and `DriveRulePolicy`, plus the real retained-seat coordinator and target classifier. It checks same-page/draft retention, fresh guard acknowledgment, stale/failed resume, and same-origin GET refusal independently of selected-page admission. Unknown-site AI reads and effects stay denied.
- The installed strict network guard suite: 8 tests pass against the actual patched Kit listener; the existing Kit guard suite also passes all 42 tests. Trusted exact reads wait for audit, unclassified GETs and redirects stay blocked, and the opening page permission is consumed once before audit and is absent after resume.
- `node --test app/browser/session/test/build-wiring.test.mjs`: the actual staging archive contains all three members; current Kit preparation is reproducible and refuses source tampering.
- Real API compilation of the pinned Kit core and shell against Gecko 145, Room and Android 36. Only generated Android `R` constants are substituted for this compile check.
- Canary startup/FCM Java compiled against the real Firebase Messaging 24.1.0, Firebase Common 21.0.0, Play Services Tasks 18.0.1 and Basement 18.5.0 jars, checked against repository SHA-256 metadata. Generated BuildConfig/R and unchanged legacy host classes are compile-only substitutes; this is not an APK or a live delivery test.
- The unchanged `DistributionIsolationTest` and new `LifeDistributionIsolationTest`: 6 JUnit tests pass for each of blank and configured Life BuildConfig fixtures, including real receiver dispatch of Life and legacy payloads, against the actual shipping Java classes and Firebase SDK.
- A8/A11 instrumentation Java compilation, the existing gate/build-artifact tests, browser bridge tests, manifest checks, shell syntax and `git diff --check`.

Local limitations: the environment has the JDK compiler module but lacks the `ct.sym` metadata required by `javac --release 17`, so Java verification uses `-source 17 -target 17` against API 36. The Gradle wrapper could not download its distribution (`Network is unreachable`); there is no complete Android SDK Build Tools installation or KVM. APK assembly, Gradle unit/lint and on-device fixture execution are therefore unrun locally. CI’s `pr-gate` compiles/checks the Canary variant through the Community `--checks` entry point. The requested full `e2e-check` smoke runs on the pushed head; that existing workflow checks the Community package and WebView origin, not AF1’s standalone native instrumentation fixtures. No live Core grant, FCM delivery or locked physical-phone result is claimed.

## Known gaps (Harden)

Control explicitly places findings outside this round’s wiring/diff here:

- The second verdict on `d26f7ef` reports a phone clock two seconds ahead producing a future `completed_at` that Core rejects, and a newly approved lookup grant being rejected while an older window is still active. These predate this wiring round.
- That verdict also reports a pending lookup delaying an independent browser command on the shared drain worker. The installed v1 lookup refusal does not enable a renderer.
- Core can omit the exact site’s signed rule receipt when a stricter group masks it. The phone keeps Blocked when the exact loosening proof is unavailable.
- Current Kit built-in site defaults enumerate fixture origins; this host preserves the rule engine’s refusal of unknown sites and never adds permissive synthetic defaults or untrusted target classifications.
- Core’s shared push-token fan-out can count a Life-only Canary as a reminder destination and suppress its Web Push fallback. Android discards those legacy deliveries; purpose-aware server routing remains Core work.
- Firebase Messaging 24.1.0 delivers `onNewToken` only to the default app. The named Life installation refreshes on startup, enrollment and session changes; an independent token rotation can leave Core with the old token until the next trigger.
- Live Life push delivery depends on the configured Canary Firebase project and Core. Core’s `command_pending` currently has a Realtime wake; the receiver accepts its specified FCM kind when delivered.

The first wiring self-review’s five findings are fixed with regression coverage: owner-tap authority before queuing, retained attach review after notification focus loss, session admission independent of AI rules, isolated Life FCM configuration, and the instrumentation startup wait. The Kit patch files also pass whitespace checks without changing the applied source tree.

The second wiring self-review’s three findings are fixed: the shipping receiver gates legacy timer/reminder delivery and token storage by distribution, supported older Android versions receive failed futures without the API 31 helper, and a delayed authenticated notification read survives Activity focus loss until visible delivery. Each has a regression; the older Android device fixture is compiled but cannot run locally.

The first full `e2e-check` on `1c9f886` stopped before native compilation at the unchanged web-artifact provenance download (`curl` HTTP error 22). The identical attestation request subsequently returned HTTP 200; the previous smoke run verified that same pinned release. Verification remains intact. The full runs on `9b970d6` and `d95e203` subsequently passed APK build and installed package/WebView-origin emulator smoke; each revised head requests its own full check.

The third and final wiring self-review found three blockers. The live-page loss and unclassified-GET findings are fixed with the retained-seat, real Kit policy/guard and installed-shell checkpoint regressions above. No fourth self-review was run.

## Notes for Control

One final-review H4 finding remains outside the explicit scope: `android/gradle/verification-metadata.xml` lacks Room 2.7.2, SQLite 2.5.1 and required compiler/runtime transitive entries from the mandated current Kit pin. D5 approves Room, but Control’s path expansion omits this checksum file and `AGENTS.md` treats it specially. Its proposed additions were prepared from the pinned Kit’s approved metadata, and scope authorization was requested. The file and strict verification remain unchanged. A clean Canary Gradle build is expected to refuse these missing checksums; Community `e2e-check` does not compile that graph. This is an unresolved build finding, separate from the unavailable local SDK/Gradle suites and the non-blocking Core rollout. Per the explicit three-round limit, Ready lists this exact gap for Control.
