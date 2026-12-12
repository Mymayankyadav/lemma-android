# VP00 walk results: run A (old web pin) vs run B (web-2026.12.13 pin, v12 look)

Repo Mymayankyadav/lemma-android, workflow phone-walk, scope full, both emulators.

| Run | Branch / commit | Web build | Beta testing look |
| --- | --- | --- | --- |
| A 49020330674 | claude/vp00-rbiy 3c4d20a | 79bc4f896978 | earlier look (no data-v12), earlier dock (Today, Study, Money, Browser, More) |
| B 49020332934 | claude/vp00-pin-walk b5d2367 | b4300b0dae55 | v12 look, v12 bottom bar / rail (Today, Study, Calendar, Life, Progress) |

## Check counts (checks.json in each artifact)

| Run | Phone | Tablet |
| --- | --- | --- |
| A | 30/34 passed, 4 failed | 1/2 passed, 1 failed |
| B | 30/34 passed, 4 failed | 2/2 passed, 0 failed |

### Failures

Run A phone
- ab47-one-launcher: no shortcut "Browser"; the long-press menu shows only Phone data (1 launcher entry; shortcuts focus, phone_data).
- vp00-v12-nav: no v12 look (html has no data-v12); web build 79bc4f896978 predates the v12 look (Core OS-F7), nav is the earlier dock (Today, Study, Money, Browser, More).
- share-image-to-ask: missing "Shared JPEG image preview" and "Continue to Companion" (screen is black, no markers).
- share-jpeg-to-ask: same as share-image-to-ask.

Run A tablet
- vp00-v12-nav: no v12 look, earlier dock (Today, Study, Money, Browser, More) instead of the v12 rail.

Run B phone
- ab47-one-launcher: same as A (no shortcut "Browser"; only Phone data).
- share-image-to-ask: missing "Shared JPEG image preview" and "Continue to Companion".
- share-jpeg-to-ask: same.
- share-statement-to-lemma: missing "walk-statement.csv" (only the mini bubble id seen; blank card with floating globe bubble). This passed on A, so it is new or flaky on B.

Run B tablet: no failures.

## vp00-v12-nav

- A phone: FAIL (no data-v12; earlier dock Today, Study, Money, Browser, More).
- A tablet: FAIL (same, earlier dock instead of rail).
- B phone: PASS ("v12 look, the v12 bottom bar (Today current, Study, Calendar, Life, Progress); route /; bar "Today" (hub)").
- B tablet: PASS ("v12 look, the v12 rail (Today current, Study, Calendar, Life, Progress)").

So vp00-v12-nav fails on A and passes on B, on both devices, as expected.

## Durations (GitHub run/job timestamps)

| Run | Whole run | Phone job | Tablet job |
| --- | --- | --- | --- |
| A | 30m00s (20:07:49 to 20:37:49) | 29m54s | 12m13s |
| B | 30m38s (20:07:51 to 20:38:29) | 30m33s | 14m24s |

Both runs concluded success at workflow level (failed checks are recorded in checks.json, not as job failures).

## Notes

- crashes.txt is empty on both B devices.
- Frames captured on B: phone 18 (9 day, 9 night), tablet 16 (8 day, 8 night); frames.json reports ok for all of them.
- Whole runs on both pins show the same paint problem on web screens (see GAPS.md, "Other UI bugs").
