# Phone walk datasets and expected results

Owner, 12 Dec 2026: "Do the emulator walk before release and see the results match with the expected behaviour.
Create example datasets for testing everything like how webpage loading and other important things."

The phone walk (`.github/workflows/phone-walk.yml`, `scripts/ci/phone-walk.mjs`) builds a debuggable Canary, boots an
Android 35 emulator (1080 x 2400, 420 dpi) and walks the app. This folder holds what the walk compares against:

| Path | What it is |
| --- | --- |
| `fixtures/` | A small fictional website and its server, for page loading checks |
| `datasets/` | Files the walk (and the Owner, by hand) shares to the app |
| `checks.json` | One entry per check: steps, expected result and the machine check |

Everything here is fictional: no real people, places, accounts or secrets.

## The fixture site

```
node walk/fixtures/serve.mjs          # port from WALK_PORT, default 8765, on 0.0.0.0
```

Node 22 built-ins only. Every request is logged to stdout as one JSON line (`method`, `path`, `query`, `status`, `ms`,
`complete`, plus `fields`, `bytes` or `waited` where they apply). A TLS handshake on the plain-http port (a browser that
tried `https://`) is logged as method `TLS?`. The workflow writes the log to `build/walk-fixtures.log` and the artifact
keeps it.

| Page or route | Marker | Used for |
| --- | --- | --- |
| `/index.html` | `WALK-INDEX-OK` | Links to everything |
| `/article.html` | `WALK-ARTICLE-OK` … `WALK-ARTICLE-END` | About 1500 words with headings, a table, an inline SVG figure and links: Reader view, Listen, scrolling |
| `/hindi.html` (`lang="hi"`) | `WALK-HINDI-OK` | Translate |
| `/form.html` | `WALK-FORM-OK` | Username and password with `autocomplete` attributes, posting to `/echo` |
| `/table.html` | `WALK-TABLE-OK` | A fictional harvest table to ask about |
| `/links.html` | `WALK-LINKS-OK` | Links to the article, a download, a missing page, an unreachable address and example.com |
| `/images.html` | `WALK-IMAGES-OK` | Five inline SVGs and `/walk-tiles.png` (under 1 KB) |
| `/long.html` | `WALK-LONG-OK` … `WALK-LONG-END` | 150 paragraphs: scrolling and the address bar folding |
| `/slow?ms=N` | `WALK-SLOW-OK` | Answers after N ms (default 4000, at most 60000) |
| `/redirect?to=/article.html` | | 302 to a path on the same site |
| `/status/404`, `/status/500`, any missing path | `WALK-STATUS-404-OK`, `WALK-STATUS-500-OK` | The site's own error pages |
| `/download?mb=N` | | N MB of zeros as `walk-download-Nmb.bin` (attachment, 1 to 20) |
| `/drip` | `WALK-DRIP-OK` … `WALK-DRIP-DONE` | HTML in parts over 5 s |
| `/echo` (POST) | `WALK-ECHO-OK` | Lists the field names it received; values are never shown or logged |

Every page has a stable `<title>` (`Walk · Article` and so on) and its marker line near the top, so a UI dump shows
which page is on screen.

### How the emulator reaches it

