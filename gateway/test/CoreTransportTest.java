package io.github.mymayankyadav.lemma.gateway;

import static io.github.mymayankyadav.lemma.gateway.CommandGateway.*;
import static io.github.mymayankyadav.lemma.gateway.CommandGatewayTest.*;
import static io.github.mymayankyadav.lemma.gateway.WireValues.put;

import io.github.mymayankyadav.lemma.gateway.keys.SignedDeviceResult;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.cert.Certificate;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONArray;
import org.json.JSONObject;

/** Fake HTTPS Core exercises the production HTTP and command wire adapters together. */
public final class CoreTransportTest {
    public static void main(String[] args) throws Exception {
        onlyFirstPartyCredentialsReachCore();
        refreshAndSignOutAreBoundToTheAuthSession();
        httpRefusalsAndReplyBounds();
        leaseRequiresFirstPartyPhoneAndExactFields();
        privateChannelJoinDispatchesOnlyItsBroadcasts();
        productionCommandWireRoundTrip();
        legacyUploadsAndClaims();
        legacyFillAndPayment();
        pendingDriveCarriers();
        exactDriveUpload();
        ownerPhoneWritesRequireTheRealCoreContract();
        samePhoneAttachSurvivesBackgroundPause();
        lookupApprovalBindsTheReturnedGrantAndLocalStop();
        lifePushRegistrationKeepsTheTimerTokenSeparate();
        stopReceiptAllowsTheNewGeneration();
        malformedRowsCannotBecomeCommands();
        System.out.println("A6_CORE_TRANSPORT_PASS");
    }

    private static void onlyFirstPartyCredentialsReachCore() throws Exception {
        Fixture f = new Fixture();
        check(f.core.current() != null, "valid first-party credentials refused");
        List<Consumer<JSONObject>> changes = List.of(
                c -> put(c, "sub", OTHER.toString()),
                c -> put(c, "iss", "https://example.invalid/auth/v1"),
                c -> put(c, "aud", "service_role"),
                c -> put(c, "role", "service_role"),
                c -> put(c, "is_anonymous", true),
                c -> c.remove("is_anonymous"),
                c -> put(c, "client_id", "fixture-client"),
                c -> put(c, "client_id", JSONObject.NULL),
                c -> put(c, "exp", NOW.getEpochSecond()),
                c -> put(c, "exp", "9999999999"),
                c -> put(c, "session_id", "1-1-1-1-1"));
        for (Consumer<JSONObject> change : changes) {
            JSONObject claims = claims();
            change.accept(claims);
            f.session.set(session(claims));
            check(f.core.current() == null, "non-first-party claims accepted");
        }
        CoreAccess.AppSession valid = session(claims());
        f.session.set(new CoreAccess.AppSession("https://example.invalid", valid.key(), valid.token(),
                valid.owner(), valid.expiresAtMillis()));
        check(f.core.current() == null, "a different Core origin was accepted");
        f.session.set(new CoreAccess.AppSession(valid.url(), valid.key(), valid.token(), valid.owner(), NOW.toEpochMilli()));
        check(f.core.current() == null, "expired app session was accepted");
        check(f.opened.isEmpty(), "credential validation contacted a server");
    }

    private static void refreshAndSignOutAreBoundToTheAuthSession() throws Exception {
        Fixture f = new Fixture();
        CoreAccess.Credentials binding = f.core.current();
        JSONObject refreshed = claims().put("exp", NOW.plusSeconds(1200).getEpochSecond());
        f.session.set(session(refreshed));
        f.core.object(binding, "/rest/v1/rpc/life_register_device_key", new JSONObject().put("p_purpose", "device"));
        FakeConnection sent = f.last();
        check(("Bearer " + f.session.get().token()).equals(sent.getRequestProperty("Authorization")),
                "refresh did not use the current access token");
        check(f.session.get().key().equals(sent.getRequestProperty("apikey")), "publishable key lost");
        check("POST".equals(sent.getRequestMethod()) && sent.getDoOutput(), "RPC was not posted");
        check(!sent.getInstanceFollowRedirects(), "HTTP redirects could forward app credentials");
        check(sent.disconnected, "completed HTTP connection leaked");

        f.onInput = () -> f.session.set(session(put(claims(), "session_id", OTHER.toString())));
        fails(() -> f.core.object(binding, "/rest/v1/rpc/life_register_device_key", new JSONObject()),
                "response from a replaced auth session was accepted");
        check(f.last().disconnected, "replaced-session HTTP connection leaked");
        int requests = f.opened.size();
        fails(() -> f.core.array(binding, "/rest/v1/life_policy"), "old session made another request");
        check(f.opened.size() == requests, "stale credentials reached the network");
        f.session.set(null);
        fails(() -> f.core.array(binding, "/rest/v1/life_policy"), "signed-out request was sent");
    }

    private static void httpRefusalsAndReplyBounds() throws Exception {
        Fixture f = new Fixture();
        CoreAccess.Credentials binding = f.core.current();
        for (String path : List.of("https://example.invalid/", "//example.invalid/", "http://" + CoreAccess.ORIGIN.getHost())) {
            fails(() -> f.core.request(binding, path, null), "credentials could leave Core");
        }
        check(f.opened.isEmpty(), "invalid origin opened a connection");
        for (int status : List.of(302, 401, 403, 500)) {
            f.status = status;
            try {
                f.core.object(binding, "/rest/v1/rpc/life_phone_command", new JSONObject());
                throw new AssertionError("HTTP refusal was accepted");
            } catch (CoreAccess.Unavailable denied) {
                check(denied.status == status, "HTTP status was changed");
            }
            check(f.last().disconnected, "refused connection leaked");
        }
        f.status = 200;
        f.body = "x".repeat(256 * 1024 + 1);
        fails(() -> f.core.request(binding, "/rest/v1/life_policy", null), "oversized reply accepted");
        check(f.last().disconnected, "oversized reply connection leaked");
        f.body = "not JSON";
        fails(() -> f.core.object(binding, "/rest/v1/life_policy", null), "invalid JSON object accepted");
        f.body = "{}";
        fails(() -> f.core.array(binding, "/rest/v1/life_policy"), "object accepted as rows");
    }

