package io.github.mymayankyadav.lemma.bridge;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Dispatches a closed set of Life calls against the app's native owner session. */
public final class LifeBridge {
    public static final int BRIDGE_VERSION = LifeBridgeFacade.BRIDGE_VERSION;
    private static final int MAX_INTAKE_APPS = 100;
    private static final Pattern PACKAGE_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+");

    public enum Method {
        LIFE_CAPABILITIES("lifeCapabilities", "bridgeVersion"),
        BROWSER_OPEN("browserOpen", "url", "site"),
        BROWSER_SEARCH_LOCAL("browserSearchLocal", "q", "limit"),
        BROWSER_SUGGEST("browserSuggest", "q"),
        BROWSER_SETTINGS_OPEN("browserSettingsOpen"),
        BROWSER_OPEN_TAB("browserOpenTab", "url", "background"),
        BROWSER_DRIVE("browserDrive", "task", "preset"),
        BROWSER_WATCH("browserWatch"),
        BROWSER_SESSIONS("browserSessions"),
        BROWSER_STOP("browserStop"),
        SITE_CONNECT("siteConnect", "site"),
        SITE_FORGET("siteForget", "site"),
        SITE_STATUS("siteStatus"),
        RULES_GET("rulesGet"),
        RULES_SET("rulesSet", "changes"),
        LOOKUP_WINDOW_START("lookupWindowStart", "clientId", "sources", "minutes"),
        LOOKUP_STOP("lookupStop"),
        LOOKUP_STATUS("lookupStatus"),
        APPROVALS_PENDING("approvalsPending"),
        APPROVAL_DECIDE("approvalDecide", "requestId", "decision", "minutes"),
        INTAKE_SETTINGS("intakeSettings"),
        INTAKE_SET("intakeSet", "activity", "money", "apps"),
        OPEN_NOTIFICATION_ACCESS("openNotificationAccess"),
        OPEN_RESTRICTED_SETTINGS_HELP("openRestrictedSettingsHelp"),
        HEALTH_STATUS("healthStatus"),
        HEALTH_REQUEST("healthRequest", "types", "background", "history"),
        USAGE_STATUS("usageStatus"),
        OPEN_USAGE_ACCESS("openUsageAccess"),
        USAGE_SET("usageSet", "apps"),
        MEMORY_SIGNALS("memorySignals", "enabled", "categories"),
        MAIL_IMAP_STATUS("mailImapStatus"),
        MAIL_IMAP_CONNECT("mailImapConnect", "host", "port", "user"),
        DEVICE_REVOKE_SELF("deviceRevokeSelf"),
        SET_SECURE_WINDOW("setSecureWindow", "enabled"),
        CONFIRM_APP_LOCK("confirmAppLock");

        private final String wireName;
        private final List<String> requestKeys;

        Method(String wireName, String... requestKeys) {
            this.wireName = wireName;
            this.requestKeys = Arrays.asList(requestKeys);
        }

        public String wireName() {
            return wireName;
        }

        static Method fromWireName(String wireName) {
            for (Method method : values()) {
                if (method.wireName.equals(wireName)) return method;
            }
            return null;
        }

        String securityResultField() {
            return switch (this) {
                case SET_SECURE_WINDOW -> "ok";
                case CONFIRM_APP_LOCK -> "authenticated";
                default -> null;
            };
        }

        boolean usesBrowserSearchFacade() {
            return switch (this) {
                case BROWSER_SEARCH_LOCAL, BROWSER_SUGGEST, BROWSER_SETTINGS_OPEN, BROWSER_OPEN_TAB -> true;
                default -> false;
            };
        }

        JSONObject failure(String error) {
            String field = securityResultField();
            return field == null ? LifeBridge.failure(error) : securityResult(field, false);
        }

        private boolean allowsKeys(JSONObject request) {
            for (Iterator<String> keys = request.keys(); keys.hasNext();) {
                if (!requestKeys.contains(keys.next())) return false;
            }
            return true;
        }
    }

