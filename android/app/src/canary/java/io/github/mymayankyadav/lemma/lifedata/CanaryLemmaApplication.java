package io.github.mymayankyadav.lemma.lifedata;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import io.github.mymayankyadav.lemma.CanaryLifeRuntime;
import io.github.mymayankyadav.lemma.LemmaApplication;
import io.github.mymayankyadav.lemma.SessionStore;
import io.github.mymayankyadav.lemma.browser.activity.LocalSites;
import io.github.mymayankyadav.lemma.browser.journey.InstalledJourneySources;
import io.github.mymayankyadav.lemma.browser.journey.JourneyAccess;
import io.github.mymayankyadav.lemma.browser.journey.JourneyAuthority;
import io.github.mymayankyadav.lemma.health.HealthHost;
import io.github.mymayankyadav.lemma.mail.MailHost;
import io.github.mymayankyadav.lemma.usage.UsageHost;
import java.io.IOException;
import java.time.LocalDate;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.json.JSONException;
import org.json.JSONObject;

/** Canary is the only distribution that packages and supplies the three native data modules. */
public final class CanaryLemmaApplication extends LemmaApplication
        implements HealthHost, UsageHost, MailHost, PhoneDataProvider {
    private CanaryHealthHost health;
    private CanaryUsageHost usage;
    private CanaryMailHost mail;
    private CanaryLifeRuntime life;
    private LifeDataSessionClient siteSessions;
    private volatile JourneyLifecycle journeyLifecycle;
    private CanaryLocalMeasures measures;

    @Override protected void initializeLifeGateway() {
        life = new CanaryLifeRuntime(this);
    }

    @Override protected void initializeLifeData() {
        LifeDataSessionClient sessions = new LifeDataSessionClient(this);
        siteSessions = sessions;
        measures = new CanaryLocalMeasures(this, sessions);
        restore(ignored -> {
            LocalSites.install(this, SessionStore::version);
            InstalledJourneySources.install();
            updateSiteOwner();
            if (InstalledJourneySources.ready()) journeyLifecycle = new JourneyLifecycle(this, sessions);
        });
        health = new CanaryHealthHost(sessions);
        usage = new CanaryUsageHost(sessions);
        mail = new CanaryMailHost(sessions);
        // Restore persisted jobs here as well as at opt-in: JobService can start a new app process.
        restore(CanaryHealthModule::restore);
        restore(CanaryUsageModule::restore);
        restore(CanaryMailModule::restore);
    }

    private void restore(Consumer<android.content.Context> operation) {
        try { operation.accept(this); }
        catch (RuntimeException unavailable) {
            // A temporarily unavailable Android service must not prevent app startup or the other jobs.
        }
    }

    private void updateSiteOwner() {
        long stamp = SessionStore.version();
        if (siteSessions == null || (stamp & 1L) != 0) return;
        LifeDataSessionClient.SiteIdentity identity = siteSessions.siteIdentity();
        if (SessionStore.version() != stamp) return;
        if (identity == null) LocalSites.ownerChanged(null, null, 0, stamp);
        else LocalSites.ownerChanged(identity.owner(), identity.sessionId(), identity.expiresAt(), stamp);
    }

    /** The first-party native feature client owns this registration. No page-supplied identity or flags. */
    @androidx.annotation.MainThread
    public AutoCloseable bindJourneySources(JourneyAuthority authority) {
        long stamp = SessionStore.version();
        LifeDataSessionClient.SiteIdentity identity = siteSessions == null ? null : siteSessions.siteIdentity();
        if ((stamp & 1L) != 0 || identity == null || identity.sessionId() == null ||
            identity.expiresAt() <= System.currentTimeMillis() || !authority.approvedKit() ||
            !authority.current(identity.owner(), identity.sessionId()) || stamp != SessionStore.version()) {
            throw new IllegalStateException("Canary owner capability unavailable");
        }
        return JourneyAccess.bind(authority, identity.owner(), identity.sessionId());
    }

    @Override public void phoneDataSessionChanged() {
        JourneyAccess.revoke();
        if (journeyLifecycle != null) journeyLifecycle.sessionChanged();
        if (measures != null) measures.sessionChanged();
        restore(ignored -> updateSiteOwner());
        if (life != null) life.sessionChanged();
        if (health == null || usage == null || mail == null) return;
        restore(CanaryHealthModule::onSessionChanged);
        restore(CanaryUsageModule::restore);
        restore(CanaryMailModule::onSessionChanged);
    }

    /**
     * Native entry point for one authenticated goal or active workflow signal. The installed host
     * supplies the live feature check and exact revision/alias/step check, never page arguments.
     * Close on Stop, logout or withdrawal. A paused surface discards its grant automatically.
     */
    @androidx.annotation.MainThread
    public DeviceMeasures deviceMeasures(androidx.activity.ComponentActivity activity, DeviceMeasures.Identity owner,
            DeviceMeasures.Scope scope, String selectedApp, CanaryDeviceMeasures.Area area,
            BooleanSupplier feature, BooleanSupplier current) {
        if (activity.getApplication() != this) throw new IllegalArgumentException("Wrong application");
        return new CanaryDeviceMeasures(activity, owner, scope, selectedApp, area, feature, current).source();
    }

    @Override public String healthOwnerId() { return health == null ? null : health.healthOwnerId(); }

    @Override public void upsertHealthDay(String owner, HealthHost.Day day) throws IOException {
        if (health == null) throw new IOException("Health host is unavailable");
        health.upsertHealthDay(owner, day);
    }

    @Override public String usageOwnerId() { return usage == null ? null : usage.usageOwnerId(); }

    @Override public String usageCollectionOwnerId() { return usage == null ? null : usage.usageCollectionOwnerId(); }

    @Override public void upsertUsageDay(String owner, LocalDate day, List<UsageHost.Row> rows) throws IOException {
        if (usage == null) throw new IOException("Usage host is unavailable");
        usage.upsertUsageDay(owner, day, rows);
    }

    @Override public String mailOwnerId() { return mail == null ? null : mail.mailOwnerId(); }

    @Override public MailHost.Server imscServer() { return CanaryMailHost.IMSC_SERVER; }

    @Override public JSONObject writeMailIndex(String owner, JSONObject request) throws IOException {
        if (mail == null) throw new IOException("Mail host is unavailable");
        return mail.writeMailIndex(owner, request);
    }

    @Override public void phoneDataCall(String method, Activity activity, JSONObject arguments,
            BooleanSupplier current, Consumer<JSONObject> reply) {
        if (!current.getAsBoolean()) { reply.accept(failure("state_changed")); return; }
        try {
            switch (method) {
                case "localMeasure" -> measures.call(activity, arguments, current, reply);
                case "healthStatus" -> CanaryHealthModule.status(activity, current, reply);
                case "healthRequest" -> CanaryHealthModule.request(activity, arguments, current, reply);
                case "usageStatus" -> reply.accept(CanaryUsageModule.status(activity));
                case "openUsageAccess" -> reply.accept(CanaryUsageModule.request(activity, arguments));
                case "usageSet" -> reply.accept(CanaryUsageModule.set(activity, arguments));
                case "mailImapStatus" -> reply.accept(CanaryMailModule.status(activity));
                case "mailImapConnect" -> reply.accept(CanaryMailModule.connect(activity, arguments));
                default -> reply.accept(failure("unsupported"));
            }
        } catch (JSONException | RuntimeException unavailable) {
            reply.accept(failure("unavailable"));
        }
    }

    @Override public boolean phoneDataOpen(Activity activity) {
        try {
            activity.startActivity(new Intent(activity, CanaryPhoneDataActivity.class));
            return true;
        } catch (ActivityNotFoundException | SecurityException unavailable) {
            return false;
        }
    }

    @Override public void phoneDataCapabilities(Activity activity, BooleanSupplier current,
            Consumer<JSONObject> reply) {
        CanaryHealthModule.status(activity, current, healthStatus -> {
            try {
                JSONObject mailStatus = CanaryMailModule.status(activity);
                reply.accept(new JSONObject()
                    .put("health", capability(healthStatus.optBoolean("available", false),
                        healthStatus.optString("permission", "not-asked")))
                    .put("usage", capability(CanaryUsageModule.supported(), CanaryUsageModule.permission(activity)))
                    .put("imap", capability(true, mailStatus.optBoolean("connected", false) ? "granted" : "not-asked")));
            } catch (JSONException | RuntimeException unavailable) {
                reply.accept(new JSONObject());
            }
        });
    }

    private static JSONObject capability(boolean available, String permission) throws JSONException {
        return new JSONObject().put("available", available).put("permission", permission);
    }

    private static JSONObject failure(String reason) {
        try { return new JSONObject().put("ok", false).put("error", reason); }
        catch (JSONException impossible) { throw new IllegalStateException(impossible); }
    }
}
