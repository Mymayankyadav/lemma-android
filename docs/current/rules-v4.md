## Rules v4: tasks from the lemma-control board, gate and merge bot (2026-12-04)

Coordination moved to https://github.com/Mymayankyadav/lemma-control:
- Control is the only writer of the board and the rules.
- The foreman there publishes `board/tasks.json`, which this repository's CI reads.
- `AGENTS.md` and `NEXT.md` now point there.

This repository now has core's gate and merge-bot design (`scripts/ci`, settings in `ci/gate.json`):
- `gate.yml` is the required check `gate`. It runs on `pull_request_target` from the base branch and reads the PR through the API.
- `pr-gate.yml` is the required check `pr-gate`. Its jobs run only with the `ready` label; adding the label dispatches it through `ready-label.yml`.
- `full-e2e.yml` is the once-per-PR full run. It reports the commit status `full-e2e` and retries once after an emulator boot timeout.
- `review-merge.yml` is the merge bot. It merges with `CI_BOT_TOKEN` once Ready and the order-signed approvals name the head (two for 🔒 tasks) and every check is green.
- In-flight PRs keep their titles. The board names them as their task's `pr`.
- Tests: `node --test scripts/ci/test/gate-rules.mjs scripts/ci/test/merge-rules.mjs` (19 tests).

Depends on:
- lemma-control being public. Otherwise `gate` fails with TASK-BOARD; the merge bot falls back to `CI_BOT_TOKEN`.
- the `CI_BOT_TOKEN` secret.
- the `ready` and `hold` labels.
- a ruleset on `main` requiring `gate` and `pr-gate`.

The former `community-android.yml` is now `pr-gate.yml`:
- its build, tests, lint and APK checks are unchanged, still limited to the same Android paths;
- the emulator smoke moved to `full-e2e`;
- `beta-canary.yml` is unchanged (decision BETA6 pending).