    public record OwnerSession(String ownerId, String sessionId) {
        public OwnerSession {
            if (ownerId == null || ownerId.isEmpty() || sessionId == null || sessionId.isEmpty()) {
                throw new IllegalArgumentException("An authenticated owner session is required");
            }
        }
    }

    public record IntakeSettings(boolean activity, boolean money, List<String> apps) {
        public IntakeSettings {
            apps = Collections.unmodifiableList(new ArrayList<>(apps));
        }
    }

    /** App implementations must check the supplied owner session inside each storage operation. */
    public interface IntakeStore {
        boolean supportsActivity();
        boolean supportsMoney();
        IntakeSettings read(OwnerSession owner);
        boolean updateIfCurrent(OwnerSession owner, IntakeSettings settings);
    }

    public interface NotificationAccess {
        boolean granted();
        boolean openSettings();
        boolean openRestrictedSettingsHelp();
    }

    interface AppSecurity {
        void setSecureWindow(boolean enabled, Consumer<Boolean> complete);
        void confirmAppLock(Consumer<Boolean> complete);
    }

    /** Installed by the app in native code. Requests carry no account or session identity. */
    public interface Host {
        /** A thread-safe read so Capacitor can bind the owner before posting to the UI thread. */
        OwnerSession currentOwner();

        default RulesBridge.Store rulesStore() {
            return null;
        }

        default IntakeStore intake() {
            return null;
        }
    }

    private final Host host;
    private final NotificationAccess notificationAccess;
    private final AppSecurity appSecurity;
    private final BooleanSupplier enabled;
    private final RulesBridge rules;
    private final IntakeStore intake;

    LifeBridge(Host host, RulesBridge rules, NotificationAccess notificationAccess, AppSecurity appSecurity,
            BooleanSupplier enabled) {
        this.host = Objects.requireNonNull(host);
        this.notificationAccess = Objects.requireNonNull(notificationAccess);
        this.appSecurity = Objects.requireNonNull(appSecurity);
        this.enabled = Objects.requireNonNull(enabled);
        this.rules = rules;
        intake = host.intake();
    }

    public void dispatch(Method method, JSONObject request, OwnerSession owner, Consumer<JSONObject> reply) {
        try {
            if (request == null || !method.allowsKeys(request)) {
                reply.accept(method.failure("invalid_request"));
                return;
            }
            boolean active = enabled.getAsBoolean();
            if (active && !Objects.equals(owner, host.currentOwner())) {
                reply.accept(method.failure("state_changed"));
                return;
            }
            if (method == Method.LIFE_CAPABILITIES) {
                int version = LifeBridgeFacade.requestedBridgeVersion(request);
                reply.accept(version == 0 ? failure("invalid_request") : capabilities(version, active, owner));
                return;
            }
            if (!active) {
                reply.accept(method.failure("unsupported"));
                return;
            }
            switch (method) {
                case RULES_GET -> reply.accept(rules == null ? failure("unsupported") : rules.get(owner));
                case RULES_SET -> {
                    if (rules == null) reply.accept(failure("unsupported"));
                    else rules.set(owner, request, reply);
                }
                case INTAKE_SETTINGS, INTAKE_SET, OPEN_NOTIFICATION_ACCESS, OPEN_RESTRICTED_SETTINGS_HELP ->
                    reply.accept(dispatchIntake(method, request, owner));
                case SET_SECURE_WINDOW, CONFIRM_APP_LOCK -> dispatchSecurity(method, request, reply);
                default -> reply.accept(failure("unsupported"));
            }
        } catch (RuntimeException | JSONException unavailable) {
            reply.accept(method.failure("unavailable"));
        }
    }

    private void dispatchSecurity(Method method, JSONObject request, Consumer<JSONObject> reply) {
        Consumer<Boolean> complete = accepted -> reply.accept(
            securityResult(method.securityResultField(), Boolean.TRUE.equals(accepted)));
        if (method == Method.SET_SECURE_WINDOW) {
            if (request.opt("enabled") instanceof Boolean setting) appSecurity.setSecureWindow(setting, complete);
            else complete.accept(false);
        } else {
            appSecurity.confirmAppLock(complete);
        }
    }

