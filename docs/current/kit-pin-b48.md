## Browser Kit pin moves to lemma-browser b60a447 (B48, for A36)

`app/browser/kit.sha` is now `b60a447bdf9636d69fe1899aa5be84cd60a64fe4`, the head of lemma-browser `task/B48-drive` (PR #94, open, based on main; it contains the previous pin `aad9ba6`). It was `aad9ba6` (B44). This pin lets A36 build and run against B48's Drive steps, including the `PageRead.publish` snapshot rule (lemma-browser issue #100), before B48 merges. When B48 merges, the pin moves to its merge commit on lemma-browser main.

The twelve session patches were replayed three-way from `aad9ba6` onto `b60a447`. Applying the twelve in order to `b60a447` gives the replay's tree exactly (`2136846`). Four were re-created: `kit-seat.patch`, `kit-site-access-navigation.patch`, `kit-owner-open.patch` and `kit-companion-host.patch`. Each adds and removes the same lines as before; only context and offsets changed. In `kit-owner-open.patch`, `onDriveModeChanged` now keeps B48's snapshot release and screenshot clearing before the patch's `driveGeneration++`, and `cancelInput` keeps B48's `waiting` completion before the patch's `ownerNavigation?.valid = false`.

The other eight patches apply unchanged.

## Moved to B48 3f088e9 (15 Dec 2026)

kit.sha is now B48's head 3f088e9cb9e3b1f2bdc3f77c86056a90796376f8 (B47's merge commit merged in, plus the nested-scroller point-projection fix). main (with the B47 pin, 54bdf2f) is merged into this branch. kit-search.patch and kit-companion-host.patch are main's versions; the other ten patches are unchanged from this branch. All twelve apply to 3f088e9 and give tree cc3f4611621b51854ce99b4db824640b609548c7, the tree A36's builder reported (lemma-control #1433, QUESTION7744000749). build-wiring passes 6/6 with the kit repository.
