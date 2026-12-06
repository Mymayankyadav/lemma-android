## Emulator check before review (`e2e-check` label)

Rules `rules:` PR, Mayank, 6 Dec 2026.

Why: Codex and chat environments cannot boot an emulator (no KVM). The emulator smoke therefore first ran after the approvals, in the merge bot's `full-e2e`, and a failure there needed a new review round.

What exists now:
- `.github/workflows/e2e-check-label.yml`: when the `e2e-check` label is added to a PR from this repository, the workflow removes the label and dispatches `full-e2e.yml` from the default branch for the PR's head commit. It never checks out PR code.
- The run is the normal `full-e2e` (community debug APK, installed package and WebView origin) and posts `full-e2e` on that head. For that head, the merge bot accepts the result and starts no second run. A failure stays a failure until a new push.
- `full-e2e.yml`: the `emulator-smoke` job, which runs PR code, now has read-only `contents` permission, because unapproved heads can now reach it.

The merge rules are unchanged: `full-e2e` must be green on the approved head.
