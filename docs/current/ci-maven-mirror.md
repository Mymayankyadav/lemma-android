## CI fetches Maven Central through Google's mirror

Every CI job that runs Gradle (pr-gate, phone-walk, full-e2e, browser-device, beta-canary; release.yml is unchanged) first writes `~/.gradle/init.d/maven-mirror.gradle`, inlined in the workflow so older PR heads get it too. The script points any repository at `repo.maven.apache.org/maven2` (or `repo1.maven.org`) to `maven-central.storage-download.googleapis.com/maven2`, Google's mirror of Maven Central.

Reason: on 15 Dec 2026 Maven Central answered runners with HTTP 429, and lemma-browser B48's full device run failed twice before any test. The artifacts are the same, and nothing else changes: no dependency, version, repository list in the build, or other host. Google, Mozilla and the Gradle plugin portal are untouched. Local builds are unchanged.
Gradle checks every artifact against the verification metadata in `android/gradle/` as before.
