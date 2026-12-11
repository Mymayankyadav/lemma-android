## Back on the floating mini browser (bug #46)

Back used to skip a floating or docked mini browser. Capacitor's App plugin handled it, so Back sent the whole app to the background and left the window on screen when the app came back.

`MainActivity` now registers a Back callback after the App plugin's at every resume, so it runs first. While a floating or docked mini browser is showing, Back minimises it to its bubble, the same as Escape (`MiniBrowserLayer.handleBack`). Otherwise the callback steps aside and the app handles Back as before. The close button still closes the window.

Covered by `MiniBackTest`. The blank page for a site that cannot load is lemma-browser #78.
