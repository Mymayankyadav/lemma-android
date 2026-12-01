# Lemma Android

The initial app comes from an import of Lemma's `android/` tree and companion build sources with history. A1 in the personal OS plan requires the upstream N296 merge and owner decision D3 on retaining Capacitor.

Run the read-only source inventory against a local checkout and the agreed upstream commit:

```sh
./scripts/inspect-import-source.sh /path/to/lemma <commit>
```

The inventory checks that the commit resolves and contains an `android/` tree, then lists candidate companion files to review before filtering history. Confirm the N296 merge separately against the upstream record. Inspect the Android workflow, package scripts and Capacitor configuration for additional files needed to restore the build.

Perform the eventual history import in a fresh clone using `git filter-repo`. Build and smoke-test the `community` flavour against the pinned web assets. Keep the production application ID and the WebView origin `https://localhost/lemma/` for upgrade compatibility. The side-by-side community canary uses the `.canary` suffix. The plan calls for a JDK 21 and Android SDK 36 CI environment, with artifact hash and provenance verification after A3 supplies the pin file and verifier.

The application source, Gradle tasks and CI will come from A1–A3.
