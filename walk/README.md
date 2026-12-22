# Phone walk datasets and expected results

Owner, 12 Dec 2026: "Do the emulator walk before release and see the results match with the expected behaviour.
Create example datasets for testing everything like how webpage loading and other important things."

The phone walk (`.github/workflows/phone-walk.yml`, `scripts/ci/phone-walk.mjs`) builds a debuggable Canary, boots an
Android 35 emulator (1080 x 2400, 420 dpi) and walks the app. For v12 parity (VP00) it also captures every screen and
menu, by day and by night, on the phone and on a tablet emulator (2360 x 1640, 320 dpi: 1180 x 820 dp, the v12 tablet
frames' size), each next to its v12 frame; see "Parts, devices and modes" and "screens.json" below. This folder holds
what the walk compares against:

| Path | What it is |
| --- | --- |
| `fixtures/` | A small fictional website and its server, for page loading checks |
| `datasets/` | Files the walk (and the Owner, by hand) shares to the app |
| `checks.json` | One entry per check: steps, expected result and the machine check |
| `screens.json` | Every screen and menu the walk captures, how to reach it and its v12 frame, or why the walk cannot reach it |
| `screens/` | The screens pass: the catalogue's checks, plan and merge (`catalogue.mjs`), the walk on the device (`pass.mjs`), the in-page helpers (`web-helpers.js`, `crawl.mjs`), native layout findings (`findings.mjs`) and PNG reading (`png.mjs`) |
| `test/` | `node --test` tests for all of it; no device |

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
| `/media.html` | `WALK-MEDIA-OK` | A muted, looping video drawn on a canvas, with controls and a Watch full screen button: the media menu, picture-in-picture, full screen |
| `/dialogs.html` | `WALK-DIALOGS-OK` | Buttons for an alert, a confirm, a prompt and a location request: the page's dialogs and the permission prompt |
| `/handout.pdf` | | `datasets/walk-handout.pdf` as `application/pdf`: the browser's PDF view |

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
| `share-image.jpg` | Ask Claude | `share-jpeg-to-ask` | The same picture as a JPEG (7 KB), to tell a PNG problem from a share problem |
| `walk-notes.md` | Add to Lemma Canary (study source) | `share-notes-to-lemma` | Markdown notes; Lemma offers them as a source |
| `walk-handout.pdf` | Add to Lemma Canary (study source) | `share-pdf-to-lemma` | A one-page PDF; after Show file names, Lemma offers it as a study source |
| `walk-statement.csv` | Add to Lemma Canary (Money) | `share-statement-to-lemma` | A fictional bank statement in INR; after Show file names, Lemma offers it as a bank or card statement |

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
| `pane` | Compares the bottom of the browser's session pane with the top of the navigation bar; with the v12 look (A32), where the pane shows only during setup, it opens the setup from the Menu's Watch with Claude row and compares the setup sheet (`setup`: its buttons) |
| `chrome` | Sets Beta testing in the app, lets the host copy it to the browser kit, opens a page and checks the chrome; `above` compares two views' tops |
| `phone-data` | Calls `LemmaLife.phoneDataOpen`; if that does not open the screen, starts the Phone data shortcut's target |
| `share` | Shares a dataset (above), taps `tapIfPresent` if it shows, and wants `resumed` in front and `ui` on screen. Before and after, it backs out and taps Discard changes on a left-over draft, so each share starts clean |
| `nav` | With Beta testing on, reads the app's navigation from its WebView and wants the v12 look (`html[data-v12]`), the navigation `phone` or `tablet` names (`bar`: `nav.v12-nav`; `rail`: `nav.v12-rail`) and exactly `items` in order; then taps every item (the others, then the first again) where it is on screen and wants it to be the only current one (`aria-current="page"`) with the hub bar (`header.v12-appbar[data-tier=hub]`) titled with its name |

A `ui` block: `all` (every text must appear in some node's text or content description, ignoring case), `any` (at least
one), `none` (none), `exact` (a node labelled exactly so), `named` (a node whose name contains the word, as "Go back"
for Back; with `within`, only inside that view id), `ids` and `noIds` (view ids, `a|b` for either). After `scroll`,
`afterScroll` uses `gone` and `shown`: GeckoView keeps nodes for text scrolled off screen, so these look at whether a
node's centre lies between the browser's top and bottom chrome, not at whether the text is in the dump.

After a launch, a relaunch or a share the walk shoots twice, 3 s apart (`<name>` and `<name>-settled`), because the
first shot can land during the window transition. It notes how many colours each shot has; a second shot that still
looks blank while the UI dump has the page is an app paint problem, not a walk problem. A `server`
entry matches a logged request by `method`, `path`, `status`, `complete` and `fields`; `anyOf` lists alternatives.

## Parts, devices and modes

VP00 (v12 parity, 12 Dec 2026). With Beta testing on, a web build with the v12 look (Core OS-F7, #2171) replaces the
earlier dock (Study, Money, More, Today, Browser) with the v12 navigation: Today, Study, Calendar, Life and Progress, a
bottom bar on a phone and a rail from 900 CSS px. The walk reads which navigation the app shows (`appLook` in the
script) and taps that one:

- `vp00-v12-nav` (kind `nav`) checks the v12 navigation and visits every hub. When the app still shows the dock, the
  check fails and says so, and the earlier `dock-*` steps run as before.
- The browser opens from the app as its Browser item and More › Open Browser do, with `LemmaLife.browserOpen` (the dock's
  Browser item when there is a dock), not from a dock item the v12 navigation does not have (`browser-from-app`, and
  the night step).

The v12 look needs the web build the APK carries (`android/artifacts.lock`; the setup step and the summary's "Web build"
line name its Core commit) to include #2171. Until Control moves that pin, `vp00-v12-nav` fails and the app screens are
captured in the earlier look; the browser's v12 chrome needs only Beta testing (A28). The summary's "Browser kit" line
names `app/browser/kit.sha`.

A run is split into jobs so each fits its time limit. `WALK_PART` says what a job walks, `WALK_DEVICE` on which emulator,
`WALK_MODES` in which modes (`both`, `day`, `night`) and `WALK_FILTER` which screens (ids, or prefixes ending in `*`,
comma separated, as `browser-menu*,phone-data`). The workflow's inputs `scope`, `devices` (both, phone, tablet), `modes`
and `filter` make the plan (`--plan`): one job per part, device and mode, each with its own artifact.

| Part | What a job walks | Minutes |
| --- | --- | --- |
| `checks` | Every step and check in `checks.json`, by day (its night step is one of them). On a tablet only the start (launch, Beta testing, the example workspace, `vp00-v12-nav`, `fixture-origin`): the other checks are phone checks | 100 |
| `web` | The `web` screens of `screens.json`: every route of the app, its tabs, sheets, dialogs, drawers, menus and popovers | 175 |
| `browser` | The `browser` screens: the browser, its sheets, menus, panels, the mini browser and the fixture pages that bring up page tools | 120 |
| `native` | The `native` screens: Phone data, Health, Screen time, mail, the share screens, the launcher and its shortcuts, tiles, notifications and system prompts | 90 |
| `frames` | Only the screens with a v12 frame for the device, of every area | 150 |

Scope `full` is checks, web, browser and native; `screens` is web, browser and native; the others are one part each.
Without `WALK_PART` the script walks the checks and then every screen in one go (`WALK_SCOPE=frames` still means
`frames`), which is what a local run does.

A screens job starts as the checks do (launch, Beta testing, the example workspace, `vp00-v12-nav`, `fixture-origin`).
Then, for each of its modes (`cmd uimode night no` / `yes`), it turns the screen the frames' way (a phone upright, the
tablet on its side), sets the density so the screen is as wide in dp as the frames (443 dpi on the 1080 px phone:
390 dp; the tablet keeps 320), restarts the app with Beta testing on and the example workspace (the host copies Beta
testing to the browser kit), and walks its screens (step `screens-<mode>`). Afterwards the density and the night mode
go back. Screens that clear the app's data (`open.fresh`) go last; the walk reinstalls the APK with its permissions
after them, and restores the app whenever its process died, so one screen does not spoil the next.

`WALK_DEADLINE` (Unix seconds; the workflow sets it 12 minutes before the job's limit) makes every step after it fail as
"skipped: the walk ran out of time" and lists every screen not walked yet as unreached (`out-of-time`), so a slow run
still writes `screens.json` and its summary and keeps its artifact. A skipped check counts as failed, never as passed.
When the emulator stops answering, the screens left are unreached (`device`). If the first attempt fails and time is
left, the second gets the first attempt's `screens.json` (`WALK_DONE`) and walks only what the first did not reach.

Without a device: `node scripts/ci/phone-walk.mjs --check-data` checks `checks.json` and `screens.json` (every field,
and that some screen reaches every route of Core's App.tsx), `--plan` prints the jobs, and `--report` merges the jobs'
`screens.json` files in `build/screens-index` into one, with its summary. The workflow's plan job runs `--check-data`,
`node --test 'walk/test/*.test.mjs'` and `--plan` before the build; its report job runs `--report` after the walks and
keeps the result as `phone-walk-<sha>-screens`.

## screens.json

One entry per screen or menu. A later v12 parity task adds the screens it changes, with the steps its row in the parity
map names, and dispatches the walk with a `filter`. `routes` lists Core's App.tsx routes (an entry must reach each);
`desktopOnly` the v12 frames with no phone or tablet screen.

| Field | What it is |
| --- | --- |
| `id` | Lower case letters, digits and dashes; unique; names the files (`screens/<mode>/<id>.png` and `.xml`) |
| `area` | `web`, `browser` or `native`: the part that walks it |
| `name` | Plain words, for the summary |
| `family`, `frames` | The v12 frame family (lemma-control `parity/v12.md`) and its frame per device, `{"phone": "<frame>", "tablet": "<frame>"}` (`v12/png/<day\|night>/<frame>.png` in assets-v12); a screen without a frame is captured all the same |
| `devices` | Only on these devices (default both) |
| `open` | How the screen starts, one of the kinds below |
| `ready` | A `ui` block (as in checks) to wait for before the steps |
| `steps` | Actions, in order (below) |
| `expect` | What must hold before the capture: a `ui` block, and for the app's page `web` (`layer`: a sheet, dialog or menu is open or not; `route`: a regex on the route; `text`: a regex on the page's text). When it does not hold the screen is unreached (`failed`), and the walk still saves what was on screen |
| `settle`, `timeout` | How long to wait before the capture without `expect` (ms), and how long `ready` and `expect` may take |
| `after` | Actions that leave the screen, run once it opened, even when the capture failed |
| `tabs` | Also capture each tab inside the screen (`<id>--<tab>`) |
| `crawl` | How many (at most 12) controls of the page, or of the open layer when `expect` wants one, that no entry names to open: each is captured (`<id>--<label>`) and closed again; never one that deletes, signs out, stops or pays |
| `discover` | For a browser or native screen: capture each row or item the last step opened that no entry names (`menu`, `tab-menu`, `link-menu`, `image-menu`, `selection`, `media-menu`, `mini-menu`, `rows`) |
| `covers` | Other entries' ids this capture also shows |
| `secure` | The window sets `FLAG_SECURE` (Ask Claude): the screenshot is black by design and the UI dump is the capture |
| `unreached`, `kind` | Why the walk cannot reach the screen: `no-screen` (the app draws none yet), `needs` (an account, a live session, a build flag the APK does not have), `state` (a state after a change the walk does not make) or `variant` (another sample of a captured screen). Listed in every summary, never skipped |
| `note` | Anything else |

`open` kinds (`{origin}` is the fixture site as the emulator reaches it):

| Kind | What the walk does |
| --- | --- |
| `{"nav": "Life", "route": "/life"}` | Brings Lemma to the front, closes what was left open, and taps the item in the v12 navigation (or the dock); without one, goes to `route` |
| `{"route": "/settings?section=appearance", "demo": "1"}` | Goes to the app's hash route as a link inside the app would; `demo` switches the demo first (`?demo=…`, checked in `sessionStorage`) |
| `{"browser": "{origin}/article.html"}` | Opens the browser from the app on that page (`LemmaLife.browserOpen`) |
| `{"view": "{origin}/article.html"}` | Opens the page in the browser with a VIEW intent, the way a link from another app does, in a fresh browser task (`--activity-clear-task`: the app's own task keeps its state); the walk closes all tabs every 12 pages (the browser keeps 24) |
| `{"peek": "{origin}/article.html", "mode": "float", "over": "/"}` | Opens the mini browser as the Lemma bar does (`float`, `dock` or `full`) over that route |
| `{"bridge": "phoneDataOpen", "options": {}, "session": "fake", "resumed": "...", "activity": "..."}` | Calls that `LemmaLife` method from the app (`session`: `fake` gives the host a stand-in session first, `clear` signs it out), waits for `resumed` and, if it did not open, starts `activity` |
| `{"activity": "<class>", "action": "...", "data": "...", "resumed": "..."}` | Starts one of the app's activities |
| `{"share": "share-text.txt", "as": "text", "to": "lemma"}` | Shares a dataset (as the checks do) to Add to Lemma Canary (`lemma`) or Ask Claude (`ask`); the walk backs out and discards the draft afterwards |
| `{"launcher": "drawer"}` | The launcher: `drawer` (All apps) or `menu` (the Canary icon's long-press menu with its shortcuts) |
| `{"fresh": "welcome"}` | Clears the app's data and starts it: `welcome` or `sign-in` |

Actions, each an object with one of these keys. On the app's page (through its WebView, matching names by regex):
`click` (a button or link, `nth`, `in` a layer), `follow` (a link to a detail page, `from` these routes), `type`
(`{"type": "...", "in": "<field>"}`), `press` (a key), `show` (scroll a control into view), `scroll` (`top`, `bottom`,
`down`), `query` (add `a=b` to the route), `reload` and `route`. Native: `tap`, `tapId`, `tapNamed`, `longPress`, `text`,
`address`, `swipe`, `key` and `wait`, as in checks; `menu` (a row of the browser's Menu, expanded or scrolled to);
`agent` (`watch` or `drive`, the Menu's Watch with Claude and Let Claude drive); `session` (`fake` or `clear`); `call`
(a bridge method, `LemmaLife.x` or `LemmaNative.x`, with `args`; `nowait` for one that waits on a system prompt);
`timer` (`running`, `paused`, `clear`: the focus timer's notification); `grant` and `revoke` (`usage`, `health`,
`notifications`); `tiles` (`add`, `remove`: the quick settings tiles); `shade` (`notifications`, `quick-settings`,
`close`). `optional: true` lets a step that finds nothing pass with a note. `--check-data` rejects any other key or
value.

What a run writes, in each `phone-walk-<attempt>` folder (`screens.json`) and merged by the report job: one row per
screen, device and mode with `id`, `name`, `area`, `device`, `mode`, `family`, `frame`, `compare` (the frame's path in
assets-v12, `v12/png/<mode>/<frame>.png`), `status` (`reached` or `unreached`), `kind` and `reason` when unreached,
`how` (how it was reached, in words), `png` and `xml` (`screens/<mode>/<id>.png` and `.xml`; an unreached screen keeps
a capture of where the walk stopped), `shot` (`ok`, `blank`, `secure`, `unread`), `route` (an app screen's route),
`findings`, `notes` and `seconds`. A capture of something no entry names has `discovered` (the id of the screen it
was found on). A reached screen with `explored: false` was cut short while the walk looked inside it (its menus, rows
or tabs), so a second attempt walks it again. `summary` gives the counts (reached, unreached by kind, with a frame,
without, discovered, blank, findings), and `routes` the App.tsx routes the run reached and any it did not (only when a
job walked every web screen). In the report's merged `screens.json` each row also has `source`, the job's
`screens.json` it came from (its `png` and `xml` are in that folder of the job's artifact); a reached capture wins over
an unreached one of the same screen, device and mode.

Findings are the layout problems a capture shows, grouped by rule with examples. On the app's page
(`web-helpers.js`, `measure()`): `target-44`, `unnamed-control`, `cut-off`, `overlap`, `text-12`, `maths-16`,
`one-bar`, `bar-height`, `icon-22`, `hub-name`, `mark`, `overflow-x`, `broken-image`. On a native screen
(`findings.mjs`, from the UI dump): `target-48`, `unnamed`, `off-screen`, `under-bars`, `overlap`, `blank`. The summary
lists every unreached screen with its reason and the captures with findings.

## Results

Each check is a step in the walk. It records `expected` and `actual` (what the dump and the server log showed) and fails
when they differ; the walk goes on either way. The summary table has an Expected column, and `checks.json` in each
`phone-walk-<attempt>` folder of the artifact lists every check with its result; `screens.json` lists the screens.

## Findings

Filled in from the walk runs on this branch; see the last run named in the hand-off.

- Run 48982697989 (ec30fb2) and run 48985494184 (baf244f): the fixture site loads over plain http; the server log had
  every expected request.
- `ab47-one-launcher`: the Canary has no Browser shortcut (the shortcuts gated on `@bool/lemma_browser_enabled` are
  dropped). App bug, lemma-android #57; the check stays failing until the app is fixed.
- Run 48991300749 (f06363b): 28 of 33 checks passed.
- `share-image-to-ask` and `share-jpeg-to-ask`: Ask Claude says "This image could not be prepared." for the PNG and
  the JPEG alike, so it is not the format. App bug, lemma-android #59.
- Blank screens: after the example workspace opens, at night and after a relaunch or a PDF or CSV share, the screen is
  still one colour 3 s later while the UI dump has the page. App bug, lemma-android #58 (AB58).

### A36 guarded Drive check

The browser-device workflow runs the `a36-hard-sites` component from `walk/device-runners.json`
with the Canary browser-host test APK installed. Run the same verification with
`INSTRUMENT_OUTPUT=build/runners/a36-hard-sites/instrument.txt node walk/drive/hard-sites.mjs build/runners/a36-hard-sites`.
The result file `a36-hard-sites.json` names each catalogue check and its guarded evidence.
The verifier reads the raw instrument result without running another session. The test starts a disposable Gecko profile, two HTTPS origins, an Owner-approved Drive and
a scripted client using the installed v3 adapter. For each scene the client checks for a ready page
without its effect, sends guarded actions, then reads the changed page. Every receipt must be applied.
The booking scene also checks a heading from the readable second origin. A final read checks
a table, captions, ordinary and wrapping labels, plus a password field. The command fails if
an ordered effect, the subsequent semantic checks or the overall Android pass is missing.

Each `check.nativeEvidence` and matching screen’s `nativeEvidence` name the registered runner and both ordered markers. Only the
browser-device result for the same head, device and mode settles the nine `a36-<scene>` checks.
The verifier compares every ID, passed status and marker pair with the catalogue. The generic
phone walk may identify the native runner. An HTTP response or a fresh VIEW cannot prove an effect.

## The signed-in walk

`signed-in/` walks the app as a signed-in person (A53). The ordinary walk uses the example workspace, which has no server:
Drive tasks, workflows, Money, the Inbox and the phone's enrolment are missing there or drawn as errors. This walk has all
of them, for one made-up person, Asha Rao (`asha.rao@walk.test`). There is no account and nothing of it outside the
machine it runs on.

How it works: the app is not changed. On the runner, core's own database, sign-in service and functions run in Docker
(`supabase start`) with core's migrations. A small proxy answers HTTPS for the app's server name with a certificate made
for that run. On the emulator, that name means the runner, and that run's authority is trusted. The app signs in through its
own "Continue with Google"; the proxy stands in for Google's page only, and the local sign-in service gives the app its
code. The phone then enrols itself through the app's native code, with a screen lock and the emulator's test fingerprint.

| File | What it does |
| --- | --- |
| `job.sh` | Everything in order on a Linux machine with Docker and `/dev/kvm`; it stops what it started |
| `apk.sh` | Builds the walk's two packages: the debug walk build with the web app of the given core commit, and the instrumentation test APK with `android/` |
| `stack.mjs`, `certs.mjs`, `proxy.mjs` | The disposable server, that run's certificate and the front door |
| `seed.mjs`, `seed/` | The made-up person's data; the same rows on every run, dated around today |
| `phone.mjs`, `check.mjs` | A stand-in phone that checks the stack before an emulator starts |
| `runner.mjs` | The account that owns the emulator reaches the runner and nothing else |
| `emulator.mjs` | Closes the emulator, proves it from inside, then installs the app |
| `walk.mjs`, `device.mjs`, `page.mjs` | Opens the app, signs in and takes the pictures |
| `screens.json`, `screens.mjs` | The list of screens and the words it may use |
| `test/` | `node --test 'walk/signed-in/test/*.test.mjs'`; no device, Docker or network |

**Closed first, app second.** The stack, the emulator's account on the runner and the emulator itself each get a barrier
before the program behind it starts, and each barrier is looked at from the inside: the app's server name must answer with
this run's code, and every address outside must be refused. On the emulator this is done as root, by an ordinary app (its own
network code and a WebView) and, once the app is installed but before it is first opened, as the app's own user. The first
thing that is not so ends the job with one line that starts `signed-in walk:`. `walk.mjs` starts only with that proof, and
looks at the emulator's firewall again before each screen.

**The pictures.** Each entry of `signed-in/screens.json` is walked in the light and in the dark look. `needs` names earlier
entries it goes on from. A step has one word:

| Word | Meaning |
| --- | --- |
| `hash`, `click`, `select`, `show` | In the app's page: open a route, press a control by name, choose from a list, bring a text into view |
| `page` | Open a page of the fixture site in the browser |
| `menu` | Open the browser's Menu and tap that row |
| `tap`, `see`, `scroll`, `press` | A native control: tap it, wait for it, scroll to it, press it long |
| `type`, `key`, `wait` | Type into a field, press `back`, `enter` or `home`, wait some milliseconds |
| `finger` | Touch the emulator's fingerprint sensor |
| `task` | `fill`: an assistant joins the task that was just made on the phone, writes, adds files, and another asks to join |
| `shot` | Take a picture: `id`, `name`, and `of` when the window is protected |

A control is `{"id": …}`, `{"name": …}` or both; `a|b` is either, and `~` in front of a name means "contains". There are no
positions, so a changed layout does not need a changed list.

Windows that Android protects (private tabs, a new task, participants) are black in a screenshot, and stay so in every build.
For these, `"of": "app"` or `"of": "private"` asks a helper in the test APK, which runs inside the app's own process, to let
the app's views draw themselves into a file. The picture carries a strip that says so, and the walk reports a problem if the
window is not protected. The helper is in no app: `apk.sh` fails if it finds it there.

**By hand**, on a Linux machine with Docker, KVM, the Android SDK and the Supabase CLI 2.122.0:

```
bash walk/signed-in/apk.sh --core ../lemma --out build/signed-in-apk
bash walk/signed-in/job.sh --core ../lemma --apk build/signed-in-apk --only today,drive-thread
```

The results are in `build/signed-in/shots`: the pictures, `report.json`, `summary.md` and `logcat.txt`. Drive requests end
after half an hour, so the seed makes them again before each look. The emulator's clock is not moved, because the server
accepts a phone's signed reports only within five minutes of its own time.
