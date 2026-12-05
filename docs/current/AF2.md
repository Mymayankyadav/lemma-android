# AF2 · Phone data

This PR builds A13 Health Connect, A14 screen time and A12 IMSc mail in that order. Each library builds from its own directory under the AF2 scope.

| Member | Verification |
| --- | --- |
| [A13](A13.md) | Nine tests cover the AndroidX aggregate fixture, date bounds, optional access, denied permissions and revocation. Android lint and AAR build passed. |
| [A14](A14.md) | Eleven tests cover usage events, permission denial, concurrent activities including multiple instances of the same class, skipped dates and a retry across midnight. Android lint and AAR build passed. |
| [A12](A12.md) | Fifteen JVM tests cover the local TLS IMAP fixture, read-only PEEK, IMAP-only packaging, encrypted storage, offline cleanup, login replacement, queued inbox results and the incremental UID checkpoint. Three I9 checks cover the checkout and the native and web bridge boundaries. Android lint and a forced AAR rebuild passed. |

A temporary APK built with the three libraries, Java 21 and merged dependency notices. Its manifest contains the Health Connect permissions and rationale activity, the Usage Access permission and the periodic IMAP job. The APK's DEX contains the Angus IMAP provider. The community APK check rejects that fixture's `PACKAGE_USAGE_STATS` permission.

The current AF2 scope excludes the Android apps' Gradle settings, build staging, session adapters and navigation. Both current APKs build without the AF2 classes. The community APK policy rejects Usage Access. Canary Beta 1 stages its own offline host. Its verifier allows one launcher activity and only its own AndroidX receiver permission. Control needs to select the intended host and authorize the build, session and permission changes for it. [Community build](../../scripts/build-community-android.sh) · [Canary build](../../beta/build.sh) · [Canary verifier](../../beta/verify.py)

A9's Life bridge is merged under `bridge/`. Its dispatch still reports the health, usage and IMAP methods as unsupported, and its APK registration and staging are pending. The AF2 scope also excludes those bridge paths. The mail boundary check passed against a temporary tree containing the merged A9 sources and the AF2 libraries. [A9 hand-off](https://github.com/Mymayankyadav/lemma-android/blob/dab0ae990f2e4310c8828a74fa5076ef67b94e31/docs/current/A9.md)

The existing `pr-gate` runs web and JVM units, Android lint and the packaged APK checks when its path filter matches. The existing `full-e2e` runs the installed package and WebView smoke. Control needs to add the three library paths and I9 to the checks.

Core [OS-F1](https://github.com/Mymayankyadav/lemma/pull/1987) is open. Its migrations expose the mail index command and read-only daily Health and Usage tables. A13 and A14 still need an authenticated aggregate writer, including a stable key for selected-app rows and support for elapsed minutes on a 25-hour local day. A12 needs the deployed mail command, native session wiring and a confirmed TLS IMAP endpoint. The Owner checks the real mailbox on and off campus after merge.
