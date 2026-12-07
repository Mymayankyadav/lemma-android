package io.github.mymayankyadav.lemma.gateway;

import static io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.*;
import static io.github.mymayankyadav.lemma.gateway.CommandGateway.*;
import static io.github.mymayankyadav.lemma.gateway.WireValues.*;

import java.io.IOException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** The OS-F3 phone operations use the app's owner session and verify the returned scope. */
final class CorePhoneOperations {
    private static final String RPC = "/rest/v1/rpc/";
    private static final String SESSIONS = "/rest/v1/life_browser_sessions";
    private static final String SESSION_FIELDS = "id,user_id,device_id,device_key_id,generation,mode,client_id,"
            + "state,expires_at,ended_at,preset,allow_history";
    private static final Set<String> PRESETS = Set.of("research", "shopping", "errands", "custom");
    private static final String ATTACH_ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ";
    private final CoreAccess core;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    CorePhoneOperations(CoreAccess core, Clock clock) {
        this.core = core;
        this.clock = clock;
    }

    CommandGateway.AuthorizedPermit approveLookup(Connection connection, CommandGateway.Authorization authorization,
            AccessRequest request) throws IOException {
        requireAuthorization(connection, authorization);
        if (request.mode() != Mode.LOOKUP || !"lookup".equals(request.flow()) || !clock.instant().isBefore(request.expires())) {
            throw new IOException("This lookup request is no longer available.");
        }
        long epoch = enabledPolicy(connection);
        requireAuthorization(connection, authorization);
        decide(connection, request, null);
        var grant = grant(connection, request, epoch);
        return authorization.complete(new Permit(Mode.LOOKUP, null, request.client(), grant.id(), epoch, grant.ends()));
    }

    BrowserWindow startBrowser(Connection connection, CommandGateway.Authorization authorization, Mode mode,
            AccessRequest request, String task, String preset, boolean history) throws IOException {
        requireAuthorization(connection, authorization);
        if (mode == Mode.LOOKUP || task == null || task.trim().isEmpty() || task.codePointCount(0, task.length()) > 200
                || !PRESETS.contains(preset) || (request != null && (request.mode() != mode
                    || !"chat_start".equals(request.flow()) || !clock.instant().isBefore(request.expires())))) {
            throw new IOException("This browser session is no longer available.");
        }
        long epoch = enabledPolicy(connection);
        var phone = connection.phone();
        UUID session = UUID.randomUUID();
        Instant ends = clock.instant().plus(Duration.ofMinutes(15));
        JSONObject creation = fields("id", session, "user_id", phone.owner(), "device_id", phone.device(),
                "generation", epoch, "mode", mode.name().toLowerCase(Locale.ROOT), "task", task.trim(),
                "preset", preset, "allow_history", history, "expires_at", ends.toString());
        requireAuthorization(connection, authorization);
        var opened = core.writeRows(connection.binding(), SESSIONS + "?select=" + SESSION_FIELDS, "POST", creation);
        try {
            var row = one(opened);
            var state = browserSession(connection, row, session, mode, epoch);
            if (state.client() != null || !"waiting_for_chat".equals(state.state()) || state.ends().isAfter(ends)
                    || !preset.equals(text(row, "preset")) || history != bool(row, "allow_history")) {
                throw new IOException("Core returned an invalid browser session.");
            }
            requireAuthorization(connection, authorization);
            if (request == null) {
                var attachment = registerAttach(connection, session, state.ends(), history);
                return new BrowserWindow(authorization.complete(new Permit(mode, session, null, null, epoch, state.ends())),
                        attachment);
            }
            decide(connection, request, session);
            var grant = grant(connection, request, epoch);
            var active = readBrowserSession(connection, session, mode, epoch);
            if (!request.client().equals(active.client()) || !"active".equals(active.state())
                    || active.ends().isAfter(state.ends())) throw new IOException("Core did not bind this chat to the session.");
            var permit = new Permit(mode, session, request.client(), grant.id(), epoch, earlier(active.ends(), grant.ends()));
            return new BrowserWindow(authorization.complete(permit), null);
        } catch (JSONException | IOException | RuntimeException failed) {
            try {
                core.writeRows(connection.binding(), sessionPath(connection, session) + "&generation=eq." + epoch,
                        "PATCH", fields("state", "ended", "ended_at", clock.instant().toString(), "end_reason", "owner"));
            } catch (IOException | RuntimeException unavailable) {
                // The unused session remains closed on this phone and will expire in Core.
            }
            if (failed instanceof IOException io) throw io;
            throw new IOException("Could not verify the browser session.", failed);
        }
    }

