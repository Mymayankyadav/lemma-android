# A33 round 1: v12 frames vs emulator captures (run B, web-2026.12.13 pin)

Source: run 49020332934 (lemma-android claude/vp00-pin-walk b5d2367), web build b4300b0dae55, Beta testing on (v12 look). Frames: lemma-control assets-v12, v12/png/{day,night}/. Side-by-side images (v12 frame left, emulator capture right) are in pairs/ (named `<device>-<mode>-<frame id>.png`).
Rules applied (A33 Method): data/content differences, status bar, keyboard, system sheets and Mindful/Goals "Coming soon" are not gaps; frame bugs are noted and not copied.

## Important limit of this comparison

In 20 of the 34 captures (every web screen: Today, Study, Calendar, Life, Progress, day and night, phone and tablet) the emulator screenshot is a blank panel (solid white by day, solid grey 3b3b3b by night) with the bottom bar half-visible below it, while the UI dump (.xml) of the same step has the full page. The walk itself flags this ("the screen still looks blank 3 s later while the UI dump has the page (app paint problem?)"). Run A has the same blank panel, so it is not caused by the v12 look. For these 20 frames the pixel comparison is impossible; the entries below compare the frame with the UI dump (structure, order, labels, bounds) and are marked "dump". Colour, type and spacing of those screens could not be checked except where a non-blank step screenshot of the same screen exists (14-nav-study, 17-nav-progress on phone).
The 14 native/browser captures (browser page, address, menu, Phone data) are real pixels.

## Summary

| Group | Frames compared | Match | Gaps |
| --- | --- | --- | --- |
| Phone day web (Today, Study, Calendar, Life, Progress) | 5 | 0 | 5 (dump-based) |
| Phone night web | 5 | 0 | 5 (dump-based) |
| Phone day native (toolbar, omnibox, menu, Phone data) | 4 | 0 | 4 |
| Phone night native | 4 | 0 | 4 |
| Tablet day web | 5 | 1 (Study, structure only) | 4 (dump-based) |
| Tablet night web | 5 | 1 (Study, structure only) | 4 (dump-based) |
| Tablet day native (toolbar, address, menu) | 3 | 0 | 3 |
| Tablet night native | 3 | 0 | 3 |
| Total | 34 | 2 | 32 |

"Match" means no structural difference found; it is unconfirmed visually because the capture is blank.

## Phone, day and night (web screens, dump-based)

### today-after-phone (day, night)
- Order: frame has the hero card "Your next small step / Review 20 cards / Begin review" directly under the search bar, then "Needs you". Build puts "Needs you" first and the "Your next step" card after it.
- Hero card: frame is a gradient card with eyebrow, serif title, "About 9 minutes..." and a single primary button. Build's card has a Study loop tab strip (Checks, Learn, Practice, Close), "NOW · CHECKS", "Why this" button, Review 20 cards, a Start review button plus a "Quick focus" button (extra elements).
- Frame has a "Schedule" link with calendar icon on the date row; build has date text only, no Schedule link.
- Extra "Good evening" greeting in build; frame has none.
- Header: frame has the Lemma "l" tile at left; not in dump (unverified). Search, Inbox (6) and More present as in frame.
- Frame "Next in your day" card (15:00 Solve analysis problems) and "Batch my inbox" row are not in the build's first screen (build has "Later today" below the fold, content differs; treat as data).
- Bottom bar: Today, Study, Calendar, Life, Progress and the capture "+" present with the 23 badge: match.

### review-phone (study) (day, night)
- Tabs Review, Paths, Cards, Atlas, Practice, Library present. The count badge "23" next to Review is not in the dump (probably missing).
- Card content matches (A manageable round, 20 cards, Analysis 14, Algebra 6, Start manageable round, Customise this round, Due each day with legend).
- Type (from step shot 14-nav-study, which rendered): "A manageable round" is set in a light serif in the build; frame has it in bold sans (heading style). "20" is serif-less large number in frame; build similar.
- Otherwise structure matches.

