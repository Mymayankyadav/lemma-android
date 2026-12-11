## A27 Companion transport

- Agent: chat-273491#ct27
- Branch: `a27/companion-transport`
- Android base: `8154113c78bec6326d642c1c2545574da52096cf`
- Kit pin: `03b8c589770f35c6279b848e1e17c4f6595daad1`

### Delivered

A signed-in Canary Personal browser on API 30 or later can submit an explicit owner Hand-off Send to Core. The host admits only the current, ordinary, visible, unlocked page. The Kit retains its private-tab, Never Ask, capture and owner gesture checks. Signed-out and unsupported devices retain local drafts. No dependency, flag, Kit pin, permission, or protected gateway source changed.

At Send, the transport captures the owner’s revocable intent and first-party auth session, obtains the real Life device enrollment, and asks `life_cobrowse_send_context(p_session,p_device)` for its current generation and attachment version. Core accepts a phone-proposed UUID for an unbound Hand-off. The transport requires a null attachment version for this flow. Retrying the same page/group can reuse the reserved UUID while the original owner intent remains current.

The enrolled A5 P-256 key signs the SHA-256 digest of the exact UTF-8 upload with domain `lemma.cobrowse-upload.v2\0`. The inner statement binds owner, device, upload UUID and session. The existing A5 code adds the outer frame once. The adapter verifies the DER signature against the enrolled public key. The fixed first-party device edge receives the original string in `upload_json` plus `signature_der_base64`. Redirects are disabled. A capture or owner message requires HTTP 204. A turn requires HTTP 200 and the single wrapped turn object, which the Kit validates. Other responses fail.

Each disclosed HTTPS page needs a current, verified source READ. The HTTP upload goes to Core under its separate owner-authorized signature contract. The phone verifies permanent owner site/group rules, active Core site entries, local pending revocations, and the actual decision from the pinned Kit. For custom sources it requires the same active, durable grant on both phone and Core, including its exact statement, two signatures and enrollment pins. The transport refuses an unrelated supervised session, invalid binding, changed rules revision, unavailable policy or access that requires further approval. Verification surrounds signing and repeats before opening the upload socket. A final turn rechecks every previously committed capture ID’s source. The existing Core site-list RPC can queue inventory synchronization.

An observer’s close and owner visibility loss synchronously revoke the local Send; during I/O, the owner UI checks the local Stop intent and visible mount every 200 ms. The application discards revoked replies and disconnects a canceled request. Core separately checks its own Stop generation and attachment at commit. Device timing remains unmeasured.

### Live and downstream dependencies

**Live remains blocked.** Core emits B34 Say and ViewStep as ordinary protocol-v1 ACT. The installed `CommandGateway.check` rejects every Watch/ACT before claiming or distinguishing its step types. The existing owner-confirmed Watch/Drive setup also closes Personal features and suspends their Gecko shell before mounting a separate supervised seat. Creating a code, consuming ATTACH locally, or reusing Drive gives no confirmed Personal attachment. The adapter therefore issues no Companion Live offer, replays no confirmed attachment, and delivers no Say or ViewStep on this base. The existing native supervised Attach controls and code-instruction flow are unchanged.

The OS-L59 owner-message wire is implemented behind a matching confirmed session/version check. The Kit’s local event payload becomes top-level `id` and `message: {text, capture_ids}`, with the event ID in the upload-ID signature slot. It accepts 1–2,000 Unicode code points and at most four canonical capture UUIDs. Signed Live delivery cannot be exercised until the Watch/Personal route exists. The matching Core implementation is on `task/OS-L59-owner-message` (observed `2351555c`); the original Core main contract accepted only captures and turns.

**An uploaded turn does not launch a chat on this branch.** A26’s outbound `openChat` still returns false. Opening an A23 inbound text/JPEG draft through B41 also requires Control’s later Kit integration. No alternate route or newly elevated privilege was introduced.

### Files

- `app/browser/src/canary/java/io/github/mymayankyadav/lemma/browser/features/BrowserCompanion.kt` changes one transport argument. The new sibling files `CompanionRelay.kt`, `CompanionRequest.kt`, and `CompanionUploadWire.kt` implement Send lifetime, endpoint exchange and exact request binding.
- `BrowserActivity.kt` exposes the existing current Personal mount, foreground, guarded-seat and native site-access checks to the transport. `android/app/src/canary/.../CanaryLifeRuntime.java` supplies the same first-party session reader used by Life.
- Under `app/browser/session/src/main/`, `SiteAccessBinding.kt` verifies permanent policies and grants, `CompanionGrantReads.java` reads exact first-party grant records, and `CompanionUploadSigner.java` performs the restricted Keystore operation.
- `CompanionUploadSignerTest.java` and `CompanionGrantReadsTest.java` are Canary app JVM tests. `CompanionHostInstrumentation.kt` invokes new `CompanionWireChecks.kt` in the existing browser-host device runner. All pre-existing assertions remain.

### Verification and Control

At source head `0b82eb61be3253f9a1a9aae0ecc7d4463c1bb7e3`, **all four committed JVM test methods passed** in an isolated OpenJDK 21 host harness using JUnit 4.13.2 assertions and JSON-Java 20240303. An annotation-based runner executed the actual test methods. Android/Keystore, gateway connection and HTTP linkage used throw-only host substitutes. Production frame, A5 primitives, signed grant records, wire readers and proof matching ran on the JVM. No HTTP, enrolled hardware signing, Android SDK build, Gradle task, Kotlin compilation or device test ran in that harness.

The independent Core frame calculation and JVM output match all 143 bytes for exact UTF-8 input including multibyte scalars and a terminal LF. The tests verify an actual P-256 signature and reject changed bytes, exchanged identifiers and malformed Unicode. They also reject a changed rule revision, defaults revision, borrowed supervised session, revoked grant or changed source/statement/signatures/pins. The browser-host on-device fixture additionally covers owner-message bounds, wrong authority, idempotent bytes and response shapes. Independent source review found no remaining source-policy blocker on the reviewed checkpoint. The complete source diff passed `git diff --check`. Root separately ran nine source-manifest checks on the earlier installed-transport checkpoint `5925ff8`.

Control should run the normal Canary app JVM tests and browser-host device runner with its Android SDK and installed test artifacts:

```sh
cd android
./gradlew :app:testCanaryDebugUnitTest :browser-host:connectedCanaryDebugAndroidTest
```

On an enrolled phone, confirm a capture receives 204, a Hand-off turn receives and validates the 200 reply, and rejected or revoked authority sends no protected body. Exercise background, lock, private tabs, pending site and group restrictions, cross-tab captures, an in-flight local Stop and measured one-second response. Control owns the Watch view-only admission/Personal lifecycle decision, Kit integration, and outbound chat delivery.
