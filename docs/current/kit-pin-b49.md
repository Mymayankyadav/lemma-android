## Browser Kit pin moves to lemma-browser a2808a2 (B49, for A37)

`app/browser/kit.sha` is now `a2808a277bd86c3f142525d0178683c85687b632`, the head of lemma-browser `task/B49-private-default` (PR #95, open, stacked on B47 #93; it contains the B47 head `1625b9f` pinned for A35). It was `1625b9f` (kit-pin-b47.md). This pin lets A37 build and run against B49's profile routing before B49 merges. When B49 merges, the pin moves to its merge commit on lemma-browser main.

The twelve session patches were replayed three-way from `1625b9f` onto `a2808a2`. Applying the twelve in order to `a2808a2` gives the replay's tree exactly (`a78869e`). Three were re-created:

- `kit-shell.patch`. **External VIEW intents:** with B49's profile routing on, a link from another app opens a Private tab (B49's rule). With routing off (the default) and on Android 8/9, the app's VIEW behaviour applies as before: reuse an unused start tab, or the selected tab at capacity. B49's `openPersonalAddress` (the native owner hand-off) is unchanged. **Popups:** B49's profile-aware `openPopup` keeps the patch's `suspending`/`suspended` guard. **Restore:** B49's three-way session choice (Private root, Private, Personal) keeps the patch's restore-from-checkpoint for Personal. **Navigation:** `navigate` clears both B49's popup-origin flag and the patch's reusable-start flag.
- `kit-search.patch`: context only; same change.
- `kit-shared-personal-tabs.patch`. **Interface:** the constructor keeps B49's `ProfileLinkTarget` and adds the patch's two parameters. **Pruning:** keeps B49's profile records and the patch's shared-page pruning. **Shared sessions:** a shared Personal session backs a page only when it is neither a Private root nor in Private mode (`privateContexts == null && !privateMode`), so a Private tab can never attach to a shared Personal session. **Closing:** a shared page detaches; any other page uses B49's counted drain-then-close and root release.

The other nine patches apply unchanged.

## Moved to B49 8b17e38 (15 Dec 2026)

kit.sha is now B49's head 8b17e385b4cce671ab2a35102962df3bd65ae91c, which has B47's merge commit merged in, and main 642d366 is merged into this branch. kit-search.patch stays this branch's version and kit-companion-host.patch is main's; the two versions of each differ only in context lines. All twelve patches apply to 8b17e38 and give tree b389e540797b9c4196d9e6fabed73f133e7bdab2. build-wiring passes 6/6 with the kit repository (lemma-control #1433, QUESTION7744193607).