    private static void leaseRequiresFirstPartyPhoneAndExactFields() throws Exception {
        var f = new Fixture();
        var binding = f.core.current();
        var revision = "a".repeat(64);
        var defaults = "b".repeat(64);
        String policy = "{ \"targets\" : [ ], \"sessionId\":null, \"defaultsRevision\":\"" + defaults
                + "\", \"revision\" : \"" + revision + "\" }";
        String groups = "[ { \"sites\": [\"https://example.org\"], \"id\":\"" + OTHER + "\" } ]";
        String grants = "[ {\"phone_id\" : \"" + DEVICE + "\", \"user_id\":\"" + OWNER
                + "\", \"revoked_at\" : null, \"signed_statement\": \"quoted \\\"},[\\\"\" } ]";
        String base = """
                {"owner":"%s", "epoch":7, "policy":%s, "phone":"%s", "issued_at":"%s",
                 "revision":"%s", "grants":%s, "groups":%s}
                """.formatted(OWNER, policy, DEVICE, NOW, revision, grants, groups);
        f.body = base;
        var reply = SiteAccessLeaseReply.fetch(f.core, binding, DEVICE, defaults, 10);
        check(reply.epoch() == 7 && reply.owner().equals(OWNER) && reply.phone().equals(DEVICE)
                && reply.revision().equals(revision) && reply.fetchedElapsedMs() == 10
                && reply.policyJson().equals(policy) && reply.groupsJson().equals(groups)
                && reply.grantsJson().equals(grants), "lease lost its binding or original JSON slices");
        var request = requestJson(f.last());
        check(f.last().getURL().getPath().equals("/rest/v1/rpc/life_site_access_lease")
                && "POST".equals(f.last().getRequestMethod()) && request.length() == 2
                && request.getString("p_expected_owner").equals(OWNER.toString())
                && request.getString("p_phone").equals(DEVICE.toString())
                && ("Bearer " + f.session.get().token()).equals(f.last().getRequestProperty("Authorization")),
                "lease did not use the first-party phone RPC");

        for (var invalid : List.of(base.replace(OWNER.toString(), OTHER.toString()),
                base.replace(DEVICE.toString(), OTHER.toString()), base.replace("\"epoch\":7", "\"epoch\":0"),
                base.replace("\"epoch\":7", "\"epoch\":\"7\""), base.replace(NOW.toString(), "yesterday"),
                base.replace("\"revision\":\"" + revision, "\"revision\":\"" + defaults),
                base.replace(defaults, revision), base.replace("\"sites\": [\"https://example.org\"]", "\"sites\":null"),
                base.replace("\"phone_id\" : \"" + DEVICE, "\"phone_id\" : \"" + OTHER),
                base.replace("\"user_id\":\"" + OWNER, "\"user_id\":\"" + OTHER),
                base.replace("\"revoked_at\" : null", "\"revoked_at\":\"now\""), base + "garbage",
                base.replace("\"epoch\":7", "\"epoch\":5, \"epoch\":7"))) {
            f.body = invalid;
            fails(() -> SiteAccessLeaseReply.fetch(f.core, binding, DEVICE, defaults, 10),
                    "malformed or unbound lease accepted");
        }
        f.body = base;
        for (int status : List.of(401, 403, 404)) {
            f.status = status;
            fails(() -> SiteAccessLeaseReply.fetch(f.core, binding, DEVICE, defaults, 10), "lease refusal accepted");
        }
        f.status = 200;
        f.onInput = () -> f.session.set(session(put(claims(), "session_id", OTHER.toString())));
        fails(() -> SiteAccessLeaseReply.fetch(f.core, binding, DEVICE, defaults, 10), "changed auth session accepted");
    }

    private static void privateChannelJoinDispatchesOnlyItsBroadcasts() throws Exception {
        var worker = new java.util.concurrent.ScheduledThreadPoolExecutor(1);
        Object enrollment = new Object();
        String topic = "realtime:life-command:" + OWNER + ":" + KEY;
        var wakes = new AtomicInteger();
        var epoch = new java.util.concurrent.atomic.AtomicLong(3);
        try (var client = new SiteAccessLeaseClient(start -> new SiteAccessLease.Snapshot(
                OWNER, DEVICE, epoch.get(), "a".repeat(64), start, "{}", "[]", "[]"), () -> 100L,
                () -> 100L, () -> 6L, () -> enrollment, worker)) {
            var channel = client.openChannel();
            var subscription = new RealtimeSocket.Subscription(topic, wakes::incrementAndGet, channel, 6L, 200L);
            JSONObject join = json("event", "phx_reply", "topic", topic, "ref", "1", "payload", json("status", "ok"));
            var changed = json("event", "broadcast", "topic", topic,
                    "payload", json("event", "site_access_epoch", "payload", json("epoch", 4)));
            var command = json("event", "broadcast", "topic", topic, "payload", json("event", "command_pending"));
            subscription.receive(command);
            subscription.receive(changed);
            subscription.receive(put(new JSONObject(join.toString()), "topic", topic + "-other"));
            subscription.receive(put(new JSONObject(join.toString()), "ref", "22"));
            check(client.current() == null && wakes.get() == 0, "wrong or unjoined channel delivered");
            subscription.receive(join);
            worker.submit(() -> {}).get(2, TimeUnit.SECONDS);
            var snapshot = client.current();
            check(snapshot != null && snapshot.epoch() == 3 && wakes.get() == 1, "private join missed lease or wake");
            subscription.receive(put(new JSONObject(changed.toString()), "topic", topic + "-other"));
            subscription.receive(command);
            check(client.current() == snapshot && wakes.get() == 2, "command wake or topic filtering changed");
            epoch.set(4);
            subscription.receive(changed);
            worker.submit(() -> {}).get(2, TimeUnit.SECONDS);
            check(client.current().epoch() == 4 && wakes.get() == 2, "site epoch entered the command wake path");
            var invalid = put(new JSONObject(changed.toString()), "payload", json("event", "site_access_epoch",
                    "payload", json("epoch", "4")));
            try {
                subscription.receive(invalid);
                throw new AssertionError("malformed epoch left the channel joined");
            } catch (org.json.JSONException refused) {
                // listen's finally reports the loss before closing this socket and starting a new join.
                channel.left();
            }
            check(client.current() == null && !subscription.receive(json("event", "phx_close", "topic", topic)),
                    "Realtime failure did not end the join");
        }
    }