    BrowserWindow resumeBrowser(Connection connection, CommandGateway.Authorization authorization, BrowserWindow paused)
            throws IOException {
        requireAuthorization(connection, authorization);
        if (!paused.approval().currentFor(connection.commands())) throw new IOException("This browser session has expired.");
        var permit = paused.approval().permit();
        long epoch = enabledPolicy(connection);
        if (epoch != permit.epoch()) throw new IOException("This browser session has expired.");
        requireAuthorization(connection, authorization);
        if (permit.client() == null && paused.attachment() != null) {
            // A phone-started window can still be waiting for attach or have completed its signed attach.
            var current = readBrowserSession(connection, permit.session(), permit.mode(), epoch);
            boolean awaitingAttach = current.client() == null && "waiting_for_chat".equals(current.state());
            if (awaitingAttach || "active".equals(current.state())) {
                if (current.ends().isBefore(permit.ends())) throw new IOException("Core did not resume this browser session.");
                return new BrowserWindow(authorization.complete(permit), paused.attachment());
            }
            requireAuthorization(connection, authorization);
        }
        var response = core.writeRows(connection.binding(), sessionPath(connection, permit.session())
                        + "&generation=eq." + epoch + "&state=in.(paused,handed_over)",
                "PATCH", fields("state", "active", "pause_reason", null));
        var active = browserSession(connection, one(response), permit.session(), permit.mode(), epoch);
        if (!"active".equals(active.state()) || active.ends().isBefore(permit.ends())
                || (permit.client() != null && !permit.client().equals(active.client()))) {
            throw new IOException("Core did not resume this browser session.");
        }
        return new BrowserWindow(authorization.complete(permit), paused.attachment());
    }

    UUID approveAttach(Connection connection, BrowserWindow window, AccessRequest request) throws IOException {
        var permit = window.approval().permit();
        if (!window.approval().currentFor(connection.commands()) || window.attachment() == null
                || !clock.instant().isBefore(window.attachment().expires()) || request.mode() != permit.mode()
                || !"attach".equals(request.flow()) || !permit.session().equals(request.session())
                || !clock.instant().isBefore(request.expires())) {
            throw new IOException("This attach request is no longer available.");
        }
        decide(connection, request, permit.session());
        var approved = grant(connection, request, permit.epoch());
        if (!window.approval().currentFor(connection.commands())) throw new IOException("This browser session has ended.");
        return approved.id();
    }

    void pauseBrowser(Connection connection, UUID session, boolean handedOver) throws IOException {
        // The phone has paused its command lease. Core still needs the unbound row to admit an attach request.
        core.writeRows(connection.binding(), sessionPath(connection, session)
                        + "&state=eq.active&client_id=not.is.null", "PATCH",
                fields("state", handedOver ? "handed_over" : "paused",
                        "pause_reason", handedOver ? "owner_touch" : "left_browser"));
    }

    private long enabledPolicy(Connection connection) throws IOException {
        var policy = new CoreCommandBackend(core, connection.binding()).policy(connection.phone());
        if (policy == null || !policy.enabled()) throw new IOException("Life access is paused.");
        return policy.epoch();
    }

    private static void requireAuthorization(Connection connection, CommandGateway.Authorization authorization)
            throws IOException {
        if (!authorization.currentFor(connection.commands())) throw new IOException("This approval is no longer current.");
    }

    private void decide(Connection connection, AccessRequest request, UUID session) throws IOException {
        var phone = connection.phone();
        if (!"true".equals(core.request(connection.binding(), RPC + "life_phone_decide_access",
                fields("p_owner", phone.owner(), "p_device", phone.device(), "p_request", request.id(),
                        "p_allow", true, "p_session", session)).trim())) {
            throw new IOException("Core did not approve this request.");
        }
    }

