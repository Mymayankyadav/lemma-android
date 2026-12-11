## One launcher icon (bug #47)

Owner, 11 Dec 2026, Lemma Canary 2.0.10: one install showed three launcher icons, Lemma Canary, Lemma Browser and Canary phone data, which read as three apps.

Now the Canary installs one icon, Lemma Canary.
- **Lemma Browser:** the `LemmaBrowserLauncher` alias keeps its `MAIN` action but has no `LAUNCHER` category, so it is an explicit entry, not an icon. The browser opens from the app's dock (OS-L51), from links, and from the new long-press shortcut **Browser** (gated by `lemma_browser_enabled`, like the browser itself).
- **Canary phone data:** the activity has no launcher filter. It opens from the long-press shortcut **Phone data**. This is still the only way to reach Health Connect, Screen time and IMSc mail settings; the A12, A13, A14 and AF2 notes now say so.
- The Canary keeps four static shortcuts so one dynamic Review shortcut still fits the five-shortcut quota (`A23EntryResourcesTest`): **Search Lemma**, **Browser**, **Phone data** and **Focus**. Capture and Inbox leave the Canary's long-press menu; they stay in the app (the + menu and Today's Needs you). Community keeps Focus, Capture and Inbox.

`app/browser/test/manifest_test.py` and `BrowserEntryInstrumentation` now assert the opposite of before: the alias resolves when started explicitly and is not a launcher entry. This replaces A7's "Lemma Browser launcher alias" on the Owner's decision.
