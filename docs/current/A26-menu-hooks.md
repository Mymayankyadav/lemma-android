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
opens the existing Capture sheet through its shortcut route, and prompts the owner to choose Card and paste.
Save to notes returns false. Control needs a typed Core draft handoff for automatic
card prefill and a confirmed note-write result for Save to notes.

B30 binds the installed shell's Make a card and Personal mini rows. Kit rechecks its
private-profile restrictions on dispatch. Closing an attachment clears each callback
only while that attachment still owns it. The link target comes from the long-pressed
link; a page-menu invocation uses the page address. Open in mini browser uses A24 Dock;
Preview uses A24 Float. Both enter `MiniBrowserLayer.peek`, which validates workspace
lifecycle/lock state and delegates to the existing mini adapter and Personal registry.

A24's existing full-to-mini transfer takes an already-open tab ID and restores its
previous mode. The menu asks BrowserActivity to release the selected Personal view and close its
feature attachments before starting MainActivity with a single-use local Binder.
A refused start restores the full shell; a successful start finishes its Activity. MainActivity waits for both resume and A24 readiness. The Binder carries the
address in memory, accepts the Personal registry's current display permission, and is
consumed even if guarded browsing has since taken over. The exported Activity accepts
only a local ticket with the menu descriptor. Pause or another intent clears the request.

`A26MenuHooksInstrumentation` exercises Kit resolution, the quote and source clip, both
mini modes, private rows, guarded transfer, and ownership-safe close. The Canary JVM
`A26MenuMiniTicketTest` covers delivery once and revocation before delivery. Android
builds and device fixtures await Control's SDK and emulator.
