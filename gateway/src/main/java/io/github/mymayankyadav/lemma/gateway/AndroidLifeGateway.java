package io.github.mymayankyadav.lemma.gateway;

import android.annotation.TargetApi;
import android.content.Context;
import android.os.Build;
import io.github.mymayankyadav.lemma.gateway.keys.DeviceKeyGateway;
import io.github.mymayankyadav.lemma.gateway.keys.LifeDeviceEnrollment;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import static io.github.mymayankyadav.lemma.gateway.CommandGateway.*;
import static io.github.mymayankyadav.lemma.gateway.WireValues.*;

/** Android lifecycle entry point for the first-party Life phone gateway. */
public final class AndroidLifeGateway {
    private static final String ENROLLMENT = "lemma.life.enrollment";
    private static volatile AndroidLifeGateway installed;
    private final Context app;
    private final CoreAccess core;
    private final Clock clock;
    private final Supplier<String> revision;
    private final NoticeSink notices;
    private final AtomicReference<Connection> active = new AtomicReference<>();

    public interface NoticeSink {
        void show(AccessRequest request);
        void openLemma();
        void clear();
    }

    public record AccessRequest(UUID id, UUID client, String label, Mode mode, String flow, UUID session,
            List<String> sources, String task, int minutes, Instant expires) {
        public AccessRequest { sources = Collections.unmodifiableList(new ArrayList<>(sources)); }
    }

    public record Connection(Phone phone, CommandGateway commands, CoreAccess.Credentials binding,
            LifeDeviceEnrollment.Enrolled keys, String defaultsRevision) {}

    public record RulesSnapshot(JSONObject policy, JSONArray groups) {}

    @FunctionalInterface
    interface RulesRead<T> {
        T read() throws IOException;
    }

    private AndroidLifeGateway(Context context, Supplier<CoreAccess.AppSession> sessions,
            Supplier<String> revision, NoticeSink notices) {
        app = context.getApplicationContext();
        clock = Clock.systemUTC();
        core = new CoreAccess(sessions, clock);
        this.revision = revision;
        this.notices = notices;
    }

    public static void install(Context context, Supplier<CoreAccess.AppSession> sessions,
            Supplier<String> revision, NoticeSink notices) {
        if (Build.VERSION.SDK_INT >= 30) {
            installed = new AndroidLifeGateway(context, sessions, revision, notices);
        }
    }

    public static AndroidLifeGateway instance() { return installed; }

    /** Enrolls on the caller's I/O thread after the owner opens a Life feature. */
    @TargetApi(30)
    public synchronized Connection connect() throws IOException, GeneralSecurityException {
        var binding = core.current();
        if (binding == null) throw new IOException("Sign in to Lemma on this phone");
        String defaults = revision.get();
        if (defaults == null || !defaults.matches("[a-f0-9]{64}")) throw new IOException("Rule defaults are unavailable");
        var prior = active.get();
        if (prior != null) {
            if (matches(prior, binding) && prior.defaultsRevision().equals(defaults)) return prior;
            if (active.compareAndSet(prior, null)) prior.commands().close();
        }
        var device = DeviceKeyGateway.create(app, CoreAccess.ORIGIN, binding.key(), true);
        var keys = LifeDeviceEnrollment.enroll(app, device, binding.owner(), binding.token(), defaults,
                fields -> core.object(binding, "/rest/v1/rpc/life_register_device_key", fields));
        if (core.current(binding.owner(), binding.sessionId()) == null) {
            throw new IOException("The app session changed during enrollment");
        }
        var phone = new Phone(binding.owner(), keys.device(), keys.deviceKey(), binding.sessionId());
        var backend = new CoreCommandBackend(core, binding);
        var commands = new CommandGateway(phone, backend, keys.signer()::sign, clock, refusal -> {});
        var connected = new Connection(phone, commands, binding, keys, defaults);
        // Only the enrollment handle is persisted. A push cannot restore permits or start a session.
        app.getSharedPreferences(ENROLLMENT, Context.MODE_PRIVATE).edit()
                .putString("owner", phone.owner().toString()).putString("device", phone.device().toString()).apply();
        active.set(connected);
        return connected;
    }

    /** Route from the existing Firebase messaging service. Returns true for any Life message kind. */
    public static boolean onMessage(Map<String, String> data) {
        if (data == null || !LifePush.isLife(data.get("kind"))) return false;
        AndroidLifeGateway runtime = installed;
        if (runtime != null) runtime.receive(data);
        return true;
    }

    private void receive(Map<String, String> data) {
        var binding = core.current();
        var connection = active.get();
        if (connection != null && !matches(connection, binding)) {
            if (active.compareAndSet(connection, null)) connection.commands().close();
            connection = null;
        }
        if (binding == null) return;
        var push = LifePush.parse(data, binding.owner());
        if (push == null) return;
        if (push.kind() == LifePush.Kind.STOP) {
            if (connection != null) {
                if (push.canStopLocally()) {
                    connection.commands().stopBefore(push.epoch());
                } else {
                    connection.commands().checkStop();
                }
            }
            notices.clear();
        } else if (push.kind() == LifePush.Kind.COMMAND_PENDING) {
            if (connection != null && connection.commands().hasWindows()) connection.commands().wake();
            else if (savedDevice(binding.owner()) != null) notices.openLemma();
        } else {
            UUID device = connection == null ? savedDevice(binding.owner()) : connection.phone().device();
            if (device == null) return;
            try {
                for (AccessRequest request : requests(binding, device)) {
                    if (push.request().equals(request.id())
                            && (request.mode() == Mode.LOOKUP) == (push.kind() == LifePush.Kind.ACCESS_REQUEST)
                            && core.current(binding.owner(), binding.sessionId()) != null) {
                        notices.show(request);
                        return;
                    }
                }
            } catch (IOException | RuntimeException unavailable) {
                // There is no authenticated request to present.
            }
        }
    }

