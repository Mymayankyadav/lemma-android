## Browser Kit pin moves to lemma-browser b4ab534 (B44)

`app/browser/kit.sha` is now `b4ab534125ceb1785c8bae6a9cc39474bd78eec4` (lemma-browser #90, B44); it was `07fc742`.

B44 changed `ManualTabView.PageSession.closeBrowser()` in `B29TabView.kt`: it now sets `browser = null` first and closes the old session through `portDrain.closeThen`. One hunk of `app/browser/session/kit-shared-personal-tabs.patch` replaced the `browser?.close()` line there and no longer applied. It is re-created against the new lines. A shared page still detaches from its owner and leaves the shared session open; any other page uses B44's drain-then-close. The detach is chosen before `browser` is cleared, as before. No host behaviour was dropped.

No other session patch changed; all twelve apply in order on b4ab534. `app/browser/kit-host.patch` (the pre-session preparer's patch) is not used by the session `prepare-kit.sh` and was not touched.
