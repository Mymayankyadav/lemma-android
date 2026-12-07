package io.github.mymayankyadav.lemma.gateway;

import static io.github.mymayankyadav.lemma.gateway.CommandGateway.*;
import static io.github.mymayankyadav.lemma.gateway.WireValues.*;

import io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessCoordinator;
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessCoordinatorTest;
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessCoordinatorTest.IdleRevocationPhone;
import io.github.mymayankyadav.lemma.gateway.keys.SiteAccessA5Fixture;
import io.github.mymayankyadav.lemma.gateway.keys.SignedDeviceResult;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.Certificate;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Comparator;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONArray;
import org.json.JSONObject;

/** Exercises Core's stored carrier, projected claim and signed upload through the production readers. */
public final class SiteAccessGatewayTransportTest {
    private static final Instant NOW = Instant.parse("2026-12-07T00:00:30Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final UUID OWNER = UUID.fromString("63000000-0000-4000-8000-000000000001");
    private static final UUID CLIENT = UUID.fromString("63000000-0000-4000-8000-000000000006");
    private static final UUID GRANT = UUID.fromString("63000000-0000-4000-8000-000000000007");

    public static void main(String[] args) throws Exception {
        Path fixtures = Path.of(args[0]);
        var list = fixtures(fixtures, "list");
        var revoke = fixtures(fixtures, "revoke");
        var request = fixtures(fixtures, "request");
        idle(list, Kind.SITE_ACCESS_LIST, 0);
        idle(revoke, Kind.SITE_ACCESS_REVOKE, 0);
        idle(revoke, Kind.SITE_ACCESS_REVOKE, 1);
        installedRevokeOnTwoIdlePhones(revoke);
        for (int i = 0; i < request.getJSONArray("validDeviceResults").length(); i++) {
            request(request, i);
        }
        ordinaryDriveCannotClaimSiteCarriers(revoke);
        exactInventoryClaim(list);
        rejectsDifferentProjectedClaim(request);
        rejectsUnacknowledgedResult(list);
        System.out.println("A20_GATEWAY_TRANSPORT_PASS");
    }

    private static JSONObject fixtures(Path root, String kind) throws Exception {
        return new JSONObject(Files.readString(root.resolve("site-access-" + kind + ".fixtures.json")));
    }

    private static void idle(JSONObject cases, Kind kind, int selector) throws Exception {
        try (var fixture = new Fixture(cases, selector, 0)) {
            fixture.queued = false;
            try (var receiver = fixture.gateway.installSiteAccess(work -> fixture.deliver(work, kind))) {
                check(!fixture.gateway.hasWindows(), "Settings opened a browser window");
                check(fixture.listed.await(5, TimeUnit.SECONDS), "Settings did not start an idle reader");
                fixture.queued = true;
                fixture.realtimeWake.get().run();
                fixture.uploaded.get(5, TimeUnit.SECONDS);
                check(fixture.claimed.equals(fixture.commandId), "Idle Settings did not claim the projected command");
                check(!fixture.gateway.hasWindows(), "Settings installed an ordinary command permit");
                check(fixture.work.get().claim().session() == null, "Sessionless claim obtained a Drive session");
            }
        }
    }

    private static void installedRevokeOnTwoIdlePhones(JSONObject cases) throws Exception {
        var installedCommand = new JSONObject(cases.getJSONArray("validCommands").getJSONObject(1).toString());
        var result = cases.getJSONArray("validDeviceResults").getJSONObject(0);
        var args = installedCommand.getJSONObject("args");
        String origin = args.getJSONObject("target").getString("origin");
        args.put("revoked_from", "ipad");
        var otherCommand = new JSONObject(installedCommand.toString()).put("command_id", UUID.randomUUID().toString())
                .put("device_id", UUID.randomUUID().toString());
        var otherResult = new JSONObject(result.toString()).put("command_id", otherCommand.getString("command_id"));

        Path directory = Files.createTempDirectory("a20-gateway-phones-");
        try (var first = new Fixture(installedCommand, result); var second = new Fixture(otherCommand, otherResult)) {
            var withDefault = SiteAccessCoordinatorTest.idleRevocationPhone(directory.resolve("with-default"),
                    OWNER.toString(), first.phone.device().toString(), "a".repeat(64), origin, true, CLOCK);
            var withGrant = SiteAccessCoordinatorTest.idleRevocationPhone(directory.resolve("with-grant"),
                    OWNER.toString(), second.phone.device().toString(), "b".repeat(64), origin, false, CLOCK);
            check(!withDefault.coordinator().installedSiteBlocked(origin)
                    && withGrant.coordinator().snapshot(null).grants().size() == 1, "The phones did not start with different defaults");

            try (var one = first.gateway.installSiteAccess(work -> applyInstalledRevoke(first, work, withDefault));
                 var two = second.gateway.installSiteAccess(work -> applyInstalledRevoke(second, work, withGrant))) {
                CompletableFuture.allOf(first.uploaded, second.uploaded).get(5, TimeUnit.SECONDS);
                check(!first.gateway.hasWindows() && !second.gateway.hasWindows(), "An idle delivery started a Drive window");
                check(withDefault.coordinator().installedSiteBlocked(origin), "The installed origin was not blocked");
                var secondState = withGrant.coordinator().snapshot(null);
                check(secondState.grants().isEmpty() && secondState.revokedGrantIds().contains(withGrant.grantId()),
                        "A phone without the installed origin failed to revoke its local grant");
                check(withGrant.audit().stream().anyMatch(row -> row.event() == SiteAccessCoordinator.Event.REVOCATION
                        && row.origin().equals(origin) && row.source() == SiteAccessCoordinator.Source.IPAD
                        && row.level() == SiteAccessCoordinator.Level.EVERYDAY
                        && row.duration() == SiteAccessCoordinator.Duration.UNTIL_REVOKED),
                        "The second phone did not record the revoked grant's metadata and provenance");
            }
        } finally {
            try (var paths = Files.walk(directory)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    private static CompletableFuture<Void> applyInstalledRevoke(Fixture fixture, SiteAccessWork work, IdleRevocationPhone phone) {
        var args = work.claim().args();
        try {
            var target = args.getJSONObject("target");
            check("installed".equals(target.getString("kind")) && "ipad".equals(args.getString("revoked_from")),
                    "The authenticated claim changed the installed selector or source");
            var selector = new SiteAccessCoordinator.Revocation(null, target.getString("origin"));
            return phone.coordinator().revokeFromCommand(uuid(args, "operation_id").toString(), selector,
                    SiteAccessCoordinator.Source.IPAD, null).thenCompose(ack -> {
                        check(ack.revoked(), "The local store refused the verified origin revocation");
                        return fixture.deliver(work, Kind.SITE_ACCESS_REVOKE);
                    }).whenComplete((unused, error) -> {
                        if (error != null) fixture.uploaded.completeExceptionally(error);
                    });
        } catch (Exception invalid) {
            fixture.uploaded.completeExceptionally(invalid);
            return CompletableFuture.failedFuture(invalid);
        }
    }

    private static void request(JSONObject cases, int outcome) throws Exception {
        try (var fixture = new Fixture(cases, 0, outcome);
             var idle = fixture.gateway.installSiteAccess(work -> {
                 fixture.uploaded.completeExceptionally(new AssertionError("Idle Settings received a Drive request"));
                 return CompletableFuture.completedFuture(null);
             })) {
            check(fixture.listed.await(5, TimeUnit.SECONDS), "Idle receiver did not inspect queued commands");
            check(fixture.claimed == null, "A request was claimed with no Drive permit");
            try (var window = fixture.openDrive();
                 var request = fixture.gateway.openSiteAccessRequest(fixture.drive,
                         work -> fixture.deliver(work, Kind.SITE_ACCESS_REQUEST))) {
                fixture.uploaded.get(5, TimeUnit.SECONDS);
                check(fixture.work.get().claim().session().equals(fixture.drive), "Request lost its session binding");
                fixture.gateway.stopLocal();
                check(!fixture.work.get().current().getAsBoolean(), "Stop left a protocol-2 claim live");
            }
        }
    }

    private static void ordinaryDriveCannotClaimSiteCarriers(JSONObject cases) throws Exception {
        try (var fixture = new Fixture(cases, 0, 0);
             var window = fixture.openDrive()) {
            check(fixture.listed.await(5, TimeUnit.SECONDS), "Drive did not inspect queued commands");
            // A following read completes on the same ordinary worker after it examined the site carrier.
            fixture.gateway.wake();
            check(fixture.listedAgain.await(5, TimeUnit.SECONDS), "Drive did not finish inspecting site commands");
            check(fixture.claimed == null, "The ordinary claimant stole the sessionless revoke");
            try (var idle = fixture.gateway.installSiteAccess(work -> fixture.deliver(work, Kind.SITE_ACCESS_REVOKE))) {
                fixture.uploaded.get(5, TimeUnit.SECONDS);
            }
        }
    }

    private static void exactInventoryClaim(JSONObject cases) throws Exception {
        try (var fixture = new Fixture(cases, 0, 0)) {
            fixture.queued = false;
            try (var idle = fixture.gateway.installSiteAccess(work -> {
                fixture.uploaded.completeExceptionally(new AssertionError("A background read stole the exact inventory claim"));
                return CompletableFuture.completedFuture(null);
            })) {
                var work = fixture.gateway.claimSiteAccessInventory(() -> fixture.backend.queueSiteAccessInventory(fixture.phone));
                fixture.deliver(work, Kind.SITE_ACCESS_LIST).get(5, TimeUnit.SECONDS);
                fixture.uploaded.get(5, TimeUnit.SECONDS);
                check(work.command().version() == 7, "Inventory used a different version from its receipt");
            }
        }
    }

    private static void rejectsDifferentProjectedClaim(JSONObject cases) throws Exception {
        try (var fixture = new Fixture(cases, 0, 1);
             var idle = fixture.gateway.installSiteAccess(work -> CompletableFuture.completedFuture(null));
             var window = fixture.openDrive()) {
            fixture.projectedKind = "tab";
            try (var receiver = fixture.gateway.openSiteAccessRequest(fixture.drive,
                    work -> fixture.deliver(work, Kind.SITE_ACCESS_REQUEST))) {
                check(fixture.rejected.await(5, TimeUnit.SECONDS), "A mismatched projected claim was accepted");
                check(fixture.work.get() == null, "An unverified claim reached the site-access recipient");
            }
        }
    }

    private static void rejectsUnacknowledgedResult(JSONObject cases) throws Exception {
        try (var fixture = new Fixture(cases, 0, 0)) {
            var context = new SignedDeviceResult.Context(OWNER, fixture.phone.device(), fixture.commandId, null);
            var signed = fixture.signer.signer().sign(context, fixture.expectedResult);
            fixture.claimed = fixture.commandId;
            fixture.resultStatus = 409;
            check(!fixture.backend.uploadSiteAccess(signed.resultUtf8(), signed.signatureDer()), "Conflict confirmed a site result");
            fixture.resultStatus = 200;
            try {
                fixture.backend.uploadSiteAccess(signed.resultUtf8(), signed.signatureDer());
                throw new AssertionError("A non-204 response confirmed a site result");
            } catch (IOException expected) {
                check(!fixture.uploaded.isDone(), "No 204 response was delivered");
            }
            fixture.auth.set(null);
            try {
                fixture.backend.uploadSiteAccess(signed.resultUtf8(), signed.signatureDer());
                throw new AssertionError("The former owner still uploaded after sign-out");
            } catch (IOException expected) {
                check(!fixture.uploaded.isDone(), "An expired app session sent an upload");
            }
        }
    }

    private static final class Fixture implements AutoCloseable {
        final AtomicReference<CoreAccess.AppSession> auth;
        final AtomicReference<SiteAccessWork> work = new AtomicReference<>();
        final AtomicReference<Runnable> realtimeWake = new AtomicReference<>();
        final CountDownLatch listed = new CountDownLatch(1);
        final CountDownLatch listedAgain = new CountDownLatch(2);
        final CountDownLatch rejected = new CountDownLatch(1);
        final CompletableFuture<Void> uploaded = new CompletableFuture<>();
        final JSONObject command;
        final JSONObject stored;
        final byte[] expectedResult;
        final UUID commandId;
        final UUID drive;
        final Phone phone;
        final SiteAccessA5Fixture signer;
        final CoreCommandBackend backend;
        final CommandGateway gateway;
        volatile UUID claimed;
        volatile boolean queued = true;
        volatile String projectedKind;
        volatile int resultStatus = 204;

        Fixture(JSONObject cases, int commandIndex, int resultIndex) throws Exception {
            this(cases.getJSONArray("validCommands").getJSONObject(commandIndex),
                    cases.getJSONArray("validDeviceResults").getJSONObject(resultIndex));
        }

        Fixture(JSONObject command, JSONObject result) throws Exception {
            this.command = command;
            commandId = uuid(command, "command_id");
            drive = command.has("session_id") ? uuid(command, "session_id") : UUID.randomUUID();
            phone = new Phone(OWNER, uuid(command, "device_id"), UUID.randomUUID(), UUID.randomUUID());
            auth = new AtomicReference<>(firstPartySession(phone.authSession()));
            projectedKind = text(command, "kind");
            var request = command.has("session_id");
            var args = command.getJSONObject("args");
            stored = json("id", commandId.toString(), "user_id", OWNER.toString(), "device_id", phone.device().toString(),
                    "device_key_id", phone.key().toString(), "session_id", request ? drive.toString() : null,
                    "grant_id", request ? GRANT.toString() : null, "kind", request ? "tab" : "attach",
                    "protocol_version", command.getInt("protocol_version"), "version", 7, "generation", 2,
                    "issued_at", command.getString("issued_at"), "expires_at", command.getString("expires_at"),
                    "correlation_id", command.getString("correlation_id"), "site_request", args.opt("request_id"),
                    "site_operation", args.opt("operation_id"));
            expectedResult = result.toString().getBytes(StandardCharsets.UTF_8);
            signer = SiteAccessA5Fixture.create(OWNER, phone.device());
            var core = new CoreAccess(auth::get, CLOCK, uri -> new WireConnection(uri, this));
            backend = new CoreCommandBackend(core, core.current(), (ignored, wake) -> {
                realtimeWake.set(wake);
                return () -> realtimeWake.set(null);
            });
            gateway = new CommandGateway(phone, backend, signer.signer()::sign, CLOCK,
                    reason -> { if (reason == Refusal.CLAIM) rejected.countDown(); });
        }

        CommandGateway.Window openDrive() {
            var permit = new Permit(Mode.DRIVE, drive, CLIENT, GRANT, 2, NOW.plusSeconds(300));
            return gateway.open(gateway.beginAuthorization().complete(permit), new Recipient() {
                @Override public CompletableFuture<Outcome> run(Work work) {
                    uploaded.completeExceptionally(new AssertionError("The ordinary recipient received site access"));
                    return CompletableFuture.completedFuture(Outcome.refused("unsupported"));
                }
                @Override public void stopped() {}
            });
        }

        CompletableFuture<Void> deliver(SiteAccessWork received, Kind expectedKind) {
            try {
                work.set(received);
                var claim = received.claim();
                check(received.current().getAsBoolean(), "The claimed command was never current");
                check(claim.kind() == expectedKind && claim.id().equals(commandId) && claim.device().equals(phone.device()),
                        "The projected kind or device changed");
                check(claim.protocol() == command.getInt("protocol_version"), "The projected protocol version changed");
                var context = new SignedDeviceResult.Context(OWNER, phone.device(), commandId, claim.session());
                var signed = signer.signer().sign(context, expectedResult);
                check(backend.uploadSiteAccess(signed.resultUtf8(), signed.signatureDer()), "Core did not confirm the result");
                uploaded.complete(null);
                return CompletableFuture.completedFuture(null);
            } catch (Throwable failure) {
                uploaded.completeExceptionally(failure);
                return CompletableFuture.failedFuture(failure);
            }
        }

        @Override public void close() { gateway.close(); }

        private synchronized Response reply(WireConnection connection) throws IOException {
            var session = auth.get();
            check(session != null && ("Bearer " + session.token()).equals(connection.getRequestProperty("Authorization"))
                    && session.key().equals(connection.getRequestProperty("apikey")), "A call lost its first-party credentials");
            String path = connection.getURL().getPath();
            try {
                return switch (path) {
                    case "/rest/v1/life_policy" -> rows(json("enabled", true, "generation", 2));
                    case "/rest/v1/life_browser_sessions" -> rows(json("id", drive.toString(), "device_id", phone.device().toString(),
                            "device_key_id", phone.key().toString(), "client_id", CLIENT.toString(), "mode", "drive", "generation", 2,
                            "state", "active", "expires_at", NOW.plusSeconds(120).toString(), "ended_at", null));
                    case "/rest/v1/life_grants" -> rows(json("id", GRANT.toString(), "client_id", CLIENT.toString(),
                            "scope", "life.browser", "generation", 2, "issued_at", NOW.minusSeconds(90).toString(),
                            "expires_at", NOW.plusSeconds(120).toString(), "revoked_at", null));
                    case "/rest/v1/life_device_commands" -> {
                        String query = URI.create(connection.getURL().toString()).getQuery();
                        check(query.contains("user_id=eq." + OWNER) && query.contains("device_id=eq." + phone.device())
                                && query.contains("device_key_id=eq." + phone.key()) && query.contains("status=eq.queued")
                                && query.contains("site_request:args->>request_id") && query.contains("site_operation:args->>operation_id"),
                                "The command reader lost its filters or carrier projections");
                        listed.countDown();
                        listedAgain.countDown();
                        yield queued && claimed == null ? rows(stored) : new Response(200, "[]");
                    }
                    case "/rest/v1/rpc/life_site_access_sync" -> {
                        var body = connection.body();
                        check(body.getString("p_expected_owner").equals(OWNER.toString())
                                && body.getString("p_device").equals(phone.device().toString()), "Sync lost its owner or phone");
                        queued = true;
                        yield new Response(200, json("command_id", commandId.toString(), "version", 7).toString());
                    }
                    case "/rest/v1/rpc/life_phone_command" -> {
                        var body = connection.body();
                        check(body.length() == 3 && uuid(body, "p_device").equals(phone.device())
                                && uuid(body, "p_command").equals(commandId) && integer(body, "p_expected_version") == 7,
                                "Claim lost its exact phone, ID or version");
                        if (!queued || claimed != null) yield new Response(200, "null");
                        claimed = commandId;
                        yield new Response(200, new JSONObject(command.toString()).put("kind", projectedKind).toString());
                    }
                    case "/functions/v1/mcp/life/device-result" -> {
                        check(commandId.equals(claimed), "A result reached Core before its claim");
                        var body = connection.body();
                        var bytes = text(body, "result_json").getBytes(StandardCharsets.UTF_8);
                        check(java.util.Arrays.equals(expectedResult, bytes), "The upload changed the exact result bytes");
                        var context = new SignedDeviceResult.Context(OWNER, phone.device(), commandId,
                                command.has("session_id") ? drive : null);
                        var signed = new SignedDeviceResult(context, bytes, Base64.getDecoder().decode(text(body, "signature_der_base64")));
                        check(signed.verify(context, signer.deviceKey()), "The upload lost the A5 signature or its context");
                        yield new Response(resultStatus, "");
                    }
                    default -> throw new IOException("Unexpected fixture path " + path);
                };
            } catch (org.json.JSONException invalid) {
                throw new IOException(invalid);
            }
        }
    }

    private static CoreAccess.AppSession firstPartySession(UUID authSession) {
        var claims = json("sub", OWNER.toString(), "session_id", authSession.toString(),
                "iss", CoreAccess.ORIGIN.resolve("/auth/v1").toString(), "exp", NOW.plusSeconds(600).getEpochSecond(),
                "aud", "authenticated", "role", "authenticated", "is_anonymous", false);
        String token = "eyJhbGciOiJFUzI1NiJ9." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(claims.toString().getBytes(StandardCharsets.UTF_8)) + ".Zml4dHVyZQ";
        return new CoreAccess.AppSession(CoreAccess.ORIGIN.toString(), "fixture_publishable_key", token,
                OWNER.toString(), NOW.plusSeconds(600).toEpochMilli());
    }

    private static Response rows(JSONObject item) { return new Response(200, new JSONArray().put(item).toString()); }

    private static JSONObject json(Object... fields) {
        var json = new JSONObject();
        for (int i = 0; i < fields.length; i += 2) put(json, (String) fields[i], fields[i + 1]);
        return json;
    }

    private static void check(boolean condition, String problem) {
        if (!condition) throw new AssertionError(problem);
    }

    private record Response(int status, String body) {}

    private static final class WireConnection extends HttpsURLConnection {
        private final Fixture fixture;
        private final ByteArrayOutputStream sent = new ByteArrayOutputStream();
        private Response reply;

        WireConnection(URI uri, Fixture fixture) throws IOException {
            super(uri.toURL());
            this.fixture = fixture;
        }

        JSONObject body() throws org.json.JSONException { return new JSONObject(sent.toString(StandardCharsets.UTF_8)); }
        @Override public int getResponseCode() throws IOException { reply = fixture.reply(this); return reply.status(); }
        @Override public InputStream getInputStream() { return new ByteArrayInputStream(reply.body().getBytes(StandardCharsets.UTF_8)); }
        @Override public OutputStream getOutputStream() { return sent; }
        @Override public void disconnect() {}
        @Override public boolean usingProxy() { return false; }
        @Override public void connect() {}
        @Override public String getCipherSuite() { return "fixture"; }
        @Override public Certificate[] getLocalCertificates() { return null; }
        @Override public Certificate[] getServerCertificates() { return new Certificate[0]; }
    }
}
