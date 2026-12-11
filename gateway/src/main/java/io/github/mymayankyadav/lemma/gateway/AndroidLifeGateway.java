package io.github.mymayankyadav.lemma.gateway;

import android.annotation.TargetApi;
import android.content.Context;
import android.os.Build;
import android.os.SystemClock;
import io.github.mymayankyadav.lemma.gateway.keys.ApprovalKeyGateway;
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
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import static io.github.mymayankyadav.lemma.gateway.CommandGateway.*;
import static io.github.mymayankyadav.lemma.gateway.WireValues.*;

/** Android lifecycle entry point for the first-party Life phone gateway. */
public final class AndroidLifeGateway {
    private static final String ENROLLMENT = "lemma.life.enrollment";
    private static volatile AndroidLifeGateway installed;
    private static volatile SiteAccessInitializer siteAccessInitializer;
    private final Context app;
    private final CoreAccess core;
    private final CorePhoneOperations phoneOperations;
    private final Clock clock;
    private final Supplier<String> revision;
    private final NoticeSink notices;
    private final Runnable onEnrollment;
    private final boolean notificationsConfigured;
    private final AtomicReference<Connection> active = new AtomicReference<>();
    private final LongSupplier sessionVersion;
    private static final SiteAccessLease NO_LEASE = () -> null;
    private record BoundLease(Connection connection, SiteAccessLeaseClient client) {}
    private volatile BoundLease boundLease;
    private final OwnerIntentFence ownerIntents = new OwnerIntentFence();
    private final AtomicBoolean restoringSiteAccess = new AtomicBoolean();
    private AutoCloseable siteAccessAttachment;

    public interface NoticeSink {
        void show(AccessRequest request);
        void openLemma();
        void clear();
    }

    @FunctionalInterface
    public interface SiteAccessInitializer {
        AutoCloseable attach(Context app, AndroidLifeGateway gateway, Connection connection)
                throws IOException, GeneralSecurityException;
    }

    public record AccessRequest(UUID id, UUID client, String label, Mode mode, String flow, UUID session,
            List<String> sources, String task, int minutes, Instant expires) {
        public AccessRequest { sources = Collections.unmodifiableList(new ArrayList<>(sources)); }
    }

    public record Connection(Phone phone, CommandGateway commands, CoreAccess.Credentials binding,
            LifeDeviceEnrollment.Enrolled keys, String defaultsRevision, ApprovalRegistrations<ApprovalKeyGateway.Registration> approvals) {
        public Connection(Phone phone, CommandGateway commands, CoreAccess.Credentials binding,
                LifeDeviceEnrollment.Enrolled keys, String defaultsRevision) {
            this(phone, commands, binding, keys, defaultsRevision, new ApprovalRegistrations<>(ApprovalKeyGateway.Registration::approvalRegistrationId));
        }
    }

    public record BrowserAttachment(String code, String reference, Instant expires) {}
    public record BrowserWindow(CommandGateway.AuthorizedPermit approval, BrowserAttachment attachment) {}

    public static final class UpdateRequired extends IOException {
        public UpdateRequired(Throwable cause) { super("This feature needs a Lemma update.", cause); }
    }

    public record RulesSnapshot(JSONObject policy, JSONArray groups) {}

    @FunctionalInterface
    interface RulesRead<T> {
        T read() throws IOException;
    }

    private AndroidLifeGateway(Context context, Supplier<CoreAccess.AppSession> sessions,
            Supplier<String> revision, NoticeSink notices, boolean notificationsConfigured, Runnable onEnrollment,
            LongSupplier sessionVersion) {
        this.sessionVersion = sessionVersion;
        app = context.getApplicationContext();
        clock = Clock.systemUTC();
        core = new CoreAccess(sessions, clock);
        phoneOperations = new CorePhoneOperations(core, clock);
        this.revision = revision;
        this.notices = notices;
        this.notificationsConfigured = notificationsConfigured;
        this.onEnrollment = onEnrollment;
    }

    public static void install(Context context, Supplier<CoreAccess.AppSession> sessions,
            Supplier<String> revision, NoticeSink notices, boolean notificationsConfigured, Runnable onEnrollment) {
        install(context, sessions, revision, notices, notificationsConfigured, onEnrollment, null);
    }

    /** sessionVersion is an in-memory generation; an odd value fences a session write in progress. */
    public static void install(Context context, Supplier<CoreAccess.AppSession> sessions,
            Supplier<String> revision, NoticeSink notices, boolean notificationsConfigured, Runnable onEnrollment,
            LongSupplier sessionVersion) {
        if (Build.VERSION.SDK_INT >= 30) {
            installed = new AndroidLifeGateway(context, sessions, revision, notices, notificationsConfigured, onEnrollment,
                    sessionVersion);
            installed.restoreSiteAccess();
        }
    }