    private static void productionCommandWireRoundTrip() throws Exception {
        Fixture f = new Fixture();
        CoreCommandBackend backend = new CoreCommandBackend(f.core, f.core.current());
        f.body = new JSONArray().put(queued()).toString();
        List<Queued> pending = backend.pending(PHONE);
        check(pending.equals(List.of(GOOD)), "Core queued command did not reproduce its exact binding");
        String query = f.last().getURL().getQuery();
        check(query.contains("user_id=eq." + OWNER) && query.contains("device_id=eq." + DEVICE)
                && query.contains("device_key_id=eq." + KEY) && query.contains("status=eq.queued"),
                "pending command read lost owner/device/key/status filters");
        JSONObject claim = new JSONObject().put("command_id", COMMAND).put("device_id", DEVICE)
                .put("session_id", SESSION).put("protocol_version", 1).put("kind", "snapshot")
                .put("issued_at", GOOD.issued().toString()).put("expires_at", GOOD.expires().toString())
                .put("correlation_id", GOOD.nonce()).put("args", new JSONObject());
        f.body = claim.toString();
        Claimed accepted = backend.claim(PHONE, GOOD);
        check(accepted.id().equals(COMMAND) && accepted.device().equals(DEVICE)
                && accepted.session().equals(SESSION) && accepted.kind() == Kind.SNAPSHOT
                && accepted.protocol() == 1 && accepted.nonce().equals(GOOD.nonce()), "claim fields changed");
        JSONObject request = new JSONObject(f.last().sent.toString(StandardCharsets.UTF_8));
        check(request.length() == 3 && request.getString("p_device").equals(DEVICE.toString())
                && request.getString("p_command").equals(COMMAND.toString())
                && request.getLong("p_expected_version") == GOOD.version(), "atomic claim fields changed");
        check(f.last().getURL().getPath().equals("/rest/v1/rpc/life_phone_command"), "claim endpoint changed");

        f.body = new JSONArray().put(new JSONObject().put("claimed_at", NOW.toString())).toString();
        check(backend.claimedAt(PHONE, GOOD).equals(NOW), "Core claim timestamp lost");
        String clockRead = f.last().getURL().getQuery();
        check(clockRead.contains("select=claimed_at") && clockRead.contains("id=eq." + COMMAND)
                && clockRead.contains("device_key_id=eq." + KEY) && clockRead.contains("status=eq.claimed"),
                "result clock must belong to the claimed command");
        f.body = "[]";
        check(backend.claimedAt(PHONE, GOOD) == null, "a missing claim supplied a completion time");
        f.body = new JSONArray().put(new JSONObject().put("claimed_at", "invalid")).toString();
        check(backend.claimedAt(PHONE, GOOD) == null, "a malformed claim supplied a completion time");

        // Preserve the signed text exactly, including whitespace and non-ASCII content.
        String resultJson = "{ \"protocol_version\":1, \"command_id\":\"" + COMMAND
                + "\", \"completed_at\":\"" + NOW + "\", \"outcome\":\"done\", \"payload\":{\"text\":\"α\"} }";
        byte[] signature = new byte[] {48, 6, 2, 1, 1, 2, 1, 1};
        f.body = "{}";
        backend.upload(PHONE, new SignedDeviceResult(new SignedDeviceResult.Context(OWNER, DEVICE, COMMAND, SESSION),
                resultJson.getBytes(StandardCharsets.UTF_8), signature));
        JSONObject upload = new JSONObject(f.last().sent.toString(StandardCharsets.UTF_8));
        check(upload.length() == 2 && upload.getString("result_json").equals(resultJson)
                && upload.getString("signature_der_base64").equals(Base64.getEncoder().encodeToString(signature)),
                "upload did not retain the original signed bytes and signature");
        check(f.last().getURL().getPath().equals("/functions/v1/mcp/life/device-result"), "result endpoint changed");
    }

    private static void legacyUploadsAndClaims() throws Exception {
        Fixture f = new Fixture();
        CoreCommandBackend backend = new CoreCommandBackend(f.core, f.core.current());
        for (Kind kind : List.of(Kind.ACT, Kind.TAB, Kind.LOOKUP)) {
            int version = kind == Kind.ACT ? 1 : 2;
            String wire = kind.name().toLowerCase(java.util.Locale.ROOT);
            f.body = new JSONArray().put(queued().put("kind", wire).put("protocol_version", version)
                    .put("drive_protocol", JSONObject.NULL).put("drive_kind", JSONObject.NULL)).toString();
            var command = new Queued(COMMAND, OWNER, DEVICE, KEY, SESSION, GRANT, 2, 1, version, kind,
                    GOOD.issued(), GOOD.expires(), GOOD.nonce());
            check(backend.pending(PHONE).equals(List.of(command)), "legacy queue binding changed for " + kind);
            var args = switch (kind) {
                case ACT -> json("snapshot_ref", "page1", "steps",
                        new JSONArray().put(json("kind", "click", "target_ref", "e1")));
                case TAB -> json("tab_ref", "t1");
                default -> json("query", "café");
            };
            f.body = json("command_id", COMMAND, "device_id", DEVICE, "session_id", SESSION,
                    "protocol_version", version, "kind", wire, "issued_at", command.issued().toString(),
                    "expires_at", command.expires().toString(), "correlation_id", command.nonce(), "args", args).toString();
            var claimed = backend.claim(PHONE, command);
            check(claimed.id().equals(COMMAND) && claimed.device().equals(DEVICE) && claimed.session().equals(SESSION)
                    && claimed.protocol() == version && claimed.kind() == kind && claimed.issued().equals(command.issued())
                    && claimed.expires().equals(command.expires()) && claimed.nonce().equals(command.nonce())
                    && claimed.args().toString().equals(args.toString()), "legacy claim changed for " + kind);
            var expected = json("protocol_version", version, "command_id", COMMAND.toString(), "completed_at", NOW.toString());
            if (version == 1) expected.put("outcome", "refused").put("payload", json("code", "unsupported"));
            else expected.put("result", json(kind == Kind.TAB ? "reason" : "code", "unsupported", "outcome", "refused"));
            byte[] bytes = ResultWire.encode(command, Outcome.refused("unsupported"), NOW);
            check(new String(bytes, StandardCharsets.UTF_8).equals(expected.toString()), "legacy bytes changed for " + kind);
            byte[] signature = {48, 6, 2, 1, 1, 2, 1, 1};
            f.body = "{}";
            backend.upload(PHONE, new SignedDeviceResult(new SignedDeviceResult.Context(OWNER, DEVICE, COMMAND, SESSION),
                    bytes, signature));
            JSONObject upload = requestJson(f.last());
            check(upload.length() == 2 && upload.getString("result_json").equals(expected.toString())
                    && upload.getString("signature_der_base64").equals(Base64.getEncoder().encodeToString(signature)),
                    "legacy upload or signature changed for " + kind);
        }
    }