### cal10-01-day-plan-a-phone (calendar) (day, night)
- Extra rows not in frame: "Money calendar / Show money dates" toggle, a 7-day week strip, "8 overdue. Triage" and "Add 2 suggested blocks" buttons (the last two are probably data/state).
- Frame has a day summary card ("Monday 9 November", chips "5 timed blocks", "2 h 40 min study") above the time grid; build goes from controls straight to "Day time grid" (no summary card/chips seen in dump).
- Date control: frame "Mon 9 Nov" with chevron plus prev/next arrows and a Day pill; build has "Choose date", Previous week / Next week (named "week" while the view is Day: label bug) and "Calendar view: Day".
- Tabs Schedule, Tasks (4) match.

### life-phone (day, night)
- Tabs Activity, Mail, Money, Web, Memory match. Tab row in build reaches the screen edge ("Memory" bounds end at 1080).
- Heading "Activity" and the "Updates that need your attention..." description: heading present, description not in dump.
- "Needs you" and "This week" lists present (same rows). Rows in build include extra caption lines "Sign-in required", "Source changed" as separate lines (data).
- "Your Life workspace" section (frame, below This week) is not in the dump (may be below the fold; unverified).

### progress-phone (day, night)
- Frame tabs: Overview, Learning, Life, Log, Goals & habits. Build has no "Goals & habits" tab (probably the Goals "Coming soon" case, not counted).
- Range segmented control, "1 h 35 min" with "Your week" pill, Focus by day, By subject: present as in frame. Frame chart and subject bars cannot be checked (blank capture, except step shot 17-nav-progress which shows the same layout).

## Phone, day and night (native/browser, real pixels)

### v9-b01-toolbar-phone (day, night)
- Page area: frame shows the styled Understory article (data). Build shows the fixture page; the page header block (title + host) matches in layout.
- Address pill: frame has a lock icon and a refresh button only; build has a warning triangle (http, data) plus an extra reader-mode (book) button in a grey square (extra element, not in frame).
- Extra raw grey default buttons under the pill: "Picture in picture" bar, "Watch with Claude", "Let Claude drive", and the line "Notifications are unavailable in this build. You can still start here." None exist in the frame; they are unstyled and overlap the bottom of the page (extra elements, broken styling).
- Tabs count badge: frame "3", build "24" (data).
- Bottom toolbar: Back, Forward (disabled in frame, grey), Tabs, Ask, Menu: same items; build's card is slightly smaller and sits higher because of the extra buttons.
- Night: toolbar and header go dark correctly; the page body stays light (fixture page content, not a gap).

### v9-b02-omnibox-phone (day, night)
- Frame: rounded bottom sheet titled "Search or enter address" with a close X, filter chips (All on, Tabs, Bookmarks, History, Lemma, Money, Ask), "Search suggestions" group, "Lemma" group with icons, action chips (Paste and go, Copy link, Share, Voice, Search), a rounded input pill, dimmed page behind.
- Build: no sheet title, no rounded sheet, no X icon button (grey "x" default button), chips are flat grey default Android buttons (All highlighted in magenta, Tabs, Bookmarks, History cut off, no Lemma/Money/Ask visible), suggestion rows are plain text ("New tab", "Switch to tab") without icons or group headings, "Copy link / Share / Edit URL" are grey default buttons, input is a bare underlined text field with a teardrop cursor handle, no dimmed page behind it. Large structural gap.
- Keyboard differs (system, ignored).