    public static AndroidLifeGateway instance() { return installed; }

    /** Installed by the opt-in Canary component before the application starts. */
    public static void installSiteAccessInitializer(SiteAccessInitializer initializer) {
        siteAccessInitializer = Objects.requireNonNull(initializer);
    }

    public boolean siteAccessEnabled() { return siteAccessInitializer != null; }

    public boolean notificationsConfigured() { return notificationsConfigured; }

    /** Capture synchronously at the owner tap, before queueing or first-use enrollment. */
    public BooleanSupplier beginOwnerIntent() throws IOException {
        var ticket = ownerIntents.captureTicket();
        var binding = core.current();
        if (binding == null) throw new IOException("Sign in to Lemma on this phone");
        return ticket.forSession(() -> core.current(binding.owner(), binding.sessionId()) != null);
    }

    /** Enrolls on the caller's I/O thread after the owner opens a Life feature. */
    @TargetApi(30)
    public synchronized Connection connect() throws IOException, GeneralSecurityException {
        var binding = core.current();
        if (binding == null) throw new IOException("Sign in to Lemma on this phone");
        return connect(binding);
    }

    /** Bind the Settings call to its captured first-party account and app session. */
    @TargetApi(30)
    public synchronized Connection connectForSiteAccess(UUID owner, UUID authSession) throws IOException, GeneralSecurityException {
        var binding = core.current(owner, authSession);
        if (!siteAccessEnabled() || binding == null) throw new IOException("Site access is unavailable");
        var connection = connect(binding);
        requireCurrent(connection);
        if (siteAccessAttachment == null) throw new IOException("Site access is unavailable");
        return connection;
    }

    @TargetApi(30)
    private Connection connect(CoreAccess.Credentials binding) throws IOException, GeneralSecurityException {
        String defaults = revision.get();
        if (defaults == null || !defaults.matches("[a-f0-9]{64}")) throw new IOException("Rule defaults are unavailable");
        var prior = active.get();
        if (prior != null) {
            if (matches(prior, binding) && prior.defaultsRevision().equals(defaults)) {
                attachSiteAccess(prior);
                return prior;
            }
            disconnect(prior);
        }
        var device = DeviceKeyGateway.create(app, CoreAccess.ORIGIN, binding.key(), true);
        var keys = LifeDeviceEnrollment.enroll(app, device, binding.owner(), binding.token(), defaults,
                fields -> available(() -> core.object(binding, "/rest/v1/rpc/life_register_device_key", fields)));
        if (core.current(binding.owner(), binding.sessionId()) == null) {
            throw new IOException("The app session changed during enrollment");
        }
        var phone = new Phone(binding.owner(), keys.device(), keys.deviceKey(), binding.sessionId());
        var lease = siteAccessEnabled() && sessionVersion != null ? newLease(binding, keys, defaults) : null;
        var backend = new CoreCommandBackend(core, binding, lease);
        var commands = new CommandGateway(phone, backend, keys.signer()::sign, clock, refusal -> {},
                ownerIntents::revoke, (id, key, frame, signature) -> {
                    var connection = active.get();
                    var approval = connection == null ? null : connection.approvals().current();
                    return approval != null && approval.accountId().equals(phone.owner()) && approval.deviceId().equals(phone.device())
                            && approval.approvalRegistrationId().equals(id) && approval.keyId().equals(key)
                            && approval.verifies(frame, signature);
                });
        var connected = new Connection(phone, commands, binding, keys, defaults);
        // Only the enrollment handle is persisted. A push cannot restore permits or start a session.
        app.getSharedPreferences(ENROLLMENT, Context.MODE_PRIVATE).edit()
                .putString("owner", phone.owner().toString()).putString("device", phone.device().toString())
                .putString("appDeviceKey", keys.appDeviceKey()).apply();
        active.set(connected);
        if (lease != null) boundLease = new BoundLease(connected, lease);
        attachSiteAccess(connected);
        onEnrollment.run();
        return connected;
    }

