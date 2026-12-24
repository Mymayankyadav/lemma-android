package io.github.mymayankyadav.lemma.gateway;

import static io.github.mymayankyadav.lemma.gateway.CommandGateway.*;
import static io.github.mymayankyadav.lemma.gateway.WireValues.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.BiFunction;
import org.json.JSONException;
import org.json.JSONObject;
import io.github.mymayankyadav.lemma.gateway.keys.SignedDeviceResult;

final class CoreCommandBackend implements Backend {
    private static final String REST = "/rest/v1/";
    private static final String DEVICE_RESULT = "/functions/v1/mcp/life/device-result";
    private final CoreAccess core;
    private final CoreAccess.Credentials binding;
    private final BiFunction<Phone, Runnable, AutoCloseable> subscribe;

    CoreCommandBackend(CoreAccess core, CoreAccess.Credentials binding) {
        this(core, binding, (SiteAccessLeaseClient) null);
    }

    CoreCommandBackend(CoreAccess core, CoreAccess.Credentials binding, SiteAccessLeaseClient lease) {
        this(core, binding, (phone, wake) -> new RealtimeSocket(() -> core.current(phone.owner(), phone.authSession()),
                "realtime:life-command:" + phone.owner() + ":" + phone.key(), wake, lease == null ? null : lease.openChannel()));
    }

    CoreCommandBackend(CoreAccess core, CoreAccess.Credentials binding, BiFunction<Phone, Runnable, AutoCloseable> subscribe) {
        this.core = core;
        this.binding = binding;
        this.subscribe = subscribe;
    }

    @Override
    public boolean signedIn(Phone phone) {
        return core.current(phone.owner(), phone.authSession()) != null;
    }

    @Override
    public Policy policy(Phone phone) throws IOException {
        try {
            var row = first("life_policy?select=enabled,generation&user_id=eq." + phone.owner());
            return row == null ? null : new Policy(bool(row, "enabled"), integer(row, "generation"));
        } catch (JSONException | IllegalArgumentException malformed) {
            throw invalid(malformed);
        }
    }

    @Override
    public List<Queued> pending(Phone phone) throws IOException {
        return pending(phone, "", 64);
    }

    @Override
    public List<Queued> pendingSiteAccess(Phone phone) throws IOException {
        return pending(phone, "&or=(and(kind.eq.attach,grant_id.is.null),and(kind.eq.tab,protocol_version.eq.2))", 64);
    }

    @Override
    public Queued pendingSiteAccess(Phone phone, UUID id) throws IOException {
        var commands = pending(phone, "&id=eq." + id, 1);
        return commands.isEmpty() ? null : commands.get(0);
    }

    SiteInventoryReceipt queueSiteAccessInventory(Phone phone) throws IOException {
        var fields = put(put(new JSONObject(), "p_expected_owner", phone.owner().toString()), "p_device", phone.device().toString());
        var receipt = core.object(binding, REST + "rpc/life_site_access_sync", fields);
        try {
            if (receipt != null) {
                long version = integer(receipt, "version");
                if (version > 0) return new SiteInventoryReceipt(uuid(receipt, "command_id"), version);
            }
        } catch (JSONException | IllegalArgumentException invalid) {
            throw new IOException("Invalid site access inventory receipt", invalid);
        }
        throw new IOException("Site access inventory is unavailable");
    }

    private List<Queued> pending(Phone phone, String filter, int limit) throws IOException {
        var result = new ArrayList<Queued>();
        var rows = core.array(binding, REST + "life_device_commands?select=id,user_id,device_id,device_key_id,"
                + "session_id,grant_id,generation,version,protocol_version,kind,issued_at,expires_at,correlation_id,"
                + "site_request:args-%3E%3Erequest_id,site_operation:args-%3E%3Eoperation_id"
                + ",drive_protocol:args-%3Edrive_protocol,drive_kind:args-%3E%3Edrive_kind"
                + "&user_id=eq." + phone.owner() + "&device_id=eq." + phone.device()
                + "&device_key_id=eq." + phone.key() + "&status=eq.queued" + filter
                + "&order=issued_at.asc,id.asc&limit=" + limit);
        for (int i = 0; i < rows.length(); i++) {
            try {
                var row = rows.getJSONObject(i);
                var session = optionalUuid(row, "session_id");
                var grant = optionalUuid(row, "grant_id");
                int protocol = Math.toIntExact(integer(row, "protocol_version"));
                Kind projected = carrierKind(row, protocol, session, grant);
                // OS-L62 keeps a v1 carrier in the immutable table. Resolve its two
                // non-sensitive markers before claim, preserving every other binding.
                if (!row.isNull("drive_protocol") || !row.isNull("drive_kind")) {
                    if (protocol != 1 || session == null || grant == null || integer(row, "drive_protocol") != 3 ||
                            !row.isNull("site_request") || !row.isNull("site_operation")) continue;
                    String kind = text(row, "drive_kind");
                    if (projected == Kind.SNAPSHOT && kind.equals("screenshot")) projected = Kind.SCREENSHOT;
                    else if (!(projected == Kind.SNAPSHOT && kind.equals("snapshot")) &&
                            !(projected == Kind.ACT && kind.equals("act"))) continue;
                    protocol = 3;
                }
                result.add(new Queued(uuid(row, "id"), uuid(row, "user_id"), uuid(row, "device_id"),
                        uuid(row, "device_key_id"), session, grant, integer(row, "generation"), integer(row, "version"),
                        protocol, projected, time(row, "issued_at"),
                        time(row, "expires_at"), text(row, "correlation_id")));
            } catch (JSONException | RuntimeException malformed) {
                // One unusable row cannot suppress work for the rest of the current window.
            }
        }
        return result;
    }

