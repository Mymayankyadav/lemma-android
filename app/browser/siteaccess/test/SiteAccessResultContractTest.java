package io.github.mymayankyadav.lemma.browser.session;

import io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessCoordinator.Duration;
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessCoordinator.Level;
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessCoordinator.Refusal;
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessCoordinator.SiteEntry;
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessCoordinator.SiteSource;
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessCoordinator.SiteStatus;
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteGrant;
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteGrantStore;
import io.github.mymayankyadav.lemma.browser.siteaccess.SignedSiteGrant;
import io.github.mymayankyadav.lemma.gateway.keys.SignedDeviceResult;
import io.github.mymayankyadav.lemma.gateway.keys.SiteAccessA5Fixture;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

/** Checks the production serializer and A5 signer together against the pinned OS-L38 fixtures. */
public final class SiteAccessResultContractTest {
    private static final UUID OWNER = UUID.fromString("63000000-0000-4000-8000-000000000001");
    private static final UUID OTHER_SESSION = UUID.fromString("63000000-0000-4000-8000-000000000007");

    public static void main(String[] args) throws Exception {
        var fixtures = Path.of(args[0]);
        list(fixtures.resolve("site-access-list.fixtures.json"));
        revoke(fixtures.resolve("site-access-revoke.fixtures.json"));
        request(fixtures.resolve("site-access-request.fixtures.json"));
        System.out.println("A20 envelopes match the pinned OS-L38 list, revoke and request fixtures and verify with A5");
    }

    private static void list(Path fixtures) throws Exception {
        var examples = new JSONObject(Files.readString(fixtures));
        var command = examples.getJSONArray("validCommands").getJSONObject(0);
        var context = context(command);
        var results = examples.getJSONArray("validDeviceResults");
        var signing = SiteAccessA5Fixture.create(OWNER, context.deviceId());

        var empty = results.getJSONObject(1);
        var revision = empty.getJSONObject("payload").getString("defaults_revision");
        var bytes = SiteAccessResultEnvelope.list(context.commandId(), completed(empty), revision, List.of(),
                new SiteGrantStore.Snapshot(List.of(), Set.of()), "unused-approval-key");
        verify(signing, context, empty, bytes);

        var expected = results.getJSONObject(0);
        var payload = expected.getJSONObject("payload");
        var installed = payload.getJSONArray("installed").getJSONObject(0);
        var site = new SiteEntry(installed.getString("origin"), SiteSource.INSTALLED, Level.READ_ONLY, Duration.INSTALLED,
                Instant.parse(installed.getString("since")), null, SiteStatus.ACTIVE);
        var projection = payload.getJSONArray("grants").getJSONObject(0);
        var fixtureProof = projection.getJSONObject("proof");
        var proof = proof(fixtureProof);
        var approval = fixtureProof.getString("approval_key_id");
        var snapshot = new SiteGrantStore.Snapshot(List.of(proof), Set.of());
        expectInvalid(() -> SiteAccessResultEnvelope.list(context.commandId(), completed(expected), revision,
                List.of(site), snapshot, approval));

        // The schema fixture uses independent examples for the public projection and signed engine proof.
        // A real inventory projects origin, grant ID and revision from that exact proof.
        projection.put("grant_id", proof.statement().grantId()).put("origin", proof.statement().origin());
        payload.put("defaults_revision", proof.statement().defaultsRevision());
        bytes = SiteAccessResultEnvelope.list(context.commandId(), completed(expected), proof.statement().defaultsRevision(),
                List.of(site), snapshot, approval);
        verify(signing, context, expected, bytes);

        var revoked = new SiteGrantStore.Snapshot(List.of(proof), Set.of(proof.statement().grantId()));
        expectInvalid(() -> SiteAccessResultEnvelope.list(context.commandId(), completed(expected),
                proof.statement().defaultsRevision(), List.of(site), revoked, approval));
    }

    private static void revoke(Path fixtures) throws Exception {
        var examples = new JSONObject(Files.readString(fixtures));
        var commands = examples.getJSONArray("validCommands");
        var expected = examples.getJSONArray("validDeviceResults").getJSONObject(0);
        for (int index = 0; index < commands.length(); index++) {
            var command = commands.getJSONObject(index);
            var context = context(command);
            var operation = UUID.fromString(command.getJSONObject("args").getString("operation_id"));
            var bytes = SiteAccessResultEnvelope.revoke(context.commandId(), completed(expected), operation);
            verify(SiteAccessA5Fixture.create(OWNER, context.deviceId()), context, expected, bytes);
        }
    }