    private SiteAccessLeaseClient newLease(CoreAccess.Credentials binding, LifeDeviceEnrollment.Enrolled keys,
            String defaults) {
        var worker = new ScheduledThreadPoolExecutor(1, task -> {
            var thread = new Thread(task, "lemma-site-access-lease");
            thread.setDaemon(true);
            return thread;
        });
        worker.setRemoveOnCancelPolicy(true);
        return new SiteAccessLeaseClient(start -> SiteAccessLeaseReply.fetch(core, binding, keys.device(), defaults, start),
                SystemClock::elapsedRealtime, clock::millis, sessionVersion, () -> {
                    var connection = active.get();
                    // Enrolled includes the pinned rules key, device key and phone. Its object is
                    // replaced on every new enrollment, even when the owner stays the same.
                    return installed == this && connection != null && connection.keys() == keys
                            ? connection.approvals().enrollmentVersion() : null;
                }, worker);
    }

    /** Resolve the live connection each time. A Personal run should capture the scoped overload. */
    public SiteAccessLease siteAccessLease() {
        return () -> siteAccessLease(active.get()).current();
    }

    public SiteAccessLease siteAccessLease(Connection connection) {
        var lease = boundLease;
        return lease != null && lease.connection() == connection ? lease.client() : NO_LEASE;
    }

    /** A memory-only fence captured when a Personal provenance run starts. */
    public BooleanSupplier provenanceStopFence() {
        var stop = ownerIntents.capture();
        if (sessionVersion == null) return () -> false;
        long version = sessionVersion.getAsLong();
        return () -> (version & 1) == 0 && version == sessionVersion.getAsLong() && stop.getAsBoolean();
    }

    private void attachSiteAccess(Connection connection) {
        SiteAccessInitializer initializer = siteAccessInitializer;
        if (initializer == null || siteAccessAttachment != null) return;
        try {
            siteAccessAttachment = initializer.attach(app, this, connection);
        } catch (IOException | GeneralSecurityException | RuntimeException unavailable) {
            // Other enrolled Life features can run independently. Settings can retry the attachment.
        }
    }

    @TargetApi(30)
    private void restoreSiteAccess() {
        if (!siteAccessEnabled() || !restoringSiteAccess.compareAndSet(false, true)) return;
        Thread worker = new Thread(() -> {
            try {
                var binding = core.current();
                if (binding != null && savedDevice(binding.owner()) != null) {
                    connectForSiteAccess(binding.owner(), binding.sessionId());
                }
            } catch (IOException | GeneralSecurityException | RuntimeException unavailable) {
                // The next authenticated wake or Settings call can restore the enrolled receiver.
            } finally {
                restoringSiteAccess.set(false);
            }
        }, "lemma-site-access-restore");
        worker.setDaemon(true);
        worker.start();
    }

