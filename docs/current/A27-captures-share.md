## A27 captures and A23 photo sharing

### Card and note drafts

`LemmaCaptures.makeCard` launches the explicit first-party workspace App Link with `/cards?new=1`, the selected text in `front`, an empty editable `back`, and the original `source` and `title`. `saveToNotes` sends the same source and title with `/notes/new?text=…`. Each value is percent-encoded independently. The owner confirms in Core. A successful launch returns true for notes.

Both use the existing workspace MainActivity, Capacitor launch URL / app URL open events, and Core route parser. A blank quote, unavailable Activity or encoded route over Core's 2,048-character first-party fragment limit cannot open a draft. Oversized quotes are refused intact. Core OS-L59 `4aaceb1` accepts these fields in its editable card and quick-note screens and retains this limit in `routeFromUrl`. An OS-L59 web artifact is required to render those screens in this app.

`A26MenuHooksInstrumentation` now intercepts both real launch Intents from BrowserActivity. It checks the component, origin, fragment route, query fields, reserved characters and Unicode, plus refusal of empty and unlaunchable notes. The length checks cover an encoded Unicode overflow and the exact 2,048/2,049 boundary. The original private-menu, sensitive clipboard helper and one-use ticket assertions are retained. Device execution awaits Control.

### A23 share preview

`A27PhotoShareDevice` opens a Personal tab, launches the real Ask share target with a PNG and caption, checks that the decoded image and caption are visible, and taps Continue. A strict run requires B41 to acknowledge the request and display the exact caption, including line breaks and spaces, with a visible photo thumbnail. The fixture then passes the very same displayed attachment through a fresh `AskSharePreview` continuation. A per-call delegate at the adapter's reflection boundary checks both arguments against the displayed attachment, then invokes the real method on the real shell and requires its acknowledgement. This second call checks ingress bytes before Kit photo processing. The ordinary three-argument adapter uses `Method.invoke` directly, with no observer or retained payload.

Select either photo regression on the existing Canary fixture runner. The first requires B41. The second checks that an older Kit reports unavailability and retains the original preview. The normal playback suite keeps its existing setup and test sequence.

```sh
adb shell am instrument -w -e class io.github.mymayankyadav.lemma.A27PhotoShareDevice \
  io.github.mymayankyadav.lemma.canary.test/io.github.mymayankyadav.lemma.MiniPlaybackInstrumentation
adb shell am instrument -w -e class 'io.github.mymayankyadav.lemma.A27PhotoShareDevice#retainsUnavailablePreview' \
  io.github.mymayankyadav.lemma.canary.test/io.github.mymayankyadav.lemma.MiniPlaybackInstrumentation
```

Prepare the existing Canary debug and test APKs with `-PlemmaCanaryDeviceFixtures=true`. B41 `d66324b` implements the exact reflective method and exposes the photo thumbnail. The B41 device regression was added in `2ab1cdc`. It requires a mounted Companion with an owner transport and an eligible HTTPS Personal page. The strict run needs B41 integrated into the Android Kit and the A27 transport installed with a signed-in test owner. It opens Lemma’s static HTTPS privacy page and checks both the selected tab address and its loaded title before sharing. Control may supply another approved HTTPS reference through the instrumentation arguments `-e fixtureUrl <https-url> -e fixtureTitle <page-title>`. The fixture never taps Send. The pre-B41 refusal check requires no signed-in owner or network page. Android remains pinned to `03b8c58`, and its A26 host has no transport on this branch.

Source checks compared the route fields with the OS-L59 editor, the reflection signature with B41, all 26 existing menu assertions with the A26 base, and the normal playback runner’s original test sequence. Ten URI component encode/decode examples round-tripped reserved, whitespace, Unicode and nested URL values using the Android Uri character set. These were source-level checks. No Android build, JVM suite or device test ran here.

### Kit pin at B41 (Control, 11 Dec 2026)

`app/browser/kit.sha` now pins lemma-browser `99a38a2f734eb89259bec42152f04fbc1a2b06bc`, the squash merge of B41 (lemma-browser #75, including its composer line-mode fix), so A23's reflective lookup finds `ManualTabView.openCompanionHandoff(String, ByteArray)` and the strict photo-share regression applies. `app/browser/kit-host.patch` is unchanged and applies to that revision.
