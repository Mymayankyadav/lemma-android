# Working on Lemma Android

Use [NEXT.md](NEXT.md) for item scope, dependencies and acceptance. Before claiming work, check current PRs, CI, review findings and upstream dependencies. Handle critical failures first, then dependency-ready items with disjoint write scopes.

## Claims and handoffs

- Keep claim, heartbeat, transfer and handoff records in private coordination. One approved claim and one PR per item. The Owner authorizes transferable claims. Reuse the existing branch and PR on an authorized transfer.
- Sign in within five minutes of assignment and wait for the orchestrator's acknowledgement before starting. Edit the same heartbeat record every 15 minutes while assigned. Record progress, the head under test and any CI or review wait there.
- The orchestrator may revoke the claim 30 minutes after the last acknowledged sign-in or heartbeat. The Owner may order immediate reassignment. Missed sign-in triggers a check, never a duplicate assignment. Before enabling a replacement to write, verify the previous session stopped or isolate the work. Give every assignment and transfer a distinct generation. Before editing, pushing, changing PR state or reporting a verdict, confirm that the acknowledged generation authorizes the action. Stop writes if the claim changed or cannot be confirmed.
- On an ordinary handoff, stop writes and provide the item, existing PR, exact head, scope delivered, checks and evidence, findings and remaining gates. Obtain acknowledgement of the evidence and handoff before treating the handoff as complete. A new claimant signs in and waits for fresh acknowledgement.

## Implementation and review

- Submit one complete initial implementation commit with affected tests and a `docs/current/<item>.md` note. Further commits require a real CI failure, an actionable review finding, or a specifically authorized completion exception documented privately. Run affected checks locally and reserve full end-to-end runs for hosted CI.
- The author records the outcome against the exact head. Every final SHA needs a fresh independent GPT-6.2 Astra Max review. Route actionable findings to the existing claimant and obtain fresh sign-off after any change. Only the current acknowledged author marks their PR ready. Required Owner review and repository protections still apply.
- Obtain Owner review for CI and gateway changes and approval for new dependencies. Keep the community build reproducible from public sources. Preserve the Capacitor host, production application ID, secure WebView origin and upstream Android history. Keep the canary's app identity and signing path separate.
- Preserve existing checks, permissions, dependency verification, budgets and release, cutover and activation gates. Leave merges, releases and deployments to the existing authorization process.
- Use public sources and synthetic fixtures for public evidence. Keep restricted details private and obtain separate approval for restricted work before implementation or testing.
