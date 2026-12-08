## Production release workflow (P2, rules, 8 Dec 2026)

`.github/workflows/release.yml` builds the real app, `io.github.mymayankyadav.lemma`, as `communityRelease` with A22's `--release` option. It runs only for a `release-v<n>` tag that points at a commit on `main`. Tag ruleset 29007378 lets only the Owner create, move or delete such tags. The job runs in the `release` environment, which holds the production key (D10, revised 8 Dec 2026) and waits for the Owner's approval on every run.

The build script checks the certificate against the production pin before and after signing. The workflow then checks again:
- exactly one signer, with certificate SHA-256 `fcd9af06…5196`;
- the package name and versionCode `300000 + run number`;
- the packaged permissions and the size budget (`check-community-apk.mjs`).

It publishes `Lemma.apk` and `SHA256SUMS` as a private release with the same tag in `lemma-private`, using the environment secret `PRIVATE_RELEASE_TOKEN` (a fine-grained token with Contents read and write on `lemma-private` only). Nothing is published in this public repository. The APK installs over the current app and keeps its data, because the key is the same.