    private synchronized boolean disconnect(Connection connection) {
        if (!active.compareAndSet(connection, null)) return false;
        var lease = boundLease;
        boundLease = null;
        if (lease != null) lease.client().close();
        var attachment = siteAccessAttachment;
        siteAccessAttachment = null;
        connection.commands().close();
        if (attachment != null) {
            try { attachment.close(); }
            catch (Exception unavailable) {
                // The phone binding is already invalidated.
            }
        }
        return true;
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
            disconnect(connection);
            connection = null;
        }
        if (binding == null) return;
        var push = LifePush.parse(data, binding.owner());
        if (push == null) return;
        if (push.kind() == LifePush.Kind.STOP) {
            receiveStop(push, connection == null ? null : connection.commands(), ownerIntents);
            clearNotices();
        } else if (push.kind() == LifePush.Kind.COMMAND_PENDING) {
            if (connection != null) connection.commands().wake();
            if (connection == null || !connection.commands().hasWindows()) {
                if (savedDevice(binding.owner()) != null) notices.openLemma();
                if (connection == null) restoreSiteAccess();
            }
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

    static void receiveStop(LifePush push, CommandGateway commands, OwnerIntentFence ownerIntents) {
        if (commands == null) {
            ownerIntents.revoke();
            return;
        }
        ownerIntents.revokePending();
        if (push.canStopLocally()) {
            commands.cancelPendingAuthorizations();
            commands.stopBefore(push.epoch());
        } else {
            commands.checkStop();
        }
    }

    public boolean current(Connection connection) {
        return connection != null && connection == active.get() && matches(connection, core.current());
    }

    /** Called when the native copy of the first-party session changes. */
    public void sessionChanged() {
        var previous = active.get();
        if (previous != null && !matches(previous, core.current()) && disconnect(previous)) {
            clearNotices();
        }
        if (active.get() == null) restoreSiteAccess();
    }

    private static boolean matches(Connection connection, CoreAccess.Credentials binding) {
        return binding != null && connection.phone().owner().equals(binding.owner())
                && connection.phone().authSession().equals(binding.sessionId());
    }

    public List<AccessRequest> requests(Connection connection) throws IOException {
        requireCurrent(connection);
        return available(() -> requests(connection.binding(), connection.phone().device()));
    }

    public CommandGateway.AuthorizedPermit approveLookup(Connection connection, CommandGateway.Authorization authorization,
            AccessRequest request) throws IOException {
        var pending = request(connection, request.id());
        if (!request.equals(pending)) throw new IOException("This lookup request has changed.");
        return available(() -> phoneOperations.approveLookup(connection, authorization, pending));
    }

    public BrowserWindow startBrowser(Connection connection, CommandGateway.Authorization authorization, Mode mode,
            UUID requestId, UUID client, String task, String preset, boolean allowHistory) throws IOException {
        requireCurrent(connection);
        var pending = requestId == null ? null : request(connection, requestId);
        if ((pending == null) != (client == null) || (pending != null && !pending.client().equals(client))) {
            throw new IOException("This browser request has changed.");
        }
        return available(() -> phoneOperations.startBrowser(connection, authorization, mode, pending, task, preset, allowHistory));
    }

    public BrowserWindow resumeBrowser(Connection connection, CommandGateway.Authorization authorization, BrowserWindow paused)
            throws IOException {
        requireCurrent(connection);
        return available(() -> phoneOperations.resumeBrowser(connection, authorization, paused));
    }

    public UUID approveBrowserAttach(Connection connection, BrowserWindow window, UUID requestId, UUID client)
            throws IOException {
        var pending = request(connection, requestId);
        if (!pending.client().equals(client)) throw new IOException("This attach request has changed.");
        return available(() -> phoneOperations.approveAttach(connection, window, pending));
    }

    public void pauseBrowser(Connection connection, UUID session, boolean handedOver) throws IOException {
        requireCurrent(connection);
        available(() -> {
            phoneOperations.pauseBrowser(connection, session, handedOver);
            return null;
        });
    }

    private AccessRequest request(Connection connection, UUID id) throws IOException {
        for (var pending : requests(connection)) if (pending.id().equals(id)) return pending;
        throw new IOException("This Life request is no longer available.");
    }

    private void requireCurrent(Connection connection) throws IOException {
        if (!current(connection)) throw new IOException("The app session has changed");
    }

    static <T> T available(RulesRead<T> operation) throws IOException {
        try {
            return operation.read();
        } catch (CoreAccess.Unavailable failure) {
            if (failure.status == 401 || failure.status == 403 || failure.status == 404 || failure.status == 405) {
                throw new UpdateRequired(failure);
            }
            throw failure;
        }
    }

    /** A18 registration is performed on the same A5 device and first-party owner session. */
    @TargetApi(30)
    public synchronized ApprovalKeyGateway.Registration approvalKeyRegistration(Connection connection)
            throws IOException, GeneralSecurityException {
        requireCurrent(connection);
        if (!siteAccessEnabled()) throw new IOException("Site access is unavailable");
        if (connection.approvals().current() == null) {
            var binding = core.current(connection.phone().owner(), connection.phone().authSession());
            if (binding == null) throw new IOException("The app session has changed");
            var approval = connection.keys().approval().enroll(app, binding.token());
            requireCurrent(connection);
            connection.approvals().publish(approval);
        }
        return connection.approvals().current();
    }

    /** Enroll or replace A18 for the current Drive binding on its worker, independently of Site access. */
    @TargetApi(30)
    public synchronized ApprovalKeyGateway.Registration registerDriveApprovalKey(Connection connection, boolean replace,
            BooleanSupplier authorized) throws IOException, GeneralSecurityException {
        return enrollDriveApproval(core, active::get, connection, replace, authorized, (token, replacing) -> {
            var registration = connection.keys().approval().enroll(app, token, replacing);
            if (!connection.phone().owner().equals(registration.accountId())
                    || !connection.phone().device().equals(registration.deviceId())) {
                throw new GeneralSecurityException("The approval enrollment did not match the phone");
            }
            return registration;
        }, connection.approvals());
    }

    @FunctionalInterface
    interface DriveApprovalEnrollment<T> {
        T enroll(String token, boolean replace) throws IOException, GeneralSecurityException;
    }

    static <T> T enrollDriveApproval(CoreAccess core, Supplier<Connection> active, Connection connection,
            boolean replace, BooleanSupplier authorized, DriveApprovalEnrollment<T> enrollment, ApprovalRegistrations<T> registrations)
            throws IOException, GeneralSecurityException {
        if (connection == null || connection != active.get() || !authorized.getAsBoolean()) {
            throw new IOException("The Drive approval session has changed");
        }
        var phone = connection.phone();
        var keys = connection.keys();
        if (keys == null || !phone.device().equals(keys.device()) || !phone.key().equals(keys.deviceKey())) {
            throw new GeneralSecurityException("The Drive approval phone has changed");
        }
        var credentials = core.current(phone.owner(), phone.authSession());
        if (credentials == null || connection != active.get()) {
            throw new IOException("The Drive approval session has changed");
        }
        var result = enrollment.enroll(credentials.token(), replace);
        if (!matches(connection, core.current()) || connection != active.get()) {
            throw new IOException("The Drive approval session has changed");
        }
        // A18 has committed. Losing Drive focus does not undo rotation for the same account and phone.
        registrations.publish(result);
        if (!authorized.getAsBoolean()) {
            throw new IOException("The Drive approval session has changed");
        }
        return result;
    }

    public SiteAccessWork claimSiteAccessInventory(Connection connection) throws IOException {
        requireCurrent(connection);
        var backend = new CoreCommandBackend(core, connection.binding());
        return connection.commands().claimSiteAccessInventory(() -> available(() -> backend.queueSiteAccessInventory(connection.phone())));
    }

    public void wakeSiteAccess(Connection connection) throws IOException {
        requireCurrent(connection);
        connection.commands().wakeSiteAccess();
    }

    /** The Core endpoint verifies the signed context and persists site-access evidence transactionally. */
    public boolean uploadSiteAccessResult(Connection connection, byte[] exactJson, byte[] signature) throws IOException {
        requireCurrent(connection);
        if (!siteAccessEnabled()) throw new IOException("Site access is unavailable");
        return new CoreCommandBackend(core, connection.binding()).uploadSiteAccess(exactJson, signature);
    }

    /** Read the owner-scoped policy and group membership using the installed phone's session. */
    public RulesSnapshot rules(Connection connection) throws IOException {
        if (!current(connection)) throw new IOException("The app session has changed");
        String owner = connection.phone().owner().toString();
        var fields = put(new JSONObject(), "p_expected_owner", owner);
        var snapshot = available(() -> readRules(
                () -> core.object(connection.binding(), "/rest/v1/rpc/life_site_rules_snapshot", fields),
                () -> core.array(connection.binding(), "/rest/v1/life_site_groups?select=id,sites&user_id=eq." + owner)));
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
        ownerIntents.revoke();
        var connection = active.get();
        if (connection != null) connection.commands().stopLocal();
        clearNotices();
    }

    public boolean stopLocal(Connection expected) {
        if (!current(expected)) return false;
        ownerIntents.revoke();
        expected.commands().stopLocal();
        clearNotices();
        return true;
    }

    private void clearNotices() {
        try {
            notices.clear();
        } catch (RuntimeException unavailable) {
            // A notification service failure cannot prevent the Core Stop.
        }
    }

    public boolean hasNotificationEnrollment() {
        var binding = core.current();
        return binding != null && savedAppDeviceKey(binding.owner()) != null;
    }

    /** The Life registration uses a dedicated Firebase installation to leave the timer token intact. */
    public boolean registerNotificationToken(String lifeToken, String timerToken, String appVersion) throws IOException {
        var binding = core.current();
        String key = binding == null ? null : savedAppDeviceKey(binding.owner());
        return key != null && registerNotificationToken(core, binding, key, lifeToken, timerToken, appVersion);
    }

    static boolean registerNotificationToken(CoreAccess core, CoreAccess.Credentials binding, String deviceKey,
            String lifeToken, String timerToken, String appVersion) throws IOException {
        if (lifeToken == null || lifeToken.equals(timerToken)
                || lifeToken.length() < 20 || lifeToken.length() > 4096) return false;
        var body = put(put(put(new JSONObject(), "p_key", deviceKey), "p_token", lifeToken), "p_app_version", appVersion);
        var receipt = core.object(binding, "/rest/v1/rpc/register_push_token", body);
        return receipt != null && Boolean.TRUE.equals(receipt.opt("registered"));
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

    private String savedAppDeviceKey(UUID owner) {
        var enrollment = app.getSharedPreferences(ENROLLMENT, Context.MODE_PRIVATE).getAll();
        Object key = enrollment.get("appDeviceKey");
        return owner.toString().equals(enrollment.get("owner")) && key instanceof String encoded
                && encoded.matches("p256v1:[A-Za-z0-9_-]{44}") ? encoded : null;
    }
}
