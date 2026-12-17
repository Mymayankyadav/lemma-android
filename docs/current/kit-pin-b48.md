## Browser Kit pin moves to lemma-browser b60a447 (B48, for A36)

`app/browser/kit.sha` is now `b60a447bdf9636d69fe1899aa5be84cd60a64fe4`, the head of lemma-browser `task/B48-drive` (PR #94, open, based on main; it contains the previous pin `aad9ba6`). It was `aad9ba6` (B44). This pin lets A36 build and run against B48's Drive steps, including the `PageRead.publish` snapshot rule (lemma-browser issue #100), before B48 merges. When B48 merges, the pin moves to its merge commit on lemma-browser main.

The twelve session patches were replayed three-way from `aad9ba6` onto `b60a447`. Applying the twelve in order to `b60a447` gives the replay's tree exactly (`2136846`). Four were re-created: `kit-seat.patch`, `kit-site-access-navigation.patch`, `kit-owner-open.patch` and `kit-companion-host.patch`. Each adds and removes the same lines as before; only context and offsets changed. In `kit-owner-open.patch`, `onDriveModeChanged` now keeps B48's snapshot release and screenshot clearing before the patch's `driveGeneration++`, and `cancelInput` keeps B48's `waiting` completion before the patch's `ownerNavigation?.valid = false`.

The other eight patches apply unchanged.