### v9-b05-menu-phone (day, night)
- Frame: white rounded sheet "Browser menu" with X, icon row with labels (Forward, Saved, Download, Site info, Reload), grouped lists "Tabs" (New tab, New private tab, Open in mini browser), "Your browsing" (Bookmarks, History, Downloads, Reading list, Recent tabs), "This page" (Share..., Find in page), line icons on each row, hairline separators, group captions in small caps.
- Build: a lilac Material sheet with text buttons "Expand menu" / "Close menu" at the top (not in frame), no X, an icon-only row with no labels and no "Saved" highlight, group captions "Tabs", "Your browsing" in bold sentence case (not small caps), rows without icons, "New tab" missing from first group in the capture and "Open in mini browser" duplicated, much shorter visible list. Colours are Material lilac (#f3edf7 range) rather than the warm v12 surface.
- Night: sheet becomes dark purple (#2b2233 range) rather than the v12 dark neutral.

### native-phone-data-phone (day, night)
- Frame: header with back arrow, "Phone data / Settings"; "Device settings" eyebrow in magenta; heading "Available on this phone"; card with rows Health Connect, Screen time, IMSc mail (icon tiles, subtitles, chevrons); "Android permissions" card with shield icon.
- Build: header matches (back, Phone data, Settings). Body is a signed-out state: grey light "Phone data" heading, "Sign in to Lemma to manage phone data." and a flat grey default "Open Lemma" button. Content is state (signed out), but the heading style (light grey sans vs the frame's bold heading) and the default-grey button are v12 gaps. No eyebrow, no cards, no icons shown.

## Tablet, day and night (web screens, dump-based)

### today-after-ipad (day, night)
- Layout: frame is two columns: left column "Your next small step" hero card above a "Next in your day" card; right column "Needs you" and "Batch my inbox"; below, a "Your spaces" row of tiles (Study, Reader, Mindful, Life) with a "Morning brief" link; a "Schedule" link at top right of the date row. Build: one wide "Needs you" list (full width), then "Your next step" card (about 60% width, with Study loop tabs, Why this, Quick focus) and a "Today's calendar" panel at right with "Open calendar". No "Your spaces" tiles, no Schedule link, no Morning brief in the first screen; extra "Good evening" greeting.
- Rail: frame rail has the Lemma logo tile, "+" capture button, items Today (23), Study, Calendar, Life, Progress: build rail matches in items and order (match).

### review-ipad (day, night)
- Structure matches: tabs Review, Paths, Cards, Atlas, Practice, Library; round card; Due each day chart. Count badge "23" on Review not in the dump. Frame card is wide with the bar split full width; dump bounds give the same. Not verifiable visually.

### cal10-01-day-plan-a-ipad (day, night)
- Frame: Day view (Mon 9 Nov): day grid card at left plus a "Selected block" panel at right (Study block chip, title, time, Duration, Path, "Open details"). Build: Week view (Dec 7 - 13) with a "Selected day" panel on the left holding a month picker (December 2026 grid), controls at top right, Money calendar row ("Show money dates") extra. No "Selected block" detail panel in the dump.
- Tabs: Schedule, Tasks; the "4" count on Tasks is missing in the build.
- View is state-dependent (Week vs Day), but the Money calendar row and month picker panel are not in the frame.

### life-ipad (day, night)
- Frame: two columns: "Needs you" and "This week" at left, "Your Life workspace" at right (Weekly review, Phone data, Browser and Claude, Life security, each with icon and subtitle). Build: one column, Needs you / This week full width (x 492-2028), no workspace column.
- Extra tab "Research" in the build; frame tabs are Activity, Mail, Money, Web, Memory.
- Frame has an "Activity" serif heading with the description; heading present, description not in dump.

### progress-ipad (day, night)
- Structure matches: range control, 1 h 35 min with Your week, Focus by day (left) and By subject (right), then Goals with "Add a goal". Missing "Goals & habits" tab (Goals coming-soon rule, not counted). Not visually verifiable.

## Tablet, day and night (native/browser, real pixels)

### native-toolbar-ipad (day, night)
- Frame: app rail (logo, "+", Today, Study, Calendar, Life, Progress) at far left, then a browser library sidebar ("Personal / Private" switch, Library: Bookmarks, History, Downloads; Assistant: Pinned answers, Browsing memories, Drive tasks; "Back to workspace"), then the page with a top bar (close, title/host, shield) and a toolbar row (back, forward, reload, rounded address pill with lock, tab square, Ask sparkle, more).
- Build: full-width page, no app rail and no library sidebar at all (large structural gap), top bar with X, title and shield present; toolbar row present but with a warning triangle, an extra reader-mode (book) square in grey, a tabs badge square; unstyled "Picture in picture", "Watch with Claude", "Let Claude drive" buttons and a notice line at the bottom (extra). Content font is a plain serif at full width (fixture, data).
- Night: bars go dark; page body stays light (fixture content).

### native-address-ipad (day, night)
- Frame: full "Search the web" page inside the browser: big serif heading, "Back to Browser", a large input with a "Search" button, helper text, "Suggestions" list with icons (Go to Understory, orchids for indirect light, Ask about the Understory guide, Fieldwork Nursery), rail and sidebar still visible.
- Build: no page and no suggestions list: top of the screen shows a bare "http://10.0.2.2:8765/article.html" underlined input with a grey "x" button, grey default chips (Copy link, Share, Edit URL; All, Tabs, Bookmarks, History, Ask) and plain "Switch to tab" text rows; the rest is the system keyboard. No rail, no sidebar, no heading.

### native-browser-menu-ipad (day, night)
- Frame: a floating popover card (about 260 wide) next to the toolbar with title "Browser menu", close X, four action tiles (Save page, Copy link, Find, Reload) and a list with chevrons (Bookmarks, History, Downloads, Pinned answers, Browsing memories, Drive tasks, Open field film, Back to workspace); page dimmed behind with rail and sidebar.
- Build: a full-width bottom sheet in lilac with "Expand menu" / "Close menu" text, "Browser menu" title, a wide icon-only row (no labels), and plain text groups (Tabs: New tab, New private tab, Open in mini browser, ...). Wrong form factor for a tablet (popover expected), different action set (no Save page / Copy link / Find tiles, no Pinned answers / Browsing memories / Drive tasks), no chevrons, no icons on rows.
- Night: sheet is dark purple instead of the v12 night neutral.

## Frame bugs noted (not copied)

- life-phone and life-ipad frames: icon tiles are inconsistent inside the same list (e.g. "Reading list source changed" and "Weekly review" have no icon while the neighbouring rows do). Not copied.
- v9-b05-menu-phone frame: the status bar, the dimmed page title and the sheet's top handle are doubled (two grabber lines). Not copied.

## Other UI bugs seen in the walk (run B step screenshots)

- 07-example-today, 08-example-today-settled, 93-night-today, 94-night-today-settled, 100 to 104 and 109 to 113 (phone), 05 to 06 and 13 to 17, 21 to 25 (tablet): blank white (day) or blank grey (night) panel over the whole web area; bottom bar half hidden under it; the UI dump contains the page. Blank panel with the Today page is also in run A (07-example-today-settled). "App paint problem" noted by the walk itself.
- 14-nav-study, 17-nav-progress (phone): the leftover mini browser card ("goggle.com", "Couldn't find this site", "Try again", "Details") floats over the Study and Progress pages and stays across steps; its two buttons are unstyled grey default buttons, and a grey round control floats at the right edge.
- 19-browser-open, 24-page-slow-during, 45-download-after, 92-chrome-beta-on, 97-lemma-browser-icon: page area blank white under the "Loading page" header for a long time (and in 92 shows "Search or type a web address"); the unstyled "Picture in picture", "Watch with Claude", "Let Claude drive" buttons and the "Notifications are unavailable in this build" text sit under the toolbar in every browser step.
- 58 to 66 (share-text-to-ask, share-image-to-ask, share-jpeg-to-ask and their "later" steps): pure black screen with only the system bars; no sheet appears. share-image-to-ask and share-jpeg-to-ask fail their checks for this reason.
- 73-share-statement-to-lemma: blank white card with a floating globe bubble at the right edge, no offer for walk-statement.csv (check fails; passed on run A).
- 95-night-browser: browser bars go dark, but the unstyled grey default buttons stay light grey; page body light (fixture).
- 90-phone-data (and the Phone data frames): grey default "Open Lemma" button, light grey heading.
- 02-launcher-shortcuts: check ab47-one-launcher fails on both runs (no "Browser" shortcut), pre-existing.
