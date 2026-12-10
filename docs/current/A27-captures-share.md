## A27 captures and A23 photo sharing

### Card and note drafts

`LemmaCaptures.makeCard` launches the explicit first-party workspace App Link with `/cards?new=1`, the selected text in `front`, an empty editable `back`, and the original `source` and `title`. `saveToNotes` sends the same source and title with `/notes/new?text=…`. Each value is percent-encoded independently. The owner confirms in Core. A successful launch returns true for notes. The original quote never goes to the clipboard on the successful launch path.

Both use the existing workspace MainActivity, Capacitor launch URL / app URL open events, and Core route parser. A blank quote, unavailable Activity or encoded route over Core's 2,048-character first-party fragment limit cannot open a draft. Oversized quotes are refused intact. The explicit activity and first-party origin are fixed.

`A26MenuHooksInstrumentation` now intercepts both real launch Intents from BrowserActivity. It checks the component, origin, fragment route, query fields, reserved characters and Unicode, plus refusal of empty, over-limit and unlaunchable notes. The original private-menu, sensitive clipboard helper and one-use ticket assertions are retained. Device execution awaits Control.

### A23 share preview

A23 already stages the previewed text and a copy of the prepared JPEG behind its one-use foreground request. The adapter looks up `ManualTabView.openCompanionHandoff(String, ByteArray)`. Kit `03b8c58` lacks this method. B41 owns its implementation. An integrated exact-payload regression is in progress. No Android build or device test has run here.
