## Canary signer check reads apksigner 37 output (rules, P4)

- **What broke.** `scripts/build-community-android.sh --canary` checks the signed APK with the newest `apksigner` under
  `$ANDROID_HOME/build-tools`. GitHub's Ubuntu runner has build-tools 37.0.0. Its `verify --print-certs` names each signer
  by scheme (`V3.0 Signer: certificate SHA-256 digest: …`, `V2 Signer #2: …`, `V3.1 Signer …`). Build-tools 36 and earlier
  print `Signer #1 certificate SHA-256 digest: …`. The script read only the old form. So the first canary run
  (lemma-private run 47604228128) built and signed the APK, then found no digest and stopped with "Canary APK certificate
  does not match the requested signing key". The debug-certificate check had the same blind spot. The check failed
  closed, so no APK was published.
- **Now.** The script reads every `… certificate DN:` and `… certificate SHA-256 digest:` line in either form. The APK
  passes only when no signer is an Android debug certificate and every certificate digest is the requested key's.
  The digest is compared in lower case. The printed line is unchanged: `Signer #1 certificate SHA-256 digest: <hex>`.
- **Checked.**
  - `tests/unit/android/build-community-android.test.ts` covers build-tools 36 and 37 output, numbered signers, an
    upper-case digest, a build-tools 37 debug signer, a different signer, a second signer and a missing digest. All 20
    tests pass. Against the old script, the four tests that use the build-tools 37 form fail.
  - On a test APK, real `apksigner` 36.0.0, 36.1.0 and 37.0.0 each gave the same verdicts: canary-signed (v2, v2+v3,
    v1+v2) passes, debug-signed is rejected as debug, and two signers are rejected.
