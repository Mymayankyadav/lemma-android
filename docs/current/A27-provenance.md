## A27 photo origin in the Personal browser

The installed Kit is pinned at `03b8c589770f35c6279b848e1e17c4f6595daad1`. Its B37 entry requires a network audit destination and a publisher policy that rechecks READ and UPLOAD decisions at release. The Android starting revision is `8154113c78bec6326d642c1c2545574da52096cf`.

`SiteAccessBinding.AccountAccess` owns the authenticated phone enrollment, signed grant store, revocation state and the journal that powers What it saw. The journal currently represents request, grant, refusal and revocation. A B37 adapter needs distinct records for guarded provenance traffic and must preserve the existing records.

`BrowserRuleSnapshot.load` fetches the authenticated account policy and verifies signed edits through `RuleStore`. B37 must combine current site and group restrictions with live grants and revocations for the request's origin and action. The feature remains unmounted while the Personal policy contract and the Kit's network release callbacks are being checked.

No Android build or device test ran for this checkpoint.
