# Android development queue

| Item | Entry condition | Completion evidence |
| --- | --- | --- |
| A1 · History-preserving import | Ready — [Money PR #1907](https://github.com/Mymayankyadav/lemma/pull/1907) merged; D3 (Capacitor) approved 2026-12-02 | Import reviewed paths from the merged commit, record the source SHA and history mapping, build the community variant, and verify package and origin in an emulator. |
| A2 · Port shell checks | A1 | Unit tests, lint, smoke build, forbidden-permission checks and the APK size check run in CI. |
| A3 · Pin upstream assets | A1 and upstream artifact publication | Verify asset hashes and provenance, then exercise compatible and incompatible bridge versions. |

Keep the bootstrap history when joining the reviewed, filtered upstream history. Integrate both histories on a topic branch and review the result before merging to main.

Minimum upstream ancestry for A1: `8df847d5040d87ec4f8d7ce4cb77a10b8f888c2e` (N296 merge). Pin a reviewed full-history source ref that includes this commit. The history import has not been performed; preserve the production app identity and `https://localhost/lemma/`, and keep canary separate. Use a disposable filtered clone and inspect the retained public history before publishing a topic branch. Do not change upstream `lemma/android` or its production pipeline during A1.