    private Grant grant(Connection connection, AccessRequest request, long epoch) throws IOException {
        var owner = connection.phone().owner();
        var rows = core.array(connection.binding(), "/rest/v1/life_grants?select=id,user_id,request_id,client_id,scope,"
                + "generation,issued_at,expires_at,revoked_at&user_id=eq." + owner + "&request_id=eq." + request.id()
                + "&revoked_at=is.null&limit=2");
        var row = one(rows);
        try {
            var now = clock.instant();
            var issued = time(row, "issued_at");
            var ends = time(row, "expires_at");
            if (owner.equals(uuid(row, "user_id")) && request.id().equals(uuid(row, "request_id"))
                    && request.client().equals(uuid(row, "client_id")) && request.mode().scope.equals(text(row, "scope"))
                    && integer(row, "generation") == epoch && row.has("revoked_at") && row.isNull("revoked_at")
                    && !issued.isAfter(now) && ends.isAfter(now) && ends.isAfter(issued)
                    && !ends.isAfter(issued.plus(Duration.ofMinutes(request.minutes())))) {
                return new Grant(uuid(row, "id"), request.client(), request.mode().scope, epoch, issued, ends, false);
            }
        } catch (JSONException | RuntimeException malformed) {
            throw new IOException("Core returned an invalid approval.", malformed);
        }
        throw new IOException("Core returned an invalid approval.");
    }

    private BrowserAttachment registerAttach(Connection connection, UUID session, Instant ends, boolean history)
            throws IOException {
        var code = new StringBuilder(7);
        for (int index = 0; index < 6; index++) {
            if (index == 3) code.append('-');
            code.append(ATTACH_ALPHABET.charAt(random.nextInt(ATTACH_ALPHABET.length())));
        }
        String reference = UUID.randomUUID().toString();
        var expires = earlier(ends, clock.instant().plus(Duration.ofMinutes(5)));
        var phone = connection.phone();
        if (!"true".equals(core.request(connection.binding(), RPC + "life_register_browser_attach",
                fields("p_owner", phone.owner(), "p_device", phone.device(), "p_session", session,
                        "p_code", code.toString(), "p_ref", reference, "p_history", history)).trim())) {
            throw new IOException("Core did not register the attach code.");
        }
        return new BrowserAttachment(code.toString(), reference, expires);
    }

    private Session readBrowserSession(Connection connection, UUID session, Mode mode, long epoch) throws IOException {
        return browserSession(connection, one(core.array(connection.binding(), sessionPath(connection, session))),
                session, mode, epoch);
    }

    private Session browserSession(Connection connection, JSONObject row, UUID session, Mode mode, long epoch)
            throws IOException {
        var phone = connection.phone();
        try {
            var ends = time(row, "expires_at");
            if (session.equals(uuid(row, "id")) && phone.owner().equals(uuid(row, "user_id"))
                    && phone.device().equals(uuid(row, "device_id")) && phone.key().equals(uuid(row, "device_key_id"))
                    && mode.name().equalsIgnoreCase(text(row, "mode")) && integer(row, "generation") == epoch
                    && row.has("ended_at") && row.isNull("ended_at") && clock.instant().isBefore(ends)) {
                return new Session(session, phone.device(), phone.key(), optionalUuid(row, "client_id"), mode, epoch,
                        text(row, "state"), ends);
            }
        } catch (JSONException | RuntimeException malformed) {
            throw new IOException("Core returned an invalid browser session.", malformed);
        }
        throw new IOException("Core returned an invalid browser session.");
    }

    private static String sessionPath(Connection connection, UUID session) {
        var phone = connection.phone();
        return SESSIONS + "?select=" + SESSION_FIELDS + "&user_id=eq." + phone.owner() + "&id=eq."
                + Objects.requireNonNull(session) + "&device_id=eq." + phone.device() + "&device_key_id=eq."
                + phone.key() + "&ended_at=is.null";
    }

    private static JSONObject one(JSONArray rows) throws IOException {
        var row = rows.length() == 1 ? rows.optJSONObject(0) : null;
        if (row == null) throw new IOException("Core did not return a unique receipt.");
        return row;
    }

    private static Instant earlier(Instant first, Instant second) { return first.isBefore(second) ? first : second; }

    private static JSONObject fields(Object... entries) {
        var values = new JSONObject();
        for (int index = 0; index < entries.length; index += 2) {
            Object value = entries[index + 1];
            put(values, (String) entries[index], value instanceof UUID ? value.toString() : value);
        }
        return values;
    }
}
