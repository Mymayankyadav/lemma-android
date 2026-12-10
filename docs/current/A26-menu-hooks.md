## A26 browser menu and captures

The installed web release in `android/artifacts.lock` is `web-2026.12.07.2` at Core
`a595d236607c389b98634f1de0112c2048c1679c`. `ShareIntake.capture` and
`LemmaNativePlugin.shareTake` deliver ordinary Android text shares to that release's
`src/platform/share.ts`. Core truncates a shared subject and body to 500 characters and
can route product links or prices to Money. Its generic Capture route accepts no card
kind, quote, title, or source address. The card editor at `/cards?new=1` accepts a
project scope but no initial front, back, or source. The native Life bridge has no
note-creation method or saved-note acknowledgement. A23's Ask handoff targets a
Companion draft.

Make a card copies the quote, title, and source address, marks the clip sensitive,
opens the existing Capture shortcut, and prompts the owner to choose Card and paste.
Save to notes returns false. Control needs a typed Core draft handoff for automatic
card prefill and a confirmed note-write result for Save to notes.

B30 mini and menu-hook integration and verification are in progress.
