## B34/B35 Companion in the canary personal browser

The installed host wraps the existing personal shell in its page container. Closing releases Companion, returns the same shell to the wrapper's position and preserves its layout parameters. The toolbar Ask entry can open local drafts with transport disabled. Selection Ask and Draw still go through the Kit's private-tab, site, page and foreground checks.

The host reads the current Ask sharing preference and uses the shared ordinary tab registry when present. Photo and PDF selection use the Activity's picker callback. The Kit supplies Copy and Pin on answer rows. Make a card and Save to notes pass the answer, source address and title to LemmaCaptures. When the Kit omits an answer's page title, capture uses the same live tab and address or a unique matching Personal tab record. A rejected notes save reports failure to the owner.

Live and Hand-off use no transport. A23's AskSharePreview and A23BrowserKitAdapter open an inbound draft in Companion. They expose no outbound Claude draft route for a Companion turn, so openChat returns false. Watch retains the Kit's deny policy and no audit or signer is created.

The explicit host opts its shell out of the direct-content auto-mount so close is reversible there too. Existing sample and default factory calls keep their original toolbar routing. A wrapper removed from the hierarchy releases its borrowed shell without inserting it over a replacement surface.

Verification on the pinned Kit revision `03b8c589770f35c6279b848e1e17c4f6595daad1` used a fresh index and working files for all touched paths. All twelve patches passed `git apply --check --index` followed by `git apply --index` in prepare order. `bash -n app/browser/session/prepare-kit.sh` passed. Node passed all 47 Kit `tests/b30/menu-engine.test.mjs` cases and all four app `mini-inline-media.test.mjs` cases.

`CompanionHostInstrumentation.run` exercises the installed toolbar Ask, selection Ask, Private menu exclusion, transport-disabled Send, shell identity, weighted layout and sibling order, repeat mounts, hook ownership, a failed mount, a removed wrapper and cold ordinary tab enumeration on a loopback page. Control must run it in the canary Android instrumentation suite. No Android build or device test ran here. The upstream Chromium-based Companion suites also require a Chromium executable and the assembled B35 page-map assets, which this environment lacks.
