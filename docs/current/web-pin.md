## Web pin · `android/artifacts.lock`

Since 6 Dec 2026 the lock pins Core release [`web-2026.12.06.2`](https://github.com/Mymayankyadav/lemma/releases/tag/web-2026.12.06.2), built from Core `a64318e74d6c380bcccff302e819fa1b900d148d`. That revision passed Core's full suite on `main` and includes OS-L27: Android sign-in returns to `<app id>://auth/callback`, so Lemma Canary (A17) gets its own callback. Bridge version stays 1 (Core's `PlatformPort` is still version 1).

Checked before the bump: `sha256sum --check --strict SHA256SUMS` passed for all four assets; `gh attestation verify` passed for each against `publish-artifacts.yml@refs/heads/main` (SLSA provenance v1, GitHub-hosted runner); `provenance.json` records `source.revision` `a64318e…`; the packaged web app resolves the callback from `App.getInfo().id`.

To move the pin later: publish a Core release with `publish-artifacts.yml` (nightly, or dispatch with a revision on `main`), then set `tag`, `sourceRevision` and the four SHA-256 values from that release's `SHA256SUMS`, and set `bridgeVersion` to the release's `PlatformPort` version. `pr-gate` then verifies the release and builds with it.
