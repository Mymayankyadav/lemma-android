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
        var revision = new int[1];
        AndroidLifeGateway.DriveApprovalEnrollment<Integer> enrollment = (token, replace) -> {
            check(appSession.get().token().equals(token) && !captured.equals(token), "A18 received an expired token");
            check(replace == (revision[0] == 1), "The gateway called the wrong enrollment operation");
            return ++revision[0];
        };
        check(AndroidLifeGateway.enrollDriveApproval(core, active::get, connection, false, () -> true, enrollment) == 1,
                "Initial enrollment failed after token refresh");

        now.updateAndGet(time -> time.plusSeconds(2));
        appSession.set(session(owner, session, now.get().plusSeconds(600)));
        check(!appSession.get().token().equals(refreshed.token()), "The replacement fixture did not refresh again");
        check(AndroidLifeGateway.enrollDriveApproval(core, active::get, connection, true, () -> true, enrollment) == 2,
                "Key replacement failed after token refresh");

        AndroidLifeGateway.DriveApprovalEnrollment<Integer> forbidden = (token, replace) -> {
            throw new AssertionError("A stale owner, session or phone reached A18");
        };
        var current = appSession.get();
        appSession.set(session(owner, UUID.randomUUID(), now.get().plusSeconds(600)));
        refused(() -> AndroidLifeGateway.enrollDriveApproval(core, active::get, connection, true, () -> true, forbidden));
        appSession.set(session(UUID.randomUUID(), session, now.get().plusSeconds(600)));
        refused(() -> AndroidLifeGateway.enrollDriveApproval(core, active::get, connection, false, () -> true, forbidden));
        appSession.set(current);
        refused(() -> AndroidLifeGateway.enrollDriveApproval(core, active::get, connection, true, () -> false, forbidden));

        var differentPhone = new Connection(new Phone(owner, UUID.randomUUID(), deviceKey, session), null,
                connection.binding(), keys, connection.defaultsRevision());
        active.set(differentPhone);
        refused(() -> AndroidLifeGateway.enrollDriveApproval(core, active::get, connection, false, () -> true, forbidden));
        refused(() -> AndroidLifeGateway.enrollDriveApproval(core, active::get, differentPhone, true, () -> true, forbidden));
        active.set(connection);
        refused(() -> AndroidLifeGateway.enrollDriveApproval(core, active::get, connection, true, () -> true, (token, replace) -> {
            appSession.set(null);
            return 3;
        }));
        System.out.println("A19_DRIVE_APPROVAL_REFRESH_PASS");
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
