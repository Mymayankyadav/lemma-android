## Network guard packaged version 1.1.1

`app/browser/session/kit-guard.patch` now sets the guard extension's `manifest.json` `version` to `1.1.1` (was `1.1`). BB107 had set it to `1.0.1`; the kit pin refresh (lemma-android #87) kept `1.1` over it. Wave 2's AB74/A35 builds already carry a guard packaged as `1.1`, so a build with the BB107 source and the same version would not upgrade it; `1.1.1` is greater than both `1.1` and `1.0.1`, so every installed guard upgrades. Only that one line of the patch changed (its added line count is unchanged). No test pins the guard version.

Checked: `bash app/browser/session/prepare-kit.sh <cache> --offline` against a local clone of lemma-browser at `6bdd259` applies all twelve patches; the packaged manifest reads `"version": "1.1.1"`; `manifest_test.py` and `build-wiring.test.mjs` pass.