    public void cancel() {
        if (rules != null) rules.cancel();
    }

    OwnerSession ownerForCall() {
        return host.currentOwner();
    }

    private JSONObject capabilities(int version, boolean active, OwnerSession owner) throws JSONException {
        boolean signedIn = active && owner != null;
        boolean canSign = signedIn && rules != null && rules.canSign(owner);
        boolean activity = signedIn && intake != null && intake.supportsActivity();
        boolean money = signedIn && intake != null && intake.supportsMoney();
        String intakePermission = activity || money
            ? (notificationAccess.granted() ? "granted" : "denied")
            : "not-needed";

        JSONObject capabilities = new JSONObject();
        for (String name : Arrays.asList("browser", "miniBrowser", "browserWatch", "browserDrive", "lookups", "health",
                "usage", "imap", "memorySignals", "approvals", "deviceRevocation")) {
            capabilities.put(name, capability(false, "not-needed"));
        }
        capabilities.put("rulesSigning", capability(canSign, canSign ? "granted" : "not-needed"));
        capabilities.put("activityIntake", capability(activity, activity ? intakePermission : "not-needed"));
        capabilities.put("moneyIntake", capability(money, money ? intakePermission : "not-needed"));
        return success().put("bridgeVersion", version).put("enabled", active).put("capabilities", capabilities);
    }

    private JSONObject dispatchIntake(Method method, JSONObject request, OwnerSession owner) throws JSONException {
        if (owner == null) return failure("sign_in_required");
        if (method == Method.OPEN_NOTIFICATION_ACCESS) {
            return notificationAccess.openSettings() ? success() : failure("unsupported");
        }
        if (method == Method.OPEN_RESTRICTED_SETTINGS_HELP) {
            return notificationAccess.openRestrictedSettingsHelp() ? success() : failure("unsupported");
        }
        if (intake == null) return failure("unsupported");
        if (method == Method.INTAKE_SETTINGS) {
            IntakeSettings settings = intake.read(owner);
            boolean permission = notificationAccess.granted();
            if (settings == null || !owner.equals(host.currentOwner())) return failure("state_changed");
            return success().put("activity", settings.activity()).put("money", settings.money())
                .put("apps", new JSONArray(settings.apps())).put("notificationAccess", permission);
        }

        IntakeSettings requested = parseIntakeSettings(request);
        if (requested == null) return failure("invalid_request");
        if (((requested.activity() || !requested.apps().isEmpty()) && !intake.supportsActivity())
                || (requested.money() && !intake.supportsMoney())) {
            return failure("unsupported");
        }
        return intake.updateIfCurrent(owner, requested) ? success() : failure("state_changed");
    }

    private static IntakeSettings parseIntakeSettings(JSONObject request) {
        if (!(request.opt("activity") instanceof Boolean activity) || !(request.opt("money") instanceof Boolean money)
                || !(request.opt("apps") instanceof JSONArray apps) || apps.length() > MAX_INTAKE_APPS) {
            return null;
        }
        List<String> packages = new ArrayList<>(apps.length());
        HashSet<String> seen = new HashSet<>();
        for (int index = 0; index < apps.length(); index++) {
            if (!(apps.opt(index) instanceof String name) || name.length() > 255
                    || !PACKAGE_NAME.matcher(name).matches() || !seen.add(name)) return null;
            packages.add(name);
        }
        return new IntakeSettings(activity, money, packages);
    }

    static JSONObject failure(String error) {
        try {
            return new JSONObject().put("ok", false).put("error", error);
        } catch (JSONException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static JSONObject securityResult(String field, boolean accepted) {
        try {
            return new JSONObject().put(field, accepted);
        } catch (JSONException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static JSONObject success() throws JSONException {
        return new JSONObject().put("ok", true);
    }

    private static JSONObject capability(boolean available, String permission) throws JSONException {
        return new JSONObject().put("available", available).put("permission", permission);
    }
}
