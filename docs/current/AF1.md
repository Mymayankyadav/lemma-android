# AF1 Gateway, Watch and Drive host, lookup service

PR #23 contains A6, A8 and A11 in that order. [AF1 pull request](https://github.com/Mymayankyadav/lemma-android/pull/23)

| Member | Implementation and verification |
| --- | --- |
| A6 | First-party key enrollment, command validation, Realtime/FCM routing points, A5 result signing and upload retry. The fake Core covers expiry, replay, binding, Stop and upload failures. [A6 evidence](A6.md) |
| A8 | Supervised setup, lifecycle, guarded Kit command adapter, attach code, approval storage and signed rule import. The fake gateway covers pause, resume, attach and stale completion. [A8 evidence](A8.md) |
| A11 | Notification approval, private `specialUse` service, lookup transport, expiry and Stop. Host tests pass and the notification-to-service emulator fixture builds. [A11 evidence](A11.md) |

## Remaining integration

- The AF1 path list omits Android Gradle and staged-build wiring, the existing Activity and manifest entry points, and the Kit pin. The APK currently excludes the new sources and service manifest. The production browser is still pinned to B7.
- Core OS-F3 PR #1991 supplies first-party claim and signed result routes. Android needs owner-authenticated session lifecycle, attach registration, and access approval operations. The underlying RPCs use `service_role`. Core also needs an FCM `command_pending` sender.
- Canary does not have FCM configuration. The lookup and attach notifier matches the device key attached to the token against the A5 app-device key. Existing timer registrations use the WebView device key. Production wiring needs to preserve timer delivery while binding the phone to its enrollment.
- The installed contract pin still lacks v2 lookup, so this pin requires an `unsupported` lookup reply.
- The local build passed the 68 Android web unit tests. The Canary Gradle phase stopped at a 403 fetching GeckoView from Mozilla Maven. Device tests not runnable here (no KVM).

The review and emulator checks for the installed features require the integration above before Ready.