    private static void legacyFillAndPayment() throws Exception {
        var command = new Queued(COMMAND, OWNER, DEVICE, KEY, SESSION, GRANT, 2, 1, 1, Kind.ACT,
                GOOD.issued(), GOOD.expires(), GOOD.nonce());
        var steps = new JSONArray().put(json("kind", "secure_fill", "fill_kind", "password", "target_ref", "e1"))
                .put(json("kind", "click", "target_ref", "e2"));
        var claim = new Claimed(COMMAND, DEVICE, SESSION, 1, Kind.ACT, GOOD.issued(), GOOD.expires(),
                GOOD.nonce(), json("snapshot_ref", "page1", "steps", steps));
        String origin = "https://shop.example";
        String frame = json("action", "secret.fill.password", "arrivalMillis", JSONObject.NULL,
                "expiresAtMillis", NOW.plusSeconds(60).toEpochMilli(), "field", "e1", "kind", "password",
                "origin", origin, "sender", JSONObject.NULL, "session", SESSION.toString(), "snapshot", "123-456:1",
                "step", COMMAND.toString(), "tab", "t1", "target", "1/2/3", "version", 1).toString();
        var proof = json("enrollment_id", OTHER.toString(), "key_id", "key1", "frame_json", frame,
                "signature_der_base64", "MAYCAQECAQE=");
        var approval = json("step_index", 0, "event", "approved_with_passkey", "origin", origin,
                "performed_at", NOW.toString(), "approval", proof);
        var filled = json("step_index", 0, "event", "password_filled", "origin", origin, "performed_at", NOW.toString());
        var rows = new JSONArray().put(json("step_index", 0, "outcome", "filled"))
                .put(json("step_index", 1, "outcome", "your_turn_payment"));
        var payment = json("step_index", 1, "origin", origin);
        var payload = json("kind", "steps", "results", rows, "audit", new JSONArray().put(approval).put(filled),
                "payment", payment);
        var handoff = new Outcome("handed_over", payload);
        FillVerifier verifier = (id, key, raw, signature) -> id.equals(OTHER) && key.equals("key1")
                && new String(raw, StandardCharsets.UTF_8).equals(frame)
                && java.util.Arrays.equals(signature, new byte[]{48, 6, 2, 1, 1, 2, 1, 1});
        byte[] exact = ResultWire.encode(command, handoff, NOW);
        check(ResultWire.fillReceipt(claim, exact, verifier) && !ResultWire.stepReceipt(claim, exact),
                "payment after secure fill must keep its exact approval evidence");
        check(!ResultWire.fillReceipt(claim, exact, (id, key, raw, signature) -> false), "unverified fill accepted");
        payment.put("step_index", 0);
        check(!ResultWire.fillReceipt(claim, ResultWire.encode(command, handoff, NOW), verifier),
                "payment hand-off accepted the wrong step");
        payment.put("step_index", 1);
        filled.put("origin", "https://other.example");
        check(!ResultWire.fillReceipt(claim, ResultWire.encode(command, handoff, NOW), verifier),
                "secure-fill evidence accepted a different origin");
    }

    private static void pendingDriveCarriers() throws Exception {
        Fixture f = new Fixture();
        CoreCommandBackend backend = new CoreCommandBackend(f.core, f.core.current());
        for (Kind kind : List.of(Kind.SNAPSHOT, Kind.SCREENSHOT, Kind.ACT)) {
            String wire = kind.name().toLowerCase(java.util.Locale.ROOT);
            var row = queued().put("kind", kind == Kind.ACT ? "act" : "snapshot")
                    .put("drive_protocol", 3).put("drive_kind", wire);
            f.body = new JSONArray().put(row).toString();
            var expected = new Queued(COMMAND, OWNER, DEVICE, KEY, SESSION, GRANT, 2, 1, 3, kind,
                    GOOD.issued(), GOOD.expires(), GOOD.nonce());
            check(backend.pending(PHONE).equals(List.of(expected)), "lost pending Drive carrier " + wire);
            String query = f.last().getURL().getQuery();
            check(query.contains("drive_protocol:args-%3Edrive_protocol,drive_kind:args-%3E%3Edrive_kind") &&
                    !query.contains(",args,"), "pending query must fetch only safe Drive markers");
        }
        f.body = new JSONArray().put(queued().put("drive_protocol", 3))
                .put(queued().put("drive_kind", "snapshot"))
                .put(queued().put("drive_protocol", "3").put("drive_kind", "snapshot"))
                .put(queued().put("drive_protocol", 3).put("drive_kind", "act"))
                .put(queued().put("drive_protocol", 3).put("drive_kind", "screenshot").put("kind", "act"))
                .put(queued().put("drive_protocol", 3).put("drive_kind", "history"))
                .put(queued().put("drive_protocol", 3).put("drive_kind", "snapshot").put("grant_id", JSONObject.NULL))
                .put(queued().put("drive_protocol", 3).put("drive_kind", "snapshot").put("session_id", JSONObject.NULL))
                .put(queued().put("drive_protocol", 3).put("drive_kind", "snapshot").put("protocol_version", 2))
                .put(queued().put("drive_protocol", 3).put("drive_kind", "snapshot").put("site_request", "request"))
                .put(queued().put("drive_protocol", JSONObject.NULL).put("drive_kind", JSONObject.NULL)).toString();
        check(backend.pending(PHONE).equals(List.of(GOOD)), "mixed or malformed Drive carriers reached the gateway");
    }

