## A27 B37 live site-access lease

Control's 11 December decision keeps Kit `03b8c589770f35c6279b848e1e17c4f6595daad1`. Core OS-L60 supplies the owner epoch, the authenticated lease RPC and the epoch broadcast on the enrolled device's private command topic. Android base is `79285b52aff95011c292c19aaf730f15e9d53ac0`. The A27 and OS-L60 specs in lemma-control establish the current contract. Neither the Android base nor the Control checkout contained a `CURRENT.md`.

### Gateway and browser handoff

The Settings receiver and active command windows share their existing private subscription. An acknowledged join starts a worker fetch. The worker posts the expected owner and phone to `/rest/v1/rpc/life_site_access_lease` through the first-party `CoreAccess` used by `AndroidLifeGateway.rules`. It checks the response owner, phone, epoch, issued time, policy revision, installed defaults revision, groups and grant-row binding. The snapshot retains the exact JSON text for policy, groups and grants.

`AndroidLifeGateway.siteAccessLease(connection)` returns the enrolled connection's handle. Its synchronous `current()` uses only volatile state, clocks and in-memory session and enrollment identities. A consumer must refuse a null result. A Personal run also captures `provenanceStopFence()` to retire the gesture on owner Stop or a native session write.

| Change | Gateway behavior |
| --- | --- |
| Private join or rejoin | Start a new fetch after join acknowledgment. An earlier join's fetch cannot publish. |
| No broadcast in this join | A fresh post-join RPC may establish or advance the baseline. The owner's epoch cannot go backwards. |
| `site_access_epoch` broadcast | Immediately clear the published snapshot and refetch. Publication requires the latest broadcast epoch and unchanged fetch generation. Even a reply carrying the new epoch is discarded if its fetch started before the broadcast. |
| Channel loss, explicit close, malformed epoch or heartbeat failure | Retire the lease before reconnecting. Late events from a replaced socket cannot affect the new one. |
| Owner, auth session, rules key, enrollment or approval pin changes | The in-memory session/enrollment fence refuses the old snapshot immediately. A session write fences both sides of its preference update, including token refresh or sign-out. Token expiry is checked on every read. |
| Age | Schedule refresh at 40 seconds from request start. Refuse after 60 seconds of elapsed realtime, including device sleep. Fail closed on RPC refusal or malformed reply. Repeated failures back off from one to 40 seconds. Each new epoch or join starts an immediate attempt. |

The command receiver continues to wake on join, heartbeat and `command_pending`. Epoch messages never become command payloads. A27's browser branch owns Personal policy, grant intersection, Lens approval and owner-visible audit records.

### Verification

- `SiteAccessLeaseClientTest` held real worker calls open across invalidation and rejoin, checked that the guard thread could still read, exercised periodic refresh and the 60-second boundary, and covered failed or slow replies, key/enrollment replacement, account change, same-owner session replacement and auth expiry.
- `CoreTransportTest` exercised the exact first-party HTTPS POST with a fake transport. Cases include 401, 403, 404, a changed session during the response, wrong owner/phone and revoked rows, malformed payloads, raw JSON equality, topic and join filtering, and independent command/epoch dispatch.
- `SessionStoreTest` held a real session generation change open using a blocked preference editor. Both the pending and committed generations fenced the earlier identity.
- The host compiled the gateway, its key module, native session storage, the gateway host tests and their Canary JUnit entry point using JDK 21's compiler module with Java 17 source and target. Compilation used standalone Android 16 framework classes and the existing JSON dependency. JUnit 4.13.2 passed all seven tests in `SessionStoreTest` and `GatewayHostSuitesTest`, including the four gateway suite mains. The pure-Java lease suite can also run alone through `gateway/test/run-site-access-lease-tests.sh` with a JDK 17+ installation.
- Compared browser branch `611f3125d363fd994084a6c4fbca391927bae8a1` against the RPC and private-channel contract. Its scoped lease accessor, owner/phone checks, policy revision, group data and active mirror fields match. The two branches have identical `SiteAccessLease.java` blobs.

Control owns the Android SDK build, installed-device checks and validation against a deployed OS-L60. No Gradle, Android build, emulator, device or deployed Core test ran here.
