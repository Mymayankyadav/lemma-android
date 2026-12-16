## Browser Kit pin moves to lemma-browser 1f90554 (BB109, for A35)

`app/browser/kit.sha` is now `1f9055473ab05d812232b6cc913e5f4a8dbd89a3`, the merge commit of lemma-browser #111 (BB109, squash, 16 Dec 2026) on browser main; it was `8421b61` (B47). BB109 makes the mini browser read the look (legacy or v12) live, so host actions survive a switch with the mini browser open. A35 codes its regression against it.

The twelve session patches apply unchanged. Applied in `session/prepare-kit.sh` order to `1f90554` they give tree `e8917007dcac38881c2fc450a90edf4603ef3a0b`, the same tree as a three-way replay of the twelve patches from `8421b61` onto `1f90554`. No patch file changed; only the pinned revision moved.