    @Override
    public Authority authority(Phone phone, Queued command, Permit local) throws IOException {
        var policy = policy(phone);
        if (policy == null || !policy.enabled() || command.epoch() != policy.epoch()) {
            return new Authority(policy, null, null);
        }
        UUID session = command.kind() == Kind.ATTACH ? local.session() : command.session();
        try {
            var row = first("life_browser_sessions?select=id,device_id,device_key_id,client_id,mode,generation,"
                    + "state,expires_at,ended_at&user_id=eq." + phone.owner() + "&id=eq." + session);
            Session live = row == null || !row.isNull("ended_at") ? null
                    : new Session(uuid(row, "id"), uuid(row, "device_id"), uuid(row, "device_key_id"),
                        optionalUuid(row, "client_id"), Mode.valueOf(text(row, "mode").toUpperCase(Locale.ROOT)),
                        integer(row, "generation"), text(row, "state"), time(row, "expires_at"));
            var grantRow = command.grant() == null ? null : first("life_grants?select=id,client_id,scope,generation,"
                    + "issued_at,expires_at,revoked_at&user_id=eq." + phone.owner() + "&id=eq." + command.grant());
            Grant grant = grantRow == null ? null : new Grant(uuid(grantRow, "id"), uuid(grantRow, "client_id"),
                    text(grantRow, "scope"), integer(grantRow, "generation"), time(grantRow, "issued_at"),
                    time(grantRow, "expires_at"), !grantRow.isNull("revoked_at"));
            return new Authority(policy, live, grant);
        } catch (JSONException | RuntimeException malformed) {
            throw invalid(malformed);
        }
    }

    @Override
    public Claimed claim(Phone phone, Queued command) throws IOException {
        JSONObject parameters = new JSONObject();
        put(parameters, "p_device", phone.device().toString());
        put(parameters, "p_command", command.id().toString());
        put(parameters, "p_expected_version", command.version());
        JSONObject row = core.object(binding, REST + "rpc/life_phone_command", parameters);
        try {
            return row == null ? null : new Claimed(uuid(row, "command_id"), uuid(row, "device_id"),
                    optionalUuid(row, "session_id"), Math.toIntExact(integer(row, "protocol_version")),
                    kind(row), time(row, "issued_at"), time(row, "expires_at"), text(row, "correlation_id"),
                    row.getJSONObject("args"));
        } catch (JSONException | RuntimeException malformed) {
            throw invalid(malformed);
        }
    }

    @Override
    public Instant claimedAt(Phone phone, Queued command) throws IOException {
        var row = first("life_device_commands?select=claimed_at&user_id=eq." + phone.owner()
                + "&device_id=eq." + phone.device() + "&device_key_id=eq." + phone.key()
                + "&id=eq." + command.id() + "&status=eq.claimed");
        if (row == null) return null;
        try {
            return time(row, "claimed_at");
        } catch (JSONException | java.time.DateTimeException malformed) {
            return null;
        }
    }

    @Override
    public void upload(Phone phone, SignedDeviceResult result) throws IOException {
        core.request(binding, DEVICE_RESULT, resultBody(result.resultUtf8(), result.signatureDer()));
    }

    boolean uploadSiteAccess(byte[] exactJson, byte[] signature) throws IOException {
        var body = resultBody(exactJson, signature);
        try {
            if (core.postStatus(binding, DEVICE_RESULT, body) == 204) return true;
            throw new IOException("Invalid site access result acknowledgment");
        } catch (CoreAccess.Unavailable response) {
            if (response.status == 409) return false;
            throw response;
        }
    }

    private static JSONObject resultBody(byte[] exactJson, byte[] signature) {
        JSONObject body = new JSONObject();
        put(body, "result_json", new String(exactJson, StandardCharsets.UTF_8));
        put(body, "signature_der_base64", Base64.getEncoder().encodeToString(signature));
        return body;
    }

    @Override
    public AutoCloseable subscribe(Phone phone, Runnable wake) {
        return subscribe.apply(phone, wake);
    }

    private JSONObject first(String query) throws IOException {
        var rows = core.array(binding, REST + query + "&limit=1");
        return rows.length() == 0 ? null : rows.optJSONObject(0);
    }

    private static Kind kind(JSONObject json) throws JSONException {
        String kind = text(json, "kind");
        return switch (kind) {
            case "site-access-list" -> Kind.SITE_ACCESS_LIST;
            case "site-access-revoke" -> Kind.SITE_ACCESS_REVOKE;
            case "site-access-request" -> Kind.SITE_ACCESS_REQUEST;
            default -> {
                Kind legacy = Kind.valueOf(kind.toUpperCase(Locale.ROOT));
                if (legacy.siteAccess()) throw new JSONException("Invalid site access command kind");
                yield legacy;
            }
        };
    }

    private static Kind carrierKind(JSONObject row, int protocol, UUID session, UUID grant) throws JSONException {
        Kind stored = kind(row);
        // OS-L38 projects these kinds at claim time. The REST table retains the old carriers.
        if (stored == Kind.ATTACH && protocol == 1 && session == null && grant == null) {
            return row.isNull("site_operation") ? Kind.SITE_ACCESS_LIST : Kind.SITE_ACCESS_REVOKE;
        }
        if (stored == Kind.TAB && protocol == 2 && session != null && !row.isNull("site_request")) {
            return Kind.SITE_ACCESS_REQUEST;
        }
        return stored;
    }

    private static IOException invalid(Exception cause) {
        return new IOException("Invalid command state returned by Core", cause);
    }
}
