## A27 Live Watch admission and outbound chat

Branch `a27/live-gateway` starts at Android `79285b52aff95011c292c19aaf730f15e9d53ac0`. Agent `chat-099343#mgw7` owns the gateway admission and outbound chat changes. The protocol reference is Core `79bc4f896978d836526f99a9e86b18e8935fef78`, particularly `contracts/v2/browser-view-step.schema.json` and `supabase/functions/mcp/browser-wire.ts`.

### Delivered

A protocol-v1 Watch ACT passes the existing queued-command, local permit and Core authority checks so the gateway can obtain its authenticated arguments. After checking the claim's identity, session and nonce, the gateway validates every step as one complete batch. Core accepts exactly one `steps` argument containing one to five closed view steps. `BrowserViewSteps` checks all seven kinds, nested keys, target alternatives, code-point limits, plain labels, reference numbers and rectangle coordinates. An invalid batch records `Refusal.SESSION` before any recipient effect. Watch TAB still records its refusal before a claim. The old Watch test still exercises both original inputs. Its ACT assertion now requires precisely one claim and zero execution, signing and uploads.

A Watch ACT result reaches signing only with the closed v1 view receipt. Success requires every step to be applied, in order. A refusal, pause or stale reference may carry an ordered prefix ending in its reported status. Only a refused row can identify a secure field. Stop and pause revoke the Watch result, including an in-flight one. Drive retains its existing parked-receipt path and Lookups keep their own worker.

The Canary Personal Companion checks the visible, unlocked, ordinary page immediately before starting an ACTION_VIEW Activity with CATEGORY_BROWSABLE. A missing handler or a platform denial returns false so the Kit can retain the turn for retry. The Java URI component constructor fixes HTTPS, claude.ai, /new and q. Encoding the single query value separately preserves literal ampersands, plus signs, percent signs, fragments and Unicode when a browser decodes it.

### Verification

On OpenJDK 21, the Java compiler with `-source 17 -target 17` compiled the production validator and URI helper and their new tests. The Java 17 API surface was not verified by these options. `BrowserViewStepsTest.main` printed `A27_VIEW_SCHEMA_PASS`. A separate host reader applied the production validator to Core's unchanged fixture file using JSON-Java 20240303. All 7 valid, 18 invalid and 5 invalidSemantic fixtures matched. The two context-dependent Core fixtures require the running seat. JUnit 4.13.2 ran `CompanionChatLinkTest.promptRoundTripsAsOneQueryValue` with result `OK (1 test)`. The value included reserved punctuation, a combining character, a supplementary code point and a newline. `git diff --check` passed.

### Control checks

The companion-seat branch supplies the A8 Personal Watch lifecycle, live audit/policy and event delivery. Its combined interface review and the full gateway host test are pending at this checkpoint. Control owns Android compilation, installed external Activity resolution, end-to-end signed receipts, and the one-second Stop, lock, account and visibility checks. No Gradle or device test ran here. The 11 December Live and openChat decisions required no change in Core or the Kit.
