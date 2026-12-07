# AF1 Gateway, Watch and Drive host, lookup service

[PR #23](https://github.com/Mymayankyadav/lemma-android/pull/23) contains A6, A8 and A11 in that order. This continuation uses agent `chat-036534#qo48` and keeps the existing branch `task/AF1-gateway-watch-drive-lookup`.

## Implementation and Done evidence

| Member | Implementation and verification |
| --- | --- |
| A6 | First-party enrollment of both A5 keys, checked command transport, private Realtime subscription, FCM routing entry point, A5 result signing and byte-preserving upload. Fake Core rejection tests, idle-window expiry, auth loss, the multi-window Stop drill, stalled Stop verification, enrollment receipts, and the real HTTP adapter are covered by the gateway host tests. [A6 evidence](A6.md) |
| A8 | Native session setup pane, visibility/lock/touch pause, Drive screen-on policy, scoped approvals, attach line with matching Copy/Open Claude text, guarded Kit adapter, and durable signed rule import. Fake-gateway tests cover start, attach, pause, explicit resume, stale completion, history opt-in, and exact immutable policy snapshots. [A8 evidence](A8.md) |
| A11 | Notification review and owner confirmation, single-use start ticket, private `specialUse` foreground service, ongoing Stop notification, 15/30/60-minute expiry, read-only Kit adapter and locked-device fallback. Host tests cover notification-to-window approval, Stop during renderer startup, lock cancellation, exact request binding, typed inputs, expiry, and the specified unpinned-v2 refusal. [A11 evidence](A11.md) |

## This continuation

- A6 independently expires idle permits and checks the signed-in session, revokes all local windows before host callbacks, bounds a stalled ownerless Stop check, verifies the returned enrollment public key, and rejects a signer that returns another context or JSON payload. The HTTP fixture uses `CoreCommandBackend` and `CoreAccess`, including account replacement during a response and the exact `result_json` and signature upload.
- A8 uses the same attach line for Claude's query prefill and Copy, rechecks visibility before returning delayed reads, enforces history opt-in locally, and recovers from a failed explicit resume. Imported A9 revisions are opaque one-use receipts, retained across tightening and reopening. Each rule snapshot keeps its own decisions and group membership.
- A11 reserves its cancellation slot before entering the renderer, validates the approved request identity, stops idle windows when the account or notification permission changes, and preserves the local Stop ordering. Its manifest and instrumentation fixture include the notification permission needed for the owner-visible Stop surface.

## Verification

The three member host suites and A5 result suite can run with the existing platform-36 Android stubs and `org.json:json:20240303`. This environment contains the Java compiler module but omits its `javac` launcher and `ct.sym`; local execution therefore compiles the same sources with `java --module jdk.compiler/com.sun.tools.javac.Main -source 17 -target 17`, then runs each test main with the JVM JSON jar first on the runtime classpath. This does not replace the normal `--release 17` compatibility check in the committed runners.

The PR body records the final local results and fresh full-diff self-review rounds. Device tests are not runnable here (no KVM). APK packaging, Gradle tests/lint, and the lookup fixture APK also require the missing full Android build toolchain. The existing `e2e-check` workflow checks the Community package and WebView origin; it does not execute AF1's lookup instrumentation fixture or exercise Watch/Drive activation.

## Exact remaining integration gaps for Control

1. **Shipping APK composition:** the current staging script does not copy `gateway/` or `app/lookup/`; the Gradle projects do not compile the session sources or merge the lookup manifest. App initialization does not install `AndroidLifeGateway`, the messaging receiver, or the lookup host. The production BrowserActivity does not display or drive the session pane. Required adjacent build, staging, manifest and initialization paths remain outside AF1's current Scope in `lemma-control/board/tasks.json`.
2. **Core phone authority:** Core PR [#1991](https://github.com/Mymayankyadav/lemma/pull/1991), inspected at `643d936e37434a974fd1432a83b93788495bd386`, deliberately leaves browser-session creation/state writes, `life_register_browser_attach`, and `life_phone_decide_access` restricted to `service_role`. Its SQL fixtures reject direct first-party app calls. Control must define the signed phone request and Core verification for those operations. The Android host requires an authenticated grant/session receipt and does not substitute a local approval for it. See Core's [phone integration boundary](https://github.com/Mymayankyadav/lemma/blob/643d936e37434a974fd1432a83b93788495bd386/docs/current/OS-F3.md#phone-integration-boundary).
3. **Guarded Kit composition:** `app/browser/kit.sha` still pins B7 (`b24d2581b961d550541a033d9d4619e52f601de6`). A8/A11 need the guarded Drive/lookup Kit APIs, a concrete host lifecycle composition, and the installed trusted recipe registry/audit destination. Changing the Kit pin, host patch, and existing BrowserActivity is outside the listed paths. Recipes themselves are excluded by A11's Not line.
4. **FCM registration and delivery:** Canary's Firebase values are blank. Core matches Life push tokens to the enrolled A5 app-device identity, while the existing timer registration uses the WebView device key. Core's unique token association must preserve timer delivery when Life enrollment is connected. Core currently broadcasts `command_pending` through Realtime; its FCM sender for that wake remains absent.

The pinned contracts still lack v2 lookup, so returning `unsupported` is the required behavior until an attested pin includes it. The locked-screen physical-phone result from B1 remains unverified; A11 retains **Unlock to let Claude read**.

The source and fake-server work above is present. The exact production gaps above remain; the installed beta flow cannot be described as complete while they remain.
