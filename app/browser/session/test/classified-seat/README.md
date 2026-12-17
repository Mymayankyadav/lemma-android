# Classified Drive seat compatibility check

The candidate patch in the session directory adds the opt-in A36 entry
`runClassified` and the task-bound `runBoundClassified` entry for A38.
It preserves the existing `run` and `runBound` signatures. Only the consecutive
steps with the original binding may prepare references together. The first
stale position stops the batch and preserves completed receipts.

This patch is staged outside the shipping patch list. The reference B52
revision predates BB107 and BB109. Do not move the application pin back to it.
Recheck against the integrated B52 revision and run device checks before adoption.

## Reproduce the JVM tests

Use JDK 21, Gradle 8.13, Node and Python 3. Run from an Android clone containing
the historical pin commit. Set LEMMA_BROWSER_KIT_REPOSITORY to an absolute path
to a Kit clone containing the B52 commit and GRADLE_HOME to the unpacked distribution.
Use a temporary export so the active checkout and cache remain unchanged.

```bash
set -euo pipefail
work=$(mktemp -d)
git archive 2e65dc98221569022b2ba622b7fa652899020c51 app/browser/session | tar -x -C "$work"
echo bf9e1c48ac4327a89407bf739c76b1dc4bdd2726 > "$work/app/browser/kit.sha"
base=$(bash "$work/app/browser/session/prepare-kit.sh" "$work/cache" --offline)
test "$(git -C "$base" write-tree)" = 8d122af17dae7186eee6e8e7a82953f07294f1cf
python3 app/browser/session/test/classified-seat/check.py "$base" "$GRADLE_HOME"
node --test app/browser/session/test/build-wiring.test.mjs
```

The harness applies the seat delta to a temporary copy, extracts production
methods and compiles them with the Kit's runners and original JVM policy.
It simulates browser, payment transport, scheduler and review callbacks.
It does not exercise the installed policy evaluator, Android UI or live Gecko.
The wiring tests exercise the current shipping pin separately.