    private static void request(Path fixtures) throws Exception {
        var examples = new JSONObject(Files.readString(fixtures));
        var command = examples.getJSONArray("validCommands").getJSONObject(0);
        var context = context(command);
        var request = UUID.fromString(command.getJSONObject("args").getString("request_id"));
        var signing = SiteAccessA5Fixture.create(OWNER, context.deviceId());
        var results = examples.getJSONArray("validDeviceResults");
        var noSession = new SignedDeviceResult.Context(OWNER, context.deviceId(), context.commandId(), null);
        var refusals = EnumSet.noneOf(Refusal.class);
        int granted = 0;
        for (int index = 0; index < results.length(); index++) {
            var expected = results.getJSONObject(index);
            var result = expected.getJSONObject("result");
            byte[] bytes;
            if ("granted".equals(result.getString("status"))) {
                var fixtureProof = result.getJSONObject("proof");
                var proof = proof(fixtureProof);
                result.put("grant_id", proof.statement().grantId());
                bytes = SiteAccessResultEnvelope.granted(context.commandId(), completed(expected), request, proof,
                        fixtureProof.getString("approval_key_id"));
                granted++;
            } else {
                check("refused".equals(result.getString("status")), "Unknown request result");
                String wire = result.getString("reason");
                var reason = Arrays.stream(Refusal.values()).filter(value -> value.wireName.equals(wire))
                        .findFirst().orElseThrow();
                bytes = SiteAccessResultEnvelope.refused(context.commandId(), completed(expected), request, reason);
                refusals.add(reason);
            }
            verify(signing, context, expected, bytes);
            expectInvalid(() -> signing.signer().sign(noSession, bytes));
        }
        check(granted != 0 && refusals.equals(EnumSet.allOf(Refusal.class)), "Missing OS-L38 request outcomes");
    }

    private static SignedSiteGrant proof(JSONObject proof) throws Exception {
        var fields = proof.getString("statement").split("\n", -1);
        var statement = new SiteGrant(fields[1], fields[2], fields[3], fields[4], fields[5], fields[6],
                fields[7].isEmpty() ? null : fields[7], Long.parseLong(fields[8]), Long.parseLong(fields[9]), fields[10]);
        return new SignedSiteGrant(statement, proof.getString("signature_base64"), proof.getString("passkey_signature_base64"));
    }

    private static SignedDeviceResult.Context context(JSONObject command) throws Exception {
        var session = command.optString("session_id", "");
        return new SignedDeviceResult.Context(OWNER, UUID.fromString(command.getString("device_id")),
                UUID.fromString(command.getString("command_id")), session.isEmpty() ? null : UUID.fromString(session));
    }

    private static Instant completed(JSONObject result) throws Exception {
        // Core timestamps are whole seconds even when the phone clock has finer resolution.
        return Instant.parse(result.getString("completed_at")).plusNanos(123_000_000);
    }

    private static void verify(SiteAccessA5Fixture fixture, SignedDeviceResult.Context context, JSONObject expected,
            byte[] bytes) throws Exception {
        var signed = fixture.signer().sign(context, bytes);
        check(signed.verify(context, fixture.deviceKey()), "The signed result must verify for its exact claim");
        check(Arrays.equals(bytes, signed.resultUtf8()), "A5 changed the exact result bytes");
        var actual = new JSONObject(new String(signed.resultUtf8(), StandardCharsets.UTF_8));
        check(tree(expected).equals(tree(actual)), "Result differs from OS-L38 fixture: " + actual);

        var rebound = new SignedDeviceResult.Context(OWNER, context.deviceId(), context.commandId(), OTHER_SESSION);
        var proof = signed.signatureDer();
        check(!new SignedDeviceResult(rebound, bytes, proof).verify(rebound, fixture.deviceKey()),
                "A5 replayed a result under another session");
        var changed = Arrays.copyOf(bytes, bytes.length + 1);
        changed[bytes.length] = ' ';
        check(!new SignedDeviceResult(context, changed, proof).verify(context, fixture.deviceKey()),
                "A5 accepted a signature over different result bytes");
    }

    private static Object tree(Object value) throws Exception {
        if (value instanceof JSONObject object) {
            var entries = new TreeMap<String, Object>();
            var keys = object.keys();
            while (keys.hasNext()) {
                var key = keys.next();
                entries.put(key, tree(object.get(key)));
            }
            return entries;
        }
        if (value instanceof JSONArray array) {
            var entries = new ArrayList<>();
            for (int index = 0; index < array.length(); index++) entries.add(tree(array.get(index)));
            return entries;
        }
        return value;
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    @FunctionalInterface
    private interface Attempt { void run() throws Exception; }

    private static void expectInvalid(Attempt attempt) throws Exception {
        try {
            attempt.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("Invalid device result was accepted");
    }
}
