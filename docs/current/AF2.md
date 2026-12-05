# AF2 · Phone data

This PR builds A13 Health Connect, A14 screen time and A12 IMSc mail in that order. Each library builds from its own directory under the AF2 scope.

| Member | Verification |
| --- | --- |
| [A13](A13.md) | Nine tests cover the AndroidX aggregate fixture, date bounds, optional access, denied permissions and revocation. Android lint and AAR build passed. |
| [A14](A14.md) | Eleven tests cover usage events, permission denial, concurrent activities including multiple instances of the same class, skipped dates and a retry across midnight. Android lint and AAR build passed. |
| [A12](A12.md) | Fifteen JVM tests cover the local TLS IMAP fixture, read-only PEEK, IMAP-only packaging, encrypted storage, offline cleanup, login replacement, queued inbox results and the incremental UID checkpoint. Four I9 checks cover the checkout, the Canary flavor and the native and web bridge boundaries. Android lint and a forced AAR rebuild passed. |

A temporary APK built with the three libraries, Java 21 and merged dependency notices. Its manifest contains the Health Connect permissions and rationale activity, the Usage Access permission and the periodic IMAP job. The APK's DEX contains the Angus IMAP provider. The community APK check rejects that fixture's `PACKAGE_USAGE_STATS` permission.

The signed-in beta target is A17's `canary` flavor of the Android app, with the ID `io.github.mymayankyadav.lemma.canary`. A17 is open. P4 will build and publish that flavor, and OS-L27 supplies its separate OAuth callback. The current Community APK and the offline Canary Beta 1 preview both omit AF2. Community's packaged permission check rejects `PACKAGE_USAGE_STATS`. [A17 build](https://github.com/Mymayankyadav/lemma-android/pull/16) · [P4 release spec](https://github.com/Mymayankyadav/lemma-control/blob/main/specs/P4.md) · [OS-L27 sign-in](https://github.com/Mymayankyadav/lemma/pull/1998)

A16 installed the `LemmaLife` bridge in the Android app. Its `LifeBridgeFacade` still returns `unsupported` for Health, Usage and IMAP. Control needs to authorize changes to the Android Gradle settings, APK staging, Canary app and session wiring, settings entry points and the bridge dispatch so the flavor can load `health`, `usage` and `mail`. The mail boundary check passed on a temporary tree with merged A9 and A16, the published A17 Canary overlay and the AF2 libraries. [A16 merge](https://github.com/Mymayankyadav/lemma-android/pull/15) · [Installed bridge facade](https://github.com/Mymayankyadav/lemma-android/blob/17cb49c3185b28d739ea52ccdfdb2832e31c4652/android/app/src/main/java/io/github/mymayankyadav/lemma/bridge/LifeBridgeFacade.java) · [A17 overlay](https://github.com/Mymayankyadav/lemma-android/tree/a64165c4c2ac1a1c560d6d47b286f471c14fff81/android/app/src/canary)

The existing `pr-gate` runs web and JVM units, Android lint and the packaged APK checks when its path filter matches. The existing `full-e2e` runs the installed package and WebView smoke. Control needs to add the three library paths and I9 to the checks.

Core [OS-F1](https://github.com/Mymayankyadav/lemma/pull/1987) is open. Its migrations expose the mail index command and read-only daily Health and Usage tables. A13 and A14 still need an authenticated aggregate writer, including a stable key for selected-app rows and support for elapsed minutes on a 25-hour local day. A12 needs the deployed mail command, native session wiring and a confirmed TLS IMAP endpoint. The Owner checks the real mailbox on and off campus after merge.
