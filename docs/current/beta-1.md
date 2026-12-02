# Beta 1 Android packaging

The draft PR adds a separate Lemma Canary package with Today, Life, Activity and event details over local sample data. It reuses the upstream Capacitor version, Android SDK configuration and Gradle wrapper at the fixed Money-containing commit listed in `beta/upstream.sha`. The app packages a standalone local entry page with a network-denying policy and excludes the production source, app links, services and integration plugins.

Run `node --test beta/tests/navigation.test.cjs` for local fixture navigation. Build and verify the package using [the Beta 1 instructions](../../beta/README.md). The packaged root and nested index files must match byte-for-byte so Capacitor can serve the extensionless launch path while keeping the relative assets under /lemma/. The hosted workflow checks the final APK package, launcher label, permissions, backup flag, intent filters, signature and checksums. Its emulator job uses the same run's APK and verifies its source and package commit before installing.

The preview uses a first-build debug signer. To distribute the APK, review the workflow run for the exact PR head and record its signature and digest. The private production signing pipeline and the installed production package remain separate. The emulated demo smoke supplements a side-by-side install and Android Back check on the target device.
