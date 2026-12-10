## A27 captures and A23 photo sharing

### Card and note drafts

`LemmaCaptures.makeCard` launches the explicit first-party workspace App Link with `/cards?new=1`, the selected text in `front`, an empty editable `back`, and the original `source` and `title`. `saveToNotes` sends the same source and title with `/notes/new?text=…`. Each value is percent-encoded independently. The owner confirms in Core. A successful launch returns true for notes. The original quote never goes to the clipboard on the successful launch path.

Both use the existing workspace MainActivity, Capacitor launch URL / app URL open events, and Core route parser. A blank quote, unavailable Activity or encoded route over Core's 2,048-character first-party fragment limit cannot open a draft. Oversized quotes are refused intact. The explicit activity and first-party origin are fixed.

`A26MenuHooksInstrumentation` now intercepts both real launch Intents from BrowserActivity. It checks the component, origin, fragment route, query fields, reserved characters and Unicode, plus refusal of empty, over-limit and unlaunchable notes. The original private-menu, sensitive clipboard helper and one-use ticket assertions are retained. Device execution awaits Control.

### A23 share preview

`A27PhotoShareDevice` opens a loopback Personal tab, launches the real Ask share target with a PNG and caption, checks that the decoded image and caption are visible, and taps Continue. A strict run requires B41 to acknowledge the request and display Companion. The fixture then passes the very same displayed attachment through a fresh `AskSharePreview` continuation. A per-call delegate at the adapter's reflection boundary checks both arguments against the displayed attachment, then invokes the real method on the real shell and requires its acknowledgement. This second call checks ingress bytes before Kit photo processing. The ordinary three-argument adapter uses `Method.invoke` directly, with no observer or retained payload.

The normal Canary playback runner also exercises the shipped pre-B41 behavior: the unavailable status must appear, and the preview must retain its exact attachment. It reports that check separately from a B41 delivery. The strict test targets the existing Canary device fixture with:

```sh
adb shell am instrument -w -e class io.github.mymayankyadav.lemma.A27PhotoShareDevice \
  io.github.mymayankyadav.lemma.canary.test/io.github.mymayankyadav.lemma.MiniPlaybackInstrumentation
```

Prepare the existing Canary debug and test APKs with `-PlemmaCanaryDeviceFixtures=true`. The strict command intentionally fails on the current Kit pin `03b8c58`; `task/B41-companion-handoff` owns the real method. No Android build or device test has run here.
