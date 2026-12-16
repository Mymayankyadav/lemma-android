## Browser Kit pin moves to lemma-browser 2826775 (B52, for A38)

`app/browser/kit.sha` is now `28267758724cb9c82e1d235bdd2279730ded23a3`, the head of lemma-browser `task/B52-personal-drive` (PR #98, open). That head contains B50 `ec8a469` (taskTabState and the approved-file API), B49 `0a8cde5` (with B47 `d540904`) and B48 `b60a447`. One pin gives A38 every kit interface it uses, both the Private file path and B52's Personal hand-off and screen lock. When B52 merges, the pin moves to its merge commit on lemma-browser main.

The twelve session patches were replayed three-way from the B49 pin (`a2808a2`, kit-pin-b49.md) onto `2826775`. Applying the twelve in order to `2826775` gives the replay's tree exactly (`8c3718e`). Five were re-created:

- `kit-seat.patch`: the seat's constructor keeps B52's `taskTabsEnabled`, `personalHandoff` and `verifyPersonalScreenLock`, then adds the patch's `deferOwnerPage` and `supervisedAutofill`. The browser is built with B52's named arguments (`allowOwnedPopups`, `onTabSession`, `handoffPersonal`) and the patch's payment-aware `allowsUri`.
- `kit-site-access-navigation.patch`: both navigation checks keep every condition from both sides. That is B48's tab-binding epoch and B50's OpenTab binding, plus the patch's `source.uri != page` and the blocked-destination report.
- `kit-owner-open.patch`: `onDriveModeChanged` keeps B48's snapshot and screenshot clearing before `driveGeneration++`. A prepared Click offers the owner link only after the same combined staleness checks. Navigation invalidates both the task document and the pending owner navigation, and `cancelInput` completes B48's wait and invalidates the owner navigation.
- `kit-site-access.patch` and `kit-companion-host.patch`: context only.

The other seven apply unchanged. `app/browser/session/test/build-wiring.test.mjs` passes against these patches.

- `app/browser/session/test/build-wiring.test.mjs`: the seat constructor assertion also accepts B52's `class GeckoDriveSeat @JvmOverloads constructor(` form. It still requires the same `policy: DrivePolicy,` parameter; nothing else changed (QUESTION7742441071).

## Moved to B52 dcea14d (15 Dec 2026)

kit.sha is now B52's head dcea14d73f971f86a85ce7a66464486c887fd4a0. It joins B50 4041b74 and publishes ProfileManager.adoptPersonal with page.syncCurrentState(), and the Security clarification author. All twelve patches are unchanged and apply to it, giving tree 3e6858bac1a93e9c82ac9d08538b08e1df816ba8, the tree A38's builder reported (lemma-control #1433, QUESTION7744279236).

## Repin to B52 30d92f6 (15 Dec 2026)
- app/browser/kit.sha moves from dcea14d to 30d92f6a446ea353a79174aa1e7bf4fd242f7229, the B52 head whose 8-case API 35 device run passed (lemma-browser run 49637839227). It adds the native-delegate correction (no synthetic about:blank reload on adoption) and the deferred-adoption fixture start-up fix.
- The twelve session patches are unchanged. They apply exactly as they did on dcea14d, and build-wiring passes 6/6 against the kit repository at 30d92f6.