    private static void exactDriveUpload() throws Exception {
        Fixture f = new Fixture();
        CoreCommandBackend backend = new CoreCommandBackend(f.core, f.core.current());
        var claim = new JSONObject().put("command_id", COMMAND).put("device_id", DEVICE).put("session_id", SESSION)
                .put("protocol_version", 3).put("kind", "screenshot").put("issued_at", GOOD.issued().toString())
                .put("expires_at", GOOD.expires().toString()).put("correlation_id", GOOD.nonce())
                .put("args", new JSONObject().put("marks", true));
        f.body = claim.toString();
        Queued queued = new Queued(COMMAND, OWNER, DEVICE, KEY, SESSION, GRANT, 2, 1, 3, Kind.SCREENSHOT,
                GOOD.issued(), GOOD.expires(), GOOD.nonce());
        var accepted = backend.claim(PHONE, queued);
        check(accepted.protocol() == 3 && accepted.kind() == Kind.SCREENSHOT && accepted.args().getBoolean("marks")
                && accepted.session().equals(SESSION) && accepted.nonce().equals(queued.nonce())
                && accepted.expires().equals(queued.expires()), "screenshot claim lost its binding");
        var work = new Work(queued, accepted, DRIVE, () -> true);
        var payload = json("kind", "screenshot").put("screenshot", json("id", "s4"))
                .put("image", json("mime", "image/jpeg").put("bytes", 4));
        byte[] bytes = ResultWire.encode(queued, Outcome.screenshot(work,
                json("payload", payload).put("image_base64", "/9j/2Q==")), NOW);
        byte[] signature = new byte[] {48, 6, 2, 1, 1, 2, 1, 1};
        f.body = "{}";
        backend.upload(PHONE, new SignedDeviceResult(new SignedDeviceResult.Context(OWNER, DEVICE, COMMAND, SESSION),
                bytes, signature));
        JSONObject upload = new JSONObject(f.last().sent.toString(StandardCharsets.UTF_8));
        String exact = upload.getString("result_json");
        check(exact.equals(new String(bytes, StandardCharsets.UTF_8))
                && new JSONObject(exact).getString("image_base64").equals("/9j/2Q==") && upload.length() == 2
                && upload.getString("signature_der_base64").equals(Base64.getEncoder().encodeToString(signature)),
                "v3 envelope or signature changed during upload");
    }

    private static void malformedRowsCannotBecomeCommands() throws Exception {
        Fixture f = new Fixture();
        CoreCommandBackend backend = new CoreCommandBackend(f.core, f.core.current());
        f.body = new JSONArray().put(queued().put("version", "1"))
                .put(queued().put("issued_at", "not-a-date")).put(queued()).toString();
        check(backend.pending(PHONE).equals(List.of(GOOD)), "a malformed row hid valid work or became a command");
        f.body = new JSONArray().put(new JSONObject().put("enabled", "true").put("generation", 2)).toString();
        fails(() -> backend.policy(PHONE), "a string enabled flag was accepted");
        f.body = new JSONObject().put("command_id", COMMAND).put("protocol_version", 1).toString();
        fails(() -> backend.claim(PHONE, GOOD), "an incomplete claim was accepted");
        f.body = "null";
        check(backend.claim(PHONE, GOOD) == null, "a lost atomic claim was treated as work");
    }

    private static void stopReceiptAllowsTheNewGeneration() throws Exception {
        Fixture core = new Fixture();
        try (var phone = new CommandGatewayTest.Fixture()) {
            var binding = core.core.current();
            var connection = new AndroidLifeGateway.Connection(PHONE, phone.gateway, binding, null, "a".repeat(64));
            var previous = phone.open();
            core.body = new JSONObject().put("generation", 3).put("stopped_at", NOW.toString()).toString();
            AndroidLifeGateway.notifyCoreOfStop(core.core, binding, () -> connection);
            check("/rest/v1/rpc/life_stop_all".equals(core.last().getURL().getPath())
                    && "POST".equals(core.last().getRequestMethod()), "Stop did not use the first-party receipt endpoint");
            check(!previous.active() && phone.core.closed.get() == 1, "the Stop receipt left an older lease active");
            try {
                phone.open();
                throw new AssertionError("an older generation reopened after the Stop receipt");
            } catch (IllegalStateException expected) {
                // An older approval cannot reopen a window after Core Stop.
            }

            var fresh = new AtomicReference<CommandGateway.Window>();
            core.onInput = () -> {
                phone.core.policy = new Policy(true, 3);
                fresh.set(phone.open(new Permit(Mode.DRIVE, SESSION, CLIENT, GRANT, 3, DRIVE.ends()),
                        phone.recipient));
            };
            AndroidLifeGateway.notifyCoreOfStop(core.core, binding, () -> connection);
            check(fresh.get() != null && fresh.get().active() && phone.core.closed.get() == 1,
                    "a delayed Stop receipt closed the newly enabled generation it reported");
        }
    }

