# AF2 · Phone data

This PR builds A13 Health Connect, A14 screen time and A12 IMSc mail in that order. Each library builds from its own directory under the AF2 scope.

| Member | Verification |
| --- | --- |
| [A13](A13.md) | Ten tests cover the AndroidX aggregate fixture, date bounds, optional access, denied permissions, revocation and background consent across accounts. Android lint and AAR build passed. |
| [A14](A14.md) | Twelve tests cover permission denial, overlapping activities, same-class activity handoffs, skipped dates, a retry across midnight and consent across accounts. Android lint and AAR build passed. |
| [A12](A12.md) | Seventeen JVM tests cover the local TLS IMAP fixture, read-only PEEK, IMAP-only packaging, encrypted storage, offline cleanup including interrupted writes, login replacement, shared scheduling, queued inbox results and the incremental UID checkpoint. Five I9 checks cover the checkout, the Canary flavor, shared bridge assets and the native and web Life bridge. Android lint and a forced AAR rebuild passed. |

A temporary APK built with the three libraries, Java 21 and merged dependency notices. Its manifest contains the Health Connect permissions and rationale activity, the Usage Access permission and the periodic IMAP job. The APK's DEX contains the Angus IMAP provider. The community APK check rejects that fixture's `PACKAGE_USAGE_STATS` permission.

A separate fixture confirmed the packaging minimum. Android's manifest merger rejected the AF2 dependencies at API 24 and included all three settings activities at API 26.

The merged A17 `canary` flavor is the signed-in beta target, `io.github.mymayankyadav.lemma.canary`. Control published the signed stock `canary-20261206-3` build and recorded the Owner's successful sign-in after installing it alongside production. The app currently sets `minSdk` to 24. The three AF2 AARs require 26, so staging them requires `minSdk` 26 or higher for Canary. Screen time checks for API 28 before it offers setup. Community's packaged permission check rejects `PACKAGE_USAGE_STATS`. [A17 merge](https://github.com/Mymayankyadav/lemma-android/pull/16) · [P4 verification](https://github.com/Mymayankyadav/lemma-control/blob/main/specs/P4.md)

Control's merged artifact pin uses the signed `web-2026.12.06.2` release at Core revision `a64318e74d6c380bcccff302e819fa1b900d148d`. AF2 includes that pin and the approved Canary signer check from Android main. The bundled device script contains OS-L27 and derives the OAuth callback from the installed app ID. AF2 still needs its own installed-device checks and authenticated Core writes after the libraries are staged. [Approved Android pin](https://github.com/Mymayankyadav/lemma-android/pull/19) · [Canary signer check](https://github.com/Mymayankyadav/lemma-android/pull/20) · [Pinned web release](https://github.com/Mymayankyadav/lemma/releases/tag/web-2026.12.06.2) · [OS-L27 merge](https://github.com/Mymayankyadav/lemma/pull/1998)

A16 installed the `LemmaLife` bridge in the Android app. Its `LifeBridgeFacade` returns `unsupported` for Health, Usage and IMAP. The merged Canary build stages `android/`, and its Gradle settings omit `health`, `usage` and `mail`. Control needs to scope the Android Gradle settings, build staging, Canary app and session wiring, settings entry points and the bridge dispatch. All five mail boundary checks passed in the AF2 checkout with A16 and A17 merged. [A16 merge](https://github.com/Mymayankyadav/lemma-android/pull/15) · [Installed bridge facade](https://github.com/Mymayankyadav/lemma-android/blob/3987c3ca6f7f98457604e0f3dc0dfc1bd5c92961/android/app/src/main/java/io/github/mymayankyadav/lemma/bridge/LifeBridgeFacade.java) · [Canary staging](https://github.com/Mymayankyadav/lemma-android/blob/3987c3ca6f7f98457604e0f3dc0dfc1bd5c92961/scripts/build-community-android.sh)

The existing `pr-gate` runs web and JVM units, Android lint and the packaged APK checks when its path filter matches. The existing `full-e2e` runs the installed package and WebView smoke. Control needs to add the three library paths and I9 to the checks.

Core [OS-F1](https://github.com/Mymayankyadav/lemma/pull/1987) is open. Its migrations expose the mail index command and read-only daily Health and Usage tables. A13 and A14 still need an authenticated aggregate writer, including a stable key for selected-app rows and support for elapsed minutes on a 25-hour local day. A12 needs the deployed mail command, native session wiring and a confirmed TLS IMAP endpoint. The Owner checks the real mailbox on and off campus after merge.
