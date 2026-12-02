# Lemma Android

Lemma's public Android host uses Capacitor. The community debug build packages the public web application at the N296 source pin and opens it at `https://localhost/lemma/`. Its application ID is `io.github.mymayankyadav.lemma`.

## Build and run

Use Linux with Git, Node 22.12 or newer in the Node 22 line, npm, JDK 21, and the Android SDK. Set `ANDROID_HOME` and install Android platform 36, build-tools 36.0.0, and platform-tools. Run from the checkout to build its committed Android sources against the pinned web sources and npm lockfile.

```sh
bash scripts/build-community-android.sh build/lemma-community-debug.apk
```

For the runtime check, start a fresh Android emulator and pass its serial from `adb devices`. The check installs the APK, starts Lemma, and reads the secure document URL and rendered app root inside its WebView. The build places the two source revisions in a JSON file beside the APK for the verifier.

```sh
node scripts/verify-community-android.mjs build/lemma-community-debug.apk emulator-5554
```

Use a disposable emulator with this debug APK. Its application ID matches the installed production app and the debug build uses the local Android debug signer.

The [A1 import record](docs/current/A1.md) covers the public source, history mapping, audit and exact-head validation. See [NEXT.md](NEXT.md) for the development queue.
