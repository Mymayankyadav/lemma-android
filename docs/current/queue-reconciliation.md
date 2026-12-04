## Android queue reconciliation

| Existing PR | Evidence and next gate |
| --- | --- |
| #2 A1, #3 A2, #4 A4, #5 A10 | Merged. A10 covers the local outbox. |
| #1 Preview | Merged. Keep the preview separate from feature integration. |
| #6 Feature canary | Draft at `546662cb`. Hosted installed offline aggregate checks and bounded independent review passed. Preserve the installed regression evidence and existing distribution and release gates. |
| #7 A5 | Draft with green local-foundation CI. Shared signature acceptance, integration and Owner review remain open. |
| #8 A15 | Draft with green theme CI. Generated tokens and Compose prerequisites are met. Verify the final head and acceptance scope. |

Start with critical failures or open review findings on current heads. If clear, A15 is an existing-PR review candidate and A9 has its public bridge prerequisite. A3 still needs published attested assets. A7 depends on accepted B7 scope, and the offline route has neither approval nor verified hosted validation. Use the [queue](../../NEXT.md) to check remaining dependencies and obtain acknowledgement before starting.