    public boolean current(Connection connection) {
        return connection != null && connection == active.get() && matches(connection, core.current());
    }

    private static boolean matches(Connection connection, CoreAccess.Credentials binding) {
        return binding != null && connection.phone().owner().equals(binding.owner())
                && connection.phone().authSession().equals(binding.sessionId());
    }

    public List<AccessRequest> requests(Connection connection) throws IOException {
        if (!current(connection)) throw new IOException("The app session has changed");
        return requests(connection.binding(), connection.phone().device());
    }

    /** Read the owner-scoped policy and group membership using the installed phone's session. */
    public RulesSnapshot rules(Connection connection) throws IOException {
        if (!current(connection)) throw new IOException("The app session has changed");
        String owner = connection.phone().owner().toString();
        var fields = put(new JSONObject(), "p_expected_owner", owner);
        var snapshot = readRules(
                () -> core.object(connection.binding(), "/rest/v1/rpc/life_site_rules_snapshot", fields),
                () -> core.array(connection.binding(), "/rest/v1/life_site_groups?select=id,sites&user_id=eq." + owner));
        if (!current(connection)) throw new IOException("The app session has changed");
        return snapshot;
    }

    static RulesSnapshot readRules(RulesRead<JSONObject> policy, RulesRead<JSONArray> groups) throws IOException {
        var before = policy.read();
        if (before == null) throw new IOException("Browser rules are unavailable");
        var membership = groups.read();
        // Core advances the policy revision when group membership changes.
        var after = policy.read();
        if (after == null) throw new IOException("Browser rules are unavailable");
        try {
            var revision = text(before, "revision");
            if (!revision.matches("[a-f0-9]{64}") || !revision.equals(text(after, "revision"))
                    || !text(before, "defaultsRevision").equals(text(after, "defaultsRevision"))
                    || !Objects.equals(optionalUuid(before, "sessionId"), optionalUuid(after, "sessionId"))) {
                throw new IOException("Browser rules changed while reading group memberships");
            }
        } catch (JSONException | IllegalArgumentException malformed) {
            throw new IOException("Invalid browser policy revision", malformed);
        }
        return new RulesSnapshot(after, membership);
    }

    private List<AccessRequest> requests(CoreAccess.Credentials binding, UUID device) throws IOException {
        JSONObject body = put(new JSONObject(), "p_device", device.toString());
        String response = core.request(binding, "/rest/v1/rpc/life_phone_pending_access", body);
        var requests = new ArrayList<AccessRequest>();
        try {
            JSONArray rows = new JSONArray(response);
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.getJSONObject(i);
                AccessRequest request = access(row);
                if (request != null && clock.instant().isBefore(request.expires())) requests.add(request);
            }
            return requests;
        } catch (JSONException | RuntimeException invalid) {
            throw new IOException("Invalid access requests returned by Core", invalid);
        }
    }

    private static AccessRequest access(JSONObject row) throws JSONException {
        Mode mode = Mode.valueOf(text(row, "kind").toUpperCase(java.util.Locale.ROOT));
        int minutes = Math.toIntExact(integer(row, "minutes"));
        if (!(minutes == 15 || mode == Mode.LOOKUP && (minutes == 30 || minutes == 60))) return null;
        String label = text(row, "clientLabel");
        String flow = text(row, "flow");
        UUID session = optionalUuid(row, "attachSessionId");
        if (label.isEmpty() || label.length() > 120
                || !(mode == Mode.LOOKUP ? "lookup".equals(flow) && session == null
                    : "attach".equals(flow) && session != null || "chat_start".equals(flow) && session == null)) return null;
        var sources = new ArrayList<String>();
        var sourceRows = row.getJSONArray("sources");
        for (int i = 0; i < sourceRows.length(); i++) {
            String source = sourceRows.getString(i);
            if (!opaque(source)) return null;
            sources.add(source);
        }
        if (mode == Mode.LOOKUP && sources.isEmpty()) return null;
        return new AccessRequest(uuid(row, "id"), uuid(row, "clientId"), label, mode, flow, session,
                sources, row.optString("task", ""), minutes, time(row, "expiresAt"));
    }

    /** The owner can always stop local work, including if Core is unreachable. Run the RPC off-main. */
    public void stopLocal() {
        var connection = active.get();
        if (connection != null) connection.commands().stopLocal();
        notices.clear();
    }

    public void notifyCoreOfStop(Connection connection) throws IOException {
        notifyCoreOfStop(core, connection.binding(), active::get);
    }

    static void notifyCoreOfStop(CoreAccess core, CoreAccess.Credentials binding, Supplier<Connection> active)
            throws IOException {
        var receipt = core.object(binding, "/rest/v1/rpc/life_stop_all", new JSONObject());
        long generation = stoppedGeneration(receipt);
        var current = active.get();
        if (current != null && matches(current, binding)) current.commands().stopBefore(generation);
    }

    static long stoppedGeneration(JSONObject receipt) throws IOException {
        try {
            if (receipt != null) {
                long generation = integer(receipt, "generation");
                time(receipt, "stopped_at");
                if (generation >= 0) return generation;
            }
        } catch (JSONException | RuntimeException malformed) {
            throw new IOException("Invalid Stop receipt", malformed);
        }
        throw new IOException("Invalid Stop receipt");
    }

    private UUID savedDevice(UUID owner) {
        var prefs = app.getSharedPreferences(ENROLLMENT, Context.MODE_PRIVATE);
        if (!owner.toString().equals(prefs.getString("owner", ""))) return null;
        try {
            return UUID.fromString(prefs.getString("device", ""));
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }
}
