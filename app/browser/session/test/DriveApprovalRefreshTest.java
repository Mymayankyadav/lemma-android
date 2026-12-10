package io.github.mymayankyadav.lemma.gateway;

import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.Connection;
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Phone;
import io.github.mymayankyadav.lemma.gateway.keys.LifeDeviceEnrollment;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONException;
import org.json.JSONObject;

/** Exercises the Drive gateway operation with an advancing app session and a local A18 enrollment service. */
public final class DriveApprovalRefreshTest {
    public static void main(String[] args) throws Exception {
        var owner = UUID.randomUUID();
        var device = UUID.randomUUID();
        var deviceKey = UUID.randomUUID();
        var session = UUID.randomUUID();
        var now = new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
        Clock clock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
            @Override public Instant instant() { return now.get(); }
        };
        var appSession = new AtomicReference<>(session(owner, session, now.get().plusSeconds(1)));
        var core = new CoreAccess(appSession::get, clock);
        var keys = new LifeDeviceEnrollment.Enrolled(device, deviceKey, "fixture-device", "fixture-rules", new byte[0], null);
        var connection = new Connection(new Phone(owner, device, deviceKey, session), null, core.current(), keys, "fixture");
        var active = new AtomicReference<>(connection);
        String captured = connection.binding().token();

        now.updateAndGet(time -> time.plusSeconds(2));
        var refreshed = session(owner, session, now.get().plusSeconds(1));
        appSession.set(refreshed);
        var registrations = new ApprovalRegistrations<Integer>(value -> value);
        var generator = java.security.KeyPairGenerator.getInstance("EC");
        generator.initialize(new java.security.spec.ECGenParameterSpec("secp256r1"));
        var keysByRevision = java.util.Map.of(1, generator.generateKeyPair(), 2, generator.generateKeyPair());
        var attachedVerifier = new AtomicReference<java.security.PublicKey>();
        var observer = registrations.observe(key -> attachedVerifier.set(keysByRevision.get(key).getPublic()));
        var siteSigner = registrations.<byte[], byte[]>bindSigner((key, statement) -> {
            try {
                var signer = java.security.Signature.getInstance("SHA256withECDSA");
                signer.initSign(keysByRevision.get(key).getPrivate());
                signer.update(statement);
                return signer.sign();
            } catch (GeneralSecurityException unavailable) { throw new AssertionError(unavailable); }
        });
        byte[] grant = "fixture-site-grant".getBytes(StandardCharsets.UTF_8);
        var revision = new int[1];
        AndroidLifeGateway.DriveApprovalEnrollment<Integer> enrollment = (token, replace) -> {
            check(appSession.get().token().equals(token) && !captured.equals(token), "A18 received an expired token");
            check(replace == (revision[0] == 1), "The gateway called the wrong enrollment operation");
            return ++revision[0];
        };
        check(AndroidLifeGateway.enrollDriveApproval(core, active::get, connection, false, () -> true, enrollment, registrations) == 1,
                "Initial enrollment failed after token refresh");

        var oldSignature = siteSigner.apply(grant);
        check(verifies(attachedVerifier.get(), grant, oldSignature), "Initial Site access approval failed");

        now.updateAndGet(time -> time.plusSeconds(2));
        appSession.set(session(owner, session, now.get().plusSeconds(600)));
        check(!appSession.get().token().equals(refreshed.token()), "The replacement fixture did not refresh again");
        check(AndroidLifeGateway.enrollDriveApproval(core, active::get, connection, true, () -> true, enrollment, registrations) == 2,
                "Key replacement failed after token refresh");

        check(!verifies(attachedVerifier.get(), grant, oldSignature), "Retained Site access accepted the retired key");
        check(verifies(attachedVerifier.get(), grant, siteSigner.apply(grant)), "Retained Site access signer did not rotate");
        observer.close();

        AndroidLifeGateway.DriveApprovalEnrollment<Integer> forbidden = (token, replace) -> {
            throw new AssertionError("A stale owner, session or phone reached A18");
        };
        var current = appSession.get();
        appSession.set(session(owner, UUID.randomUUID(), now.get().plusSeconds(600)));
        refused(() -> AndroidLifeGateway.enrollDriveApproval(core, active::get, connection, true, () -> true, forbidden, registrations));
        appSession.set(session(UUID.randomUUID(), session, now.get().plusSeconds(600)));
        refused(() -> AndroidLifeGateway.enrollDriveApproval(core, active::get, connection, false, () -> true, forbidden, registrations));
        appSession.set(current);
        refused(() -> AndroidLifeGateway.enrollDriveApproval(core, active::get, connection, true, () -> false, forbidden, registrations));

        var differentPhone = new Connection(new Phone(owner, UUID.randomUUID(), deviceKey, session), null,
                connection.binding(), keys, connection.defaultsRevision());
        active.set(differentPhone);
        refused(() -> AndroidLifeGateway.enrollDriveApproval(core, active::get, connection, false, () -> true, forbidden, registrations));
        refused(() -> AndroidLifeGateway.enrollDriveApproval(core, active::get, differentPhone, true, () -> true, forbidden, registrations));
        active.set(connection);
        refused(() -> AndroidLifeGateway.enrollDriveApproval(core, active::get, connection, true, () -> true, (token, replace) -> {
            appSession.set(null);
            return 3;
        }, registrations));
        System.out.println("A19_DRIVE_APPROVAL_REFRESH_PASS");
    }

    private static boolean verifies(java.security.PublicKey key, byte[] grant, byte[] signature) throws GeneralSecurityException {
        var verifier = java.security.Signature.getInstance("SHA256withECDSA");
        verifier.initVerify(key);
        verifier.update(grant);
        return verifier.verify(signature);
    }

    private static CoreAccess.AppSession session(UUID owner, UUID session, Instant expires) throws JSONException {
        var claims = new JSONObject().put("iss", CoreAccess.ORIGIN + "/auth/v1")
                .put("sub", owner.toString()).put("session_id", session.toString()).put("exp", expires.getEpochSecond())
                .put("role", "authenticated").put("aud", "authenticated").put("is_anonymous", false);
        var encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toString().getBytes(StandardCharsets.UTF_8));
        return new CoreAccess.AppSession(CoreAccess.ORIGIN.toString(), "fixture-key", "fixture." + encoded + ".signature",
                owner.toString(), expires.toEpochMilli());
    }

    @FunctionalInterface
    private interface Operation { void run() throws IOException, GeneralSecurityException; }

    private static void refused(Operation operation) throws Exception {
        try {
            operation.run();
        } catch (IOException | GeneralSecurityException expected) {
            return;
        }
        throw new AssertionError("Stale approval authority was accepted");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