    private static void ownerPhoneWritesRequireTheRealCoreContract() throws Exception {
        for (boolean lookup : List.of(true, false)) {
            Fixture f = new Fixture();
            try (var phone = new CommandGatewayTest.Fixture()) {
                var binding = f.core.current();
                var connection = new AndroidLifeGateway.Connection(PHONE, phone.gateway, binding, null, "a".repeat(64));
                var operations = new CorePhoneOperations(f.core, Clock.fixed(NOW, ZoneOffset.UTC));
                f.body = new JSONArray().put(json("enabled", true, "generation", 2)).toString();
                f.onInput = () -> f.status = 403;
                var authorization = phone.gateway.beginAuthorization();
                try {
                    if (lookup) AndroidLifeGateway.available(() -> operations.approveLookup(connection, authorization, lookupRequest()));
                    else AndroidLifeGateway.available(() -> operations.startBrowser(connection, authorization, Mode.DRIVE,
                            null, "Read the sample", "research", false));
                    throw new AssertionError("A service-only Core operation created a local permit");
                } catch (AndroidLifeGateway.UpdateRequired expected) {
                    check(expected.getMessage().contains("needs a Lemma update"), "missing update state");
                }
                check(f.opened.size() == 2 && !phone.gateway.hasWindows() && phone.core.opened.get() == 0,
                        "Core refusal opened a window or tried another operation");
                var write = f.last();
                check("POST".equals(write.getRequestMethod())
                        && ("Bearer " + f.session.get().token()).equals(write.getRequestProperty("Authorization")),
                        "The phone operation did not use the app's own token");
                var body = new JSONObject(write.sent.toString(StandardCharsets.UTF_8));
                if (lookup) {
                    check("/rest/v1/rpc/life_phone_decide_access".equals(write.getURL().getPath())
                            && DEVICE.toString().equals(body.getString("p_device"))
                            && OWNER.toString().equals(body.getString("p_owner")) && body.isNull("p_session")
                            && OTHER.toString().equals(body.getString("p_request")) && body.getBoolean("p_allow"),
                            "The phone sent a different access approval than OS-F3 defines");
                } else {
                    check("/rest/v1/life_browser_sessions".equals(write.getURL().getPath())
                            && "return=representation".equals(write.getRequestProperty("Prefer"))
                            && DEVICE.toString().equals(body.getString("device_id"))
                            && OWNER.toString().equals(body.getString("user_id")) && body.getInt("generation") == 2
                            && "drive".equals(body.getString("mode")) && "research".equals(body.getString("preset")),
                            "Browser start did not use the owner, selected preset and enrolled phone scope");
                }
            }
        }
    }

    /**
     * The transport fixture follows Core at 8c44f865c90e0826bc501422f8bcc01ac03e9e27,
     * supabase/migrations/20261218023601_life_mcp_browser.sql. life_browser_begin checks pause
     * before attach admission and creates a distinct approval (318–355, 394–405). It queues an
     * approved attach with a null command session_id (427–449). life_browser_release sets the
     * chat binding only after the matching verified phone result (516–557).
     */
    private static void samePhoneAttachSurvivesBackgroundPause() throws Exception {
        Fixture core = new Fixture();
        try (var phone = new CommandGatewayTest.Fixture()) {
            var connection = new AndroidLifeGateway.Connection(PHONE, phone.gateway, core.core.current(), null, "a".repeat(64));
            var operations = new CorePhoneOperations(core.core, Clock.fixed(NOW, ZoneOffset.UTC));
            var permit = new Permit(Mode.DRIVE, SESSION, null, null, 2, NOW.plusSeconds(900));
            var line = new AndroidLifeGateway.BrowserAttachment("ABC-123", "fixture-attach", NOW.plusSeconds(300));
            var started = new AndroidLifeGateway.BrowserWindow(phone.gateway.beginAuthorization().complete(permit), line);
            var session = json("id", SESSION, "user_id", OWNER, "device_id", DEVICE, "device_key_id", KEY,
                    "generation", 2, "mode", "drive", "client_id", null, "state", "waiting_for_chat",
                    "expires_at", permit.ends().toString(), "ended_at", null);
            var request = new AndroidLifeGateway.AccessRequest(OTHER, CLIENT, "Fixture chat", Mode.DRIVE,
                    "attach", SESSION, List.of(), "Read the sample", 15, NOW.plusSeconds(300));

            // The same-phone Open Claude detaches command authority before notifying Core.
            var first = phone.gateway.open(started.approval(), phone.recipient);
            first.pause();
            check(!first.active() && !phone.gateway.hasWindows(), "Opening Claude kept the AI window active");
            pauseBrowserRow(core, operations, connection, session, false);
            check("waiting_for_owner".equals(initialAttachAdmission(session)),
                    "Core refused the unbound attach before it could ask the owner");
            check(session.isNull("client_id"), "A proposed attach bound the chat without separate approval");

            // Owner Give back verifies the live waiting row and does not promote it to active in Core.
            var resumed = resumeWithoutCoreWrite(core, operations, connection, phone.gateway, started, session);
            check(permit.equals(resumed.approval().permit()) && line.equals(resumed.attachment()),
                    "Returning to the browser lost the original capability or attach line");
            check("waiting_for_owner".equals(initialAttachAdmission(session)),
                    "Give back approved the pending attach or blocked its retry");

            var second = phone.gateway.open(resumed.approval(), phone.recipient);
            core.body = "true";
            core.onInput = () -> {
                var call = core.last();
                check("/rest/v1/rpc/life_phone_decide_access".equals(call.getURL().getPath()),
                        "Separate attach approval did not use the owner decision RPC");
                var decision = requestJson(call);
                check(OTHER.toString().equals(decision.optString("p_request"))
                                && SESSION.toString().equals(decision.optString("p_session"))
                                && decision.optBoolean("p_allow"),
                        "Attach approval changed its exact request or session");
                core.body = new JSONArray().put(json("id", GRANT, "user_id", OWNER, "request_id", OTHER,
                        "client_id", CLIENT, "scope", "life.browser", "generation", 2,
                        "issued_at", NOW.toString(), "expires_at", permit.ends().toString(),
                        "revoked_at", null)).toString();
                core.onInput = () -> {};
            };
            var approved = operations.approveAttach(connection, resumed, request);
            check(GRANT.equals(approved), "Separate attach approval lost the Core grant");
            check("waiting_for_chat".equals(session.getString("state")) && session.isNull("client_id"),
                    "Approving the grant bound the chat before the phone received its attach");

            // Core creates the attach command against the exact approved grant while the seat is unbound.
            var attach = new Queued(COMMAND, OWNER, DEVICE, KEY, null, approved, 2, 1, 1, Kind.ATTACH,
                    NOW, NOW.plusSeconds(20), "fixture-attach-call");
            phone.core.authority = new Authority(GOOD_POLICY,
                    new Session(SESSION, DEVICE, KEY, null, Mode.DRIVE, 2, session.getString("state"), permit.ends()),
                    new Grant(approved, CLIENT, "life.browser", 2, NOW, permit.ends(), false));
            phone.core.claim = queued -> new Claimed(queued.id(), DEVICE, null, queued.protocol(), queued.kind(),
                    queued.issued(), queued.expires(), queued.nonce(), json("attach_ref", line.reference()));
            phone.result = CompletableFuture.completedFuture(Outcome.done(json("session_id", SESSION)));
            phone.core.commands = List.of(attach);
            phone.gateway.wake();
            var receipt = phone.core.uploads.poll(2, TimeUnit.SECONDS);
            check(receipt != null && new SignedDeviceResult.Context(OWNER, DEVICE, COMMAND, null).equals(receipt.context()),
                    "The gateway did not upload the attach command's signed result");
            phone.core.commands = List.of();
            check("waiting_for_chat".equals(session.getString("state")) && session.isNull("client_id"),
                    "A queued or uploaded attach bound the chat before Core released the result");

            // A signed attach may already have been sent when the phone leaves again.
            second.pause();
            pauseBrowserRow(core, operations, connection, session, false);
            check(!phone.gateway.hasWindows() && "waiting_for_chat".equals(session.getString("state")),
                    "Leaving during the approved attach incorrectly closed the Core admission route");
            var result = new JSONObject(new String(receipt.resultUtf8(), StandardCharsets.UTF_8));
            check("done".equals(result.getString("outcome"))
                            && SESSION.toString().equals(result.getJSONObject("payload").getString("session_id")),
                    "The attach result could not release the requested Core session");
            session.put("client_id", CLIENT.toString()).put("state", "active");
            // Core's signed release won that race. Give back must also accept its verified active row.
            var bound = resumeWithoutCoreWrite(core, operations, connection, phone.gateway, resumed, session);
            check(bound.approval().permit().equals(permit) && line.equals(bound.attachment()),
                    "A late, signed Core bind made the original seat impossible to resume");

            var third = phone.gateway.open(bound.approval(), phone.recipient);
            third.pause();
            pauseBrowserRow(core, operations, connection, session, false);
            check("paused".equals(session.getString("state")) && CLIENT.toString().equals(session.getString("client_id")),
                    "The bound active session was not paused with its exact client");
            session.put("state", "active");
            pauseBrowserRow(core, operations, connection, session, true);
            check("handed_over".equals(session.getString("state")), "A bound owner takeover was not retained");
        }
    }

