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

## Runtime verification CI repair

[Control’s 7 Dec 11:46 UTC note](https://github.com/Mymayankyadav/lemma-control/blob/960fe692a6a662723d85c709da2e24906818bae8/specs/AF1.md) adds `android/gradle/verification-metadata.xml` to scope and names exactly eight runtime components. The `pr-gate` run on `7654466` failed at `:app:processCanaryReleaseMainManifest`, resolving `:app:canaryReleaseRuntimeClasspath`: eight module files and three AARs lacked verification entries. This repair adds those 11 SHA-256 pins and the `room-common-jvm` runtime JAR pin needed by the release compile.

| Group | Version | Components |
| --- | --- | --- |
| `androidx.room` | `2.7.2` | `room-common`, `room-common-jvm`, `room-runtime`, `room-runtime-android` |
| `androidx.sqlite` | `2.5.1` | `sqlite`, `sqlite-android`, `sqlite-framework`, `sqlite-framework-android` |

The diff adds only these eight coordinates and 12 artifact hashes. The 540 existing components, all prior hashes and verification settings are unchanged. The entry names for the three AARs follow their published Gradle module variants (`room-runtime-release.aar`, `sqlite-release.aar`, `sqlite-framework-release.aar`); their Maven download names contain the Android module and version. Each new hash was checked against a fresh Google Maven download and the already pinned Kit metadata. The four fallback multiplatform metadata JARs, Room compiler and other transitive coordinates from the earlier broad proposal are not included. No dependency declaration or version changed.

The required generation command was attempted from `android/`:

```sh
./gradlew --no-daemon --write-verification-metadata sha256 :app:dependencies --configuration canaryReleaseRuntimeClasspath
```

It failed before project configuration because the Gradle 8.14.3 wrapper download returned `java.net.SocketException: Network is unreachable`. The subsequent strict Canary release manifest/compile attempt below failed at the same bootstrap step:

```sh
./gradlew --no-daemon :app:processCanaryReleaseMainManifest :app:compileCanaryReleaseJavaWithJavac
```

Consequently these entries are independently verified published hashes, not locally generated Gradle output. No successful local Canary build is claimed. The environment also lacks the complete Android SDK/build-tools, a usable full JDK installation and KVM. Per Builder’s unavailable-suite instruction, these limitations are recorded for CI instead of holding Ready or changing verification/signing requirements.

Available checks pass: all 12 added hashes match downloaded artifacts and the pinned Kit; binary names and hashes match the published `.module` variants; an additive XML comparison confirms exactly eight new coordinates and preserves every existing component/configuration byte; the 27 gate/merge/artifact tests and `git diff --check` pass. The PR body records this repair’s pushed head and its requested `e2e-check`. The three prior wiring self-review rounds remain complete; this is the narrowly ordered checksum CI repair, not a fourth wiring review.

Nothing remains in the authorized runtime-entry edit. Full release-classpath Gradle generation, strict Canary compilation and on-device verification remain unrun locally for the stated environment reasons; the Ready-triggered `pr-gate` is the remaining build validation.

## Annotation-processor verification CI repair

[Control’s 7 Dec 12:07 UTC note](https://github.com/Mymayankyadav/lemma-control/blob/204dba7886c8b5133ea901654f692569f2f4304e/specs/AF1.md) names Room `room-compiler:2.7.2` and its complete build-time annotation-processor classpath under A6’s dependencies. The [PR gate on `69efaeb`](https://github.com/Mymayankyadav/lemma-android/actions/runs/47815138839/job/146615339893) failed at `:browser-shell:javaPreCompileRelease` while verifying `:browser-shell:releaseAnnotationProcessorClasspath`.

This repair adds exactly the **54 missing artifacts across 32 coordinates** from that failure: **22 JARs, 15 POMs and 17 Gradle module files**. They include Room compiler/processing/ANTLR/migration, Kotlin metadata and KSP, JavaPoet/KotlinPoet, Guava and its parent, AutoValue, SQLite JDBC, and the remaining resolved build-time dependencies. These pins describe the existing processor classpath; no dependency version or declaration changes. No production code or Kit pin changes.

Every new hash matches the pinned Kit and the primary published bytes: nine files from Google Maven and 45 from Maven Central. The 22 JARs were streamed and hashed, and 32 cached primary POM/module files were rehashed. There were no mismatches or unavailable primary artifacts. The exact CI list is used as the allowlist: no unrelated entries from the earlier broad preview are included. All **548 existing components**, including the preceding 12 runtime hashes, and the verification configuration are byte-for-byte unchanged. Removing the 32 added component blocks reproduces the `69efaeb` file exactly.

Generation now targets the whole release task so it can encounter runtime, compile and annotation-processor classpaths together:

```sh
./gradlew --no-daemon --write-verification-metadata sha256 assembleCanaryRelease
```

The command was attempted and failed at the Gradle 8.14.3 wrapper download with `java.net.SocketException: Network is unreachable`, before project configuration or classpath resolution. After the entries were added, the requested whole-release build was also attempted:

```sh
./gradlew --no-daemon assembleCanaryRelease
```

It failed at the same bootstrap step. No successful local Gradle generation, full release assembly, or assurance that every release classpath has passed is claimed. The workspace also ran out of disk during scratch evidence preparation; deleting our downloaded compiler ZIP cache freed space without deleting checkouts or unpushed work. The full SDK/build tools and KVM remain unavailable. Verification and signing gates are unchanged; no release key was used.

Available verification: `AF1_PROCESSOR_VERIFICATION_PASS` confirms exactly the 54 CI tuples and single hashes from the immutable Kit pin, primary-byte matches, 32 additive coordinates, preserved previous components/configuration and an otherwise identical XML file. The 27 gate/merge/artifact tests and `git diff --check` pass. This scoped checksum repair follows the already completed three wiring self-review rounds; no fourth full review was run. The PR body records the new head and its one `e2e-check` request. Under Builder’s unavailable-suite instruction, Ready lists both blocked Gradle commands and leaves the whole strict build to CI.

## Gateway compiler-input CI repair

The [community-android failure on `12d742e0`](https://github.com/Mymayankyadav/lemma-android/actions/runs/47820532648/job/146633645562) reached `:gateway:compileReleaseJavaWithJavac`. Its compiler inputs included `LifeBridgePlugin` and app-bound adapters from `bridge/native`, although `gateway/build.gradle` already declared an Android source-set allowlist. Those source-set patterns did not constrain the actual compilation.

This continuation chooses **option (a)**. The same allowlist now applies directly to `JavaCompile` tasks: gateway packages plus `PolicyEditStatement`, excluding `AndroidPolicyEditKeys`. That preserves gateway production sources and A5 keys, and shares only the plain-Java `PolicyEditStatement` and `PolicyEditVerifier` from `bridge/native`. The package patterns also cover the existing gateway test namespace. `LifeBridgePlugin` and its Capacitor/app-security adapters no longer enter gateway compilation. The existing `:app` bridge fixture and app-local `LifeBridgeFacade` remain their host; gateway never calls the plugin, so no interface is needed. Option (b) would require a circular dependency because `AndroidAppSecurity` lives in `:app` and Canary already depends on `:gateway`.

The only build edit is in `gateway/build.gradle`. There are no new project or external dependencies, verification-metadata changes, runtime-source changes or Kit pin changes.

### Validation in this continuation

From `android/`, the requested build and gateway/app unit tasks were attempted together:

```sh
./gradlew --no-daemon :gateway:compileReleaseJavaWithJavac :app:assembleCanaryRelease \
  :gateway:testReleaseUnitTest :app:testCommunityDebugUnitTest :app:testCanaryReleaseUnitTest
```

The exact Gradle tasks used by `scripts/build-community-android.sh ... --checks` were also attempted, with the gateway compile/unit tasks appended:

```sh
./gradlew --no-daemon \
  :app:testCommunityDebugUnitTest :app:lintCommunityDebug :app:checkDistributionManifests \
  :app:testCanaryReleaseUnitTest :app:lintCanaryRelease \
  :health:testDebugUnitTest :health:lintDebug :usage:testDebugUnitTest :usage:lintDebug \
  :mail:testDebugUnitTest :mail:lintDebug :app:assembleCommunityDebug \
  :gateway:compileReleaseJavaWithJavac :gateway:testReleaseUnitTest
```

Both attempts stopped at the Gradle 8.14.3 distribution download with `java.net.SocketException: Network is unreachable`, before project configuration or compilation. `bash gateway/test/run-host-tests.sh` stopped at its explicit `ANDROID_HOME` prerequisite: this workspace has no Android SDK. The available Java runtime includes the compiler module, but not a complete JDK installation/Java 17 release metadata; disk space was about 154 MB. No installation retries or signing/verification bypass were attempted. The community CI command tests/lints Canary release and assembles Community debug without private Canary signing. No local Gradle build, APK assembly or gateway/app Gradle unit pass is claimed. Device tests are not runnable here (no KVM).

Available checks:

- **PASS:** `TMPDIR=<writable-temp> node --test scripts/ci/test/gate-rules.mjs scripts/ci/test/merge-rules.mjs android/buildSrc/lemma-artifacts.test.mjs app/browser/session/test/build-wiring.test.mjs` — 28 passed, 0 failed; the pinned-Kit cache/tamper fixture was skipped because its local repository is absent.
- **PASS:** `bridge/web/port.test.mjs` — 74 tests in the combined bridge run. `android/app/src/test/js/bridge-compatibility.test.mjs` could not load because `jsdom` is not installed; its startup error is an unavailable suite, not a passing test.
- **PASS:** compile the actual `PolicyEditStatement`, `PolicyEditVerifier`, `RulesRelaxationStatement` and `LocalKeyRegistration` plus the existing `RulesSignatureTest` using `java -m jdk.compiler/com.sun.tools.javac.Main -source 17 -target 17 -sourcepath ''`, with no Android, Capacitor or app-security classpath. Running `RulesSignatureTest gateway/keys/test/vectors/rules-v1.properties` reports `A5_RULES_HOST_PASS` for golden bytes, purpose separation, field mutations, DER, SPKI, key pinning and lifetime. This checks the shared Java boundary; it is not an Android Gradle build.
- **PASS:** `git diff --check`; the continuation changes only the gateway build file and A6/AF1 evidence notes, within scope.

Self-review: one fresh review of this CI repair, zero blocking findings; the three preceding wiring review rounds remain historical. The review independently checked the 28 selected Java sources, exclusion of all six app-bound bridge classes, clean/incremental task filtering and Gradle's empty default sourcepath. The PR body records the pushed head. Nothing remains in the compiler-input edit. Full Android build/unit/lint validation remains for the existing CI gates under `BUILDER.md`'s unavailable-suite rule.

## Control's three remaining B1 repairs (7 December 2026)

Agent: `chat-036534#qo48`. Pulled `task/AF1-gateway-watch-drive-lookup` before editing and built directly on reviewer commit `ce6ee54a78e692b3b0e27f6ee27690ee07d63f2d`. Its terminal-event seat disposal, paused expiry and Open Claude chooser changes remain intact. This continuation addresses the remaining findings from the 15:19 and 15:21 UTC review comments.

| Finding | Repair and regression |
| --- | --- |
| Delayed Stop invalidated a current-epoch window | Pending consent is canceled immediately; verified epoch controls bound windows. Failed Stop verification revokes everything. `CommandGatewayTest.stopPushFollowsVerifiedEpochAfterBinding` and `ownerlessStopWhenPolicyIsUnavailable` exercise the shipping dispatch boundary. |
| Same-phone Open Claude prevented attach approval | Local execution stays paused, while unbound Core `waiting_for_chat` remains eligible for its separate request. Verified owner return resumes the original seat without an unbound state promotion. `CoreTransportTest.samePhoneAttachSurvivesBackgroundPause` follows Core's state and signed-release transitions. |
| Blank-page Start consumed approval before mount | Shared HTTPS-page validation runs before Core authorization. A compact page-selection state preserves the exact request and setup until a fresh Start. Parser, installed-entry and native setup fixtures cover refusal and retry. |

The exact requested host suites all pass against real Android API 36, JDK 21 (`--release 17`) and the existing JSON dependency:

```sh
bash gateway/test/run-host-tests.sh
bash app/browser/session/test/run-host-tests.sh
bash app/lookup/test/run-host-tests.sh
```

Results: `A6_GATEWAY_PASS`, `A6_CORE_TRANSPORT_PASS`, `A6_LIFE_ENROLLMENT_PASS`, `A8_SESSION_PASS`, `A8_RULE_STORE_CONCURRENCY_PASS`, and `A11_LOOKUP_PASS`. The B1 attach regression fails with the original phone-operations class and passes with the repair; restoring the early global Stop revoke fails the new Stop assertion. The pinned-Kit staging and installed network checks also pass (10 tests).

The first fresh repair-review round identified one additional pending-consent path: lookup captures the no-argument gateway authorization. The fix gives all gateway authorizations a separate pending generation, canceled before Stop verification, and atomically checks it when binding a receipt. Its regression fails before the fix and checks both sides of current-epoch verification. Bound windows continue to follow the verified epoch. The subsequent fresh review and exact-head build results are recorded in the PR body.

The Kit rule-fence and retained-seat suites pass, as do all 19 gate/merge unit tests. Direct compilation against real Android/Gecko/Room APIs covers the Kit core/shell, Canary browser host, installed gateway and the native fixtures; it is not a packaged build or device run.

Full PR-gate build/lint results and the independent check of this ordered repair are recorded in the PR body on the published head. New A8 instrumentation fixtures must not be confused with the narrower Community full-e2e smoke. The three prior full wiring self-review rounds remain closed; this continuation does not reopen unrelated Harden notes.

Only A6/A8 production and test paths and their allowed evidence notes change. No server code, dependency declaration, verification metadata, protected path or Kit pin changed. Nothing left for the three ordered repairs.
