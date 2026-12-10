## Web pin · `android/artifacts.lock`

Since 10 Dec 2026 (Beta 2) the lock pins Core release [`web-2026.12.10.2`](https://github.com/Mymayankyadav/lemma/releases/tag/web-2026.12.10.2), built from Core `5e0c3eb290b6ce33e22e277780807cdaf5bb3d71`. That revision passed Core's full suite on `main` and contains every Beta 2 Core task (the last, OS-L58, merged on 9 Dec). Bridge version stays 1 (Core's `PlatformPort` is still version 1). The pin before it was `web-2026.12.07.2` (Core `a595d23`, 7 Dec), and before that `web-2026.12.06.2` (Core `a64318e`, which added OS-L27's per-app sign-in callback).

Checked before the 10 Dec bump: `sha256sum --check --strict SHA256SUMS` passed for all four assets; each has a GitHub attestation from `publish-artifacts.yml@refs/heads/main` (SLSA provenance v1, run 48543408655); `provenance.json` records `source.revision` `5e0c3eb…`; and `node android/buildSrc/lemma-artifacts.mjs android/artifacts.lock` downloaded, hash-checked, provenance-checked and unpacked the release.

To move the pin later: publish a Core release with `publish-artifacts.yml` (nightly, or dispatch with a revision on `main`), then set `tag`, `sourceRevision` and the four SHA-256 values from that release's `SHA256SUMS`, and set `bridgeVersion` to the release's `PlatformPort` version. `pr-gate` then verifies the release and builds with it.