    /** Applies PostgREST's state/client filters to the current Core row before accepting its PATCH. */
    private static void pauseBrowserRow(Fixture core, CorePhoneOperations operations,
            AndroidLifeGateway.Connection connection, JSONObject row, boolean handedOver) throws IOException {
        core.body = "[]";
        core.onInput = () -> {
            var write = core.last();
            check("PATCH".equals(write.getRequestMethod()), "Core pause was not a session PATCH");
            var query = List.of(write.getURL().getQuery().split("&"));
            String state = row.optString("state");
            boolean active = query.contains("state=eq.active");
            boolean legacy = query.contains("state=in.(active,waiting_for_chat)");
            check(active || legacy, "Unexpected Core pause state filter");
            boolean matchesState = "active".equals(state) || legacy && "waiting_for_chat".equals(state);
            boolean matchesClient = !query.contains("client_id=not.is.null") || !row.isNull("client_id");
            if (matchesState && matchesClient) {
                put(row, "state", requestJson(write).optString("state"));
            }
        };
        operations.pauseBrowser(connection, SESSION, handedOver);
    }

    /** Browser-owning MCP actor with a current general grant, but no trust or exact attach grant yet. */
    private static String initialAttachAdmission(JSONObject session) {
        String state = session.optString("state");
        if ("paused".equals(state) || "handed_over".equals(state)) return state;
        check("waiting_for_chat".equals(state) && session.isNull("client_id"),
                "The Core fixture must admit a separately approved attach on an unbound waiting row");
        return "waiting_for_owner";
    }

    private static JSONObject requestJson(FakeConnection call) {
        try {
            return new JSONObject(call.sent.toString(StandardCharsets.UTF_8));
        } catch (org.json.JSONException invalid) {
            throw new AssertionError("The phone sent invalid JSON", invalid);
        }
    }

    private static AndroidLifeGateway.BrowserWindow resumeWithoutCoreWrite(Fixture core,
            CorePhoneOperations operations, AndroidLifeGateway.Connection connection, CommandGateway commands,
            AndroidLifeGateway.BrowserWindow previous, JSONObject session) throws IOException {
        core.body = new JSONArray().put(json("enabled", true, "generation", 2)).toString();
        core.onInput = () -> {
            var request = core.last();
            if ("/rest/v1/life_policy".equals(request.getURL().getPath())) {
                core.body = new JSONArray().put(session).toString();
            } else {
                check("GET".equals(request.getRequestMethod()), "Give back wrote to an already eligible Core row");
            }
        };
        return operations.resumeBrowser(connection, commands.beginAuthorization(), previous);
    }

