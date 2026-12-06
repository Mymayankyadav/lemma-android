# Lemma Android · agent rules (v4)

The rules are in https://github.com/Mymayankyadav/lemma-control/blob/main/RULES.md. Builders follow `roles/BUILDER.md`, reviewers `roles/REVIEWER.md`. Your task spec is `specs/<ID>.md` there. This file only adds facts about this repository. It changes only through a `rules:` PR by `Mymayankyadav`.

## Repository facts

- Capacitor host plus Java/Kotlin native modules; history imported from `lemma/android` (A1).
- Keep the production application ID `io.github.mymayankyadav.lemma`, the WebView origin `https://localhost/lemma/` (`androidScheme: https`, host `localhost`, start path `/lemma/`) and the upstream history. Canary keeps its own package and signer.
- Build: `scripts/build-community-android.sh`; unit tests and lint through Gradle. The emulator smoke runs once per PR on the approved head in `full-e2e`.
- Emulator check before Ready (Mayank, 6 Dec 2026): Codex and chat environments have no emulator. After a push, add the label `e2e-check` to run `full-e2e` (the emulator smoke) on your head in GitHub Actions. The merge bot accepts that result for that head. The label removes itself; add it again after your next push. At most one check per push.
- Security-sensitive modules (🔒 tasks need two approvals): `gateway/`, device keys (A5), the Watch/Drive host (A8).
- Never sign release builds here; signing lives only in `lemma-private` (D10).
- Protected paths (only a `rules:` PR by `Mymayankyadav`): `AGENTS.md`, `.github/**`, `ci/**`, `scripts/ci/**` and the APK budget `android/scripts/check-community-apk.mjs` (`ci/gate.json`). Changes to `package-lock.json`, `android/variables.gradle`, `libs.versions.toml`, `verification-metadata.xml`, or dependency lines in `package.json` or Gradle files, need a spec that names the dependency under `Dependencies:`.
- Security invariants: see `RULES.md`.

## CI (rules v4)

- `gate` runs on every push and takes about a minute. It checks:
  - the title is `<ID> <title>` and line 1 is `Task: <ID> · Agent: <name>`;
  - the task is known and open, with one PR per task;
  - the changes stay inside the spec's Scope;
  - protected paths and dependencies.
  When it fails, one PR comment names the rule and how to comply.
- `pr-gate` runs only with the `ready` label. When the PR changes the Android build, it runs `bash scripts/build-community-android.sh <apk> --checks` (vitest Android units, build, Gradle tests and lint) and the packaged-APK checks. It always runs the gate's own tests.
- After the approvals, the merge bot starts `full-e2e` once on that head (the emulator smoke: installed package and WebView origin), unless an `e2e-check` run has already posted `full-e2e` there.
- `beta-canary.yml` is unchanged until the Owner decides BETA6.
- CI merges when all of these hold:
  - `gate`, `pr-gate` and `full-e2e` are green;
  - Ready and the approvals name the head;
  - the PR has `ready` and no `hold`.
  Any push voids Ready and the approvals.