The workflow starts the server on the runner. The walk's first fixture check (`fixture-origin`) opens
`http://10.0.2.2:8765/index.html` (the emulator's alias for the host) and, if the server never sees it, sets
`adb reverse tcp:8765 tcp:8765` and tries `http://localhost:8765/index.html`. The walk uses the address that worked for
every later check; the summary's "Fixture site" line and `walk.json` (`fixture`) say which. If neither works over plain
http, that check fails and says so (that is a finding, not a walk problem).

What the code says before any run: the browser is GeckoView; its normal profile allows plain http
(`HTTPS_ONLY_PRIVATE`: https-only in private tabs only), and the mini browser uses the same Gecko runtime. An address
typed without a scheme gets `https://` (lemma-browser `AskRouting.addressBarInput`), so the walk types or links full
`http://` addresses for fixture pages. Result on GitHub's runner: see "Findings" below.

## Datasets

| File | Shared to | Check | Expected |
| --- | --- | --- | --- |
| `share-text.txt` | Add to Lemma Canary; Ask Claude | `share-text-to-lemma`, `share-text-to-ask` | Several lines starting `WALK-SHARE-TEXT:`; the app shows the text |
| `share-link.txt` | Add to Lemma Canary | `share-link-to-lemma` | One link to the fixture article |
| `share-image.png` | Ask Claude | `share-image-to-ask` | A 480 x 320 PNG (17 KB); Ask Claude shows its preview |
| `walk-notes.md` | Add to Lemma Canary (study source) | `share-notes-to-lemma` | Markdown notes; Lemma offers them as a source |
| `walk-handout.pdf` | Add to Lemma Canary (study source) | `share-pdf-to-lemma` | A one-page PDF; Lemma offers it as a source |
| `walk-statement.csv` | Add to Lemma Canary (Money) | `share-statement-to-lemma` | A fictional bank statement in INR; Lemma offers it to Money |

Why these: `MainActivity`'s share filters and `ShareIntake` accept text and links, study sources (`.pdf`, `.tex`,
`.md`) and Money files (`.csv`, `.tsv`, `.xls(x)`, JPEG, PNG, WebP); the Canary's `AskClaudeShareActivity` accepts text
and one image. There is no other import or open flow in the Android host (the browser's own downloads and file pickers
need no dataset), so nothing else is here.

The walk pushes `datasets/` to `/data/local/tmp/walk/` on the emulator. Text is shared with `EXTRA_TEXT`. A file is
copied into the app's cache (it is debuggable) and shared as a `content://<package>.fileprovider/cache/walk/<file>` URI,
which the app can read like a URI another app granted it.

By hand on a phone: copy the files to Downloads, open them in Files and use Share, choosing Add to Lemma Canary or Ask
Claude.

## checks.json

Each entry has `id`, `build` ("canary"), `tasks`, `steps` and `expected` in plain words, and `check`, the machine check.
`{origin}`, `{host}` and `{hostname}` stand for the fixture site as the emulator reaches it.

`check.kind` says how the walk runs it:

| Kind | What the walk does |
| --- | --- |
| `origin` | Finds the fixture address (above) |
| `page` | Opens `url` in the browser with a VIEW intent (`open: "view"`, the way a link opens) or types `text` in the address bar (`open: "type"`), then polls the UI dump and the server log until `ui` and `server` hold or `timeout` (default 20 s) runs out. `during` checks a dump taken early (`loading: true` wants a progress bar, Stop or Loading page). `scroll` swipes up that many times and then checks `afterScroll`. `actions` type into the page and `afterActions` checks the result |
| `download` | Opens the download, taps Save in Download file?, then wants the file in `/sdcard/Download` or a saved notice, and the server to have sent the whole file |
| `peek` | Opens the mini browser with `LemmaLife.browserPeek` (as the Lemma bar does) and checks `ui`; `back` presses Back once and checks the activity in front and the dump |
| `launcher` | Counts launcher entries, reads the Canary's shortcuts (`dumpsys shortcut`) and long-presses the icon in All apps |
| `pane` | Compares the bottom of the browser's session pane with the top of the navigation bar |
| `chrome` | Sets Beta testing in the app, lets the host copy it to the browser kit, opens a page and checks the chrome; `above` compares two views' tops |
| `phone-data` | Calls `LemmaLife.phoneDataOpen`; if that does not open the screen, starts the Phone data shortcut's target |
| `share` | Shares a dataset (above) and wants `resumed` in front and `ui` on screen |

A `ui` block: `all` (every text must appear in some node's text or content description, ignoring case), `any` (at least
one), `none` (none), `exact` (a node labelled exactly so), `ids` and `noIds` (view ids, `a|b` for either). A `server`
entry matches a logged request by `method`, `path`, `status`, `complete` and `fields`; `anyOf` lists alternatives.

## Results

Each check is a step in the walk. It records `expected` and `actual` (what the dump and the server log showed) and fails
when they differ; the walk goes on either way. The summary table has an Expected column, and `checks.json` in each
`phone-walk-<attempt>` folder of the artifact lists every check with its result.

## Findings

Filled in from the walk runs on this branch; see the last run named in the hand-off.