    private static void lookupApprovalBindsTheReturnedGrantAndLocalStop() throws Exception {
        for (boolean stopped : List.of(false, true)) {
            Fixture f = new Fixture();
            try (var phone = new CommandGatewayTest.Fixture()) {
                var binding = f.core.current();
                var connection = new AndroidLifeGateway.Connection(PHONE, phone.gateway, binding, null, "a".repeat(64));
                var operations = new CorePhoneOperations(f.core, Clock.fixed(NOW, ZoneOffset.UTC));
                var openAt = NOW.plusSeconds(600);
                String row = new JSONArray().put(json("id", GRANT, "user_id", OWNER, "request_id", OTHER,
                        "client_id", CLIENT, "scope", "life.lookup", "generation", 2,
                        "issued_at", NOW.minusSeconds(1).toString(), "expires_at", openAt.toString(), "revoked_at", null)).toString();
                var replies = new AtomicInteger();
                f.body = new JSONArray().put(json("enabled", true, "generation", 2)).toString();
                f.onInput = () -> {
                    switch (replies.incrementAndGet()) {
                        case 1 -> f.body = "true";
                        case 2 -> f.body = row;
                        case 3 -> { if (stopped) phone.gateway.stopLocal(); }
                        default -> throw new AssertionError("Unexpected approval request");
                    }
                };
                try {
                    var authorized = operations.approveLookup(connection, phone.gateway.beginAuthorization(), lookupRequest());
                    check(!stopped && authorized.current() && authorized.permit().equals(
                            new Permit(Mode.LOOKUP, null, CLIENT, GRANT, 2, openAt)), "invalid lookup grant admitted");
                } catch (IllegalStateException refused) {
                    check(stopped, "a live approved lookup was rejected");
                }
                check(f.opened.size() == 3 && f.last().getURL().getQuery().contains("request_id=eq." + OTHER)
                        && phone.core.opened.get() == 0, "lookup authorization replaced or opened the pending grant");
            }
        }
    }

    private static void lifePushRegistrationKeepsTheTimerTokenSeparate() throws Exception {
        Fixture f = new Fixture();
        var binding = f.core.current();
        String key = "p256v1:" + "A".repeat(44);
        String timer = "fixture-timer-registration-token";
        String life = "fixture-life-registration-token";
        f.body = "{\"registered\":true}";
        check(!AndroidLifeGateway.registerNotificationToken(f.core, binding, key, timer, timer, "2.0.0")
                && f.opened.isEmpty(), "A duplicate Firebase token could displace timer registration");
        check(AndroidLifeGateway.registerNotificationToken(f.core, binding, key, life, timer, "2.0.0"),
                "The dedicated Life token did not register");
        check(AndroidLifeGateway.registerNotificationToken(f.core, binding, key, life, null, "2.0.0"),
                "Life-only Canary incorrectly required a default timer Firebase installation");
        var request = new JSONObject(f.last().sent.toString(StandardCharsets.UTF_8));
        check(f.last().getURL().getPath().equals("/rest/v1/rpc/register_push_token") && request.length() == 3
                && key.equals(request.getString("p_key")) && life.equals(request.getString("p_token"))
                && "2.0.0".equals(request.getString("p_app_version")), "Life token registration lost the A5 app-device binding");
    }

    private static AndroidLifeGateway.AccessRequest lookupRequest() {
        return new AndroidLifeGateway.AccessRequest(OTHER, CLIENT, "Fixture chat", Mode.LOOKUP,
                "lookup", null, List.of("fixtures"), "Read a connected source", 15, NOW.plusSeconds(30));
    }

    private static JSONObject queued() {
        return json("id", COMMAND, "user_id", OWNER, "device_id", DEVICE,
                "device_key_id", KEY, "session_id", SESSION, "grant_id", GRANT,
                "generation", 2, "version", 1, "protocol_version", 1, "kind", "snapshot",
                "issued_at", GOOD.issued().toString(), "expires_at", GOOD.expires().toString(),
                "correlation_id", GOOD.nonce());
    }

    private static JSONObject claims() {
        return json("sub", OWNER.toString(), "iss", CoreAccess.ORIGIN.resolve("/auth/v1").toString(),
                "aud", "authenticated", "role", "authenticated", "is_anonymous", false,
                "session_id", AUTH.toString(), "exp", NOW.plusSeconds(600).getEpochSecond());
    }

    private static JSONObject json(Object... fields) {
        JSONObject value = new JSONObject();
        for (int i = 0; i < fields.length; i += 2) put(value, (String) fields[i], fields[i + 1]);
        return value;
    }

    private static CoreAccess.AppSession session(JSONObject claims) {
        String token = "eyJhbGciOiJFUzI1NiJ9."
                + Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toString().getBytes(StandardCharsets.UTF_8))
                + ".Zml4dHVyZQ";
        return new CoreAccess.AppSession(CoreAccess.ORIGIN.toString(), "fixture_publishable_key", token,
                OWNER.toString(), NOW.plusSeconds(1800).toEpochMilli());
    }

    @FunctionalInterface
    private interface IoCall { void run() throws IOException; }

    private static void fails(IoCall call, String message) throws Exception {
        try { call.run(); } catch (IOException expected) { return; }
        throw new AssertionError(message);
    }

    private static final class Fixture {
        final AtomicReference<CoreAccess.AppSession> session = new AtomicReference<>(session(claims()));
        final List<FakeConnection> opened = new ArrayList<>();
        String body = "{}";
        int status = 200;
        Runnable onInput = () -> {};
        final CoreAccess core = new CoreAccess(session::get, Clock.fixed(NOW, ZoneOffset.UTC), uri -> {
            FakeConnection connection = new FakeConnection(uri, body, status, onInput);
            opened.add(connection);
            return connection;
        });
        FakeConnection last() { return opened.get(opened.size() - 1); }
    }

    private static final class FakeConnection extends HttpsURLConnection {
        final ByteArrayOutputStream sent = new ByteArrayOutputStream();
        final String body;
        final int status;
        final Runnable onInput;
        boolean disconnected;
        FakeConnection(URI uri, String body, int status, Runnable onInput) throws IOException {
            super(uri.toURL());
            this.body = body;
            this.status = status;
            this.onInput = onInput;
        }
        @Override public void setRequestMethod(String value) throws java.net.ProtocolException {
            // The JDK base connection rejects PATCH before a simulated Android request can reach Core.
            if ("PATCH".equals(value)) method = value;
            else super.setRequestMethod(value);
        }
        @Override public OutputStream getOutputStream() { return sent; }
        @Override public InputStream getInputStream() {
            onInput.run();
            return new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
        }
        @Override public int getResponseCode() { return status; }
        @Override public void disconnect() { disconnected = true; }
        @Override public boolean usingProxy() { return false; }
        @Override public void connect() {}
        @Override public String getCipherSuite() { return "fixture"; }
        @Override public Certificate[] getLocalCertificates() { return null; }
        @Override public Certificate[] getServerCertificates() { return new Certificate[0]; }
    }
}
