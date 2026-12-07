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
        productionCommandWireRoundTrip();
        ownerPhoneWritesRequireTheRealCoreContract();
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
