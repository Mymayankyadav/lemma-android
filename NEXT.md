# Android development queue

| Item | Entry condition | Completion evidence |
| --- | --- | --- |
| A1 · History-preserving import | Money PR #1907 merged upstream and owner approves D3 (Capacitor) | Import reviewed paths from the merged commit, record the source SHA and history mapping, build the community variant, and verify package and origin in an emulator. |
| A2 · Port shell checks | A1 | Unit tests, lint, smoke build, forbidden-permission checks and the APK size check run in CI. |
| A3 · Pin upstream assets | A1 and upstream artifact publication | Verify asset hashes and provenance, then exercise compatible and incompatible bridge versions. |

Keep the bootstrap history when joining the reviewed, filtered upstream history. Integrate both histories on a topic branch and review the result before merging to main.
