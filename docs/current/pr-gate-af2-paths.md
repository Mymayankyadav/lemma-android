## pr-gate covers the AF2 phone-data folders

`pr-gate` runs the Android build, JVM unit tests, lint and packaged-APK checks only when a PR changes a path in its filter. The filter now also lists `health/`, `usage/` and `mail/`, the three phone-data libraries AF2 (A13, A14, A12) adds. A later PR that changes only one of those folders still runs the Android checks. AF2 runs the libraries' unit tests, lint and the I9 mail check from `scripts/build-community-android.sh --checks`. Before AF2 merges, those folders do not exist on `main`, and this change does nothing.
