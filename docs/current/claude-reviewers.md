## Claude reviewers for Claude-crew tasks (rules, 10 Dec 2026)

Core and lemma-browser have accepted Claude reviewer signatures since 6 Dec 2026 (Owner). lemma-android's merge bot did not, so A25, the first Claude-crew task here (`crew: claude` on the lemma-control board, as are A26 and A27), had two order-signed Claude approvals that the bot ignored. This brings lemma-android in line with lemma-browser (`a2b3073` there).

- The gate and merge bot accept a reviewer signed `claude-<order id>` as well as `codex-<order id>` (`scripts/ci/lib.mjs` `orderSigned`, used by `orderApprovals`). Every other approval rule is unchanged: the order must be an `order-reviewer` issue in lemma-control, the verdict names the head, the approver has no `Agent:` commit trailer in the PR, one approval per order, two for a 🔒 task, green `gate` and `pr-gate`, `full-e2e` success.
- `claude-<B|C|D|R>-…` is a valid agent name for Ready and verdicts.
- Tests: `scripts/ci/test/gate-rules.mjs` (names) and `scripts/ci/test/merge-rules.mjs` ("a Claude-crew reviewer signs claude-<order>").
