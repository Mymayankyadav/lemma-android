## Browser Kit pin moves to lemma-browser 1625b9f (B47, for A35)

`app/browser/kit.sha` is now `1625b9ff9310ce857493ea7ba5063635a3f030fc`, the head of lemma-browser `task/B47-browser` (PR #93, still open); it was `aad9ba6` (B44). B47 Part H adds the kit hook A35 codes against: `MiniBrowserHost.miniMenuRows(tab)`, `onMiniMenuShown(shown)` and `MiniHostRow`. This pin lets A35 build and run on the emulator before B47 merges. When B47 merges, the pin moves again to the merge commit on lemma-browser main (same patches unless B47 changes the lines below).

Two session patches were re-created by a three-way replay of all twelve patches, in `prepare-kit.sh` order, from `aad9ba6` onto `1625b9f`. Applying the twelve in order to `1625b9f` gives the same tree as that replay (`4996b88`):

- `kit-search.patch`: B47 added `ManualTabs.canReopenAddress`/`reopenAddress`, which insert a tab into a group through `insert(addresses, groupId)`. The patch's `background` parameter is now the third parameter (`insert(addresses, groupId = null, background = false)`), and `open(address, background)` passes it by name. A background tab still keeps the selected tab; a reopened tab still keeps its group.
- `kit-companion-host.patch`: B47 split the toolbar's Ask button into the v12 path (opens the companion when there is an entry) and the old path. The old path now checks `opensFromToolbar` (as the patch did before); the v12 path is B47's, unchanged.

The other ten patches apply unchanged.

**Moved to the merge commit (15 Dec 2026).** B47 merged as `8421b612807a681c17370a347761cd42350928fd` (#93, squash). `app/browser/kit.sha` now pins that commit. The twelve patches, replayed three-way from `1625b9f` onto `8421b61`, give the replay's tree exactly (`1a83d97`). Only `kit-companion-host.patch` was re-created, with context changes only.
