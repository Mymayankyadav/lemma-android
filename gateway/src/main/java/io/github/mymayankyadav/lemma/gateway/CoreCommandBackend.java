package io.github.mymayankyadav.lemma.gateway;

import static io.github.mymayankyadav.lemma.gateway.CommandGateway.*;
import static io.github.mymayankyadav.lemma.gateway.WireValues.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.json.JSONException;
import org.json.JSONObject;
import io.github.mymayankyadav.lemma.gateway.keys.SignedDeviceResult;

final class CoreCommandBackend implements Backend {
    private static final String REST = "/rest/v1/";
    private final CoreAccess core;
    private final CoreAccess.Credentials binding;

    CoreCommandBackend(CoreAccess core, CoreAccess.Credentials binding) {
        this.core = core;
        this.binding = binding;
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
        var result = new ArrayList<Queued>();
        var rows = core.array(binding, REST + "life_device_commands?select=id,user_id,device_id,device_key_id,"
                + "session_id,grant_id,generation,version,protocol_version,kind,issued_at,expires_at,correlation_id"
                + "&user_id=eq." + phone.owner() + "&device_id=eq." + phone.device()
                + "&device_key_id=eq." + phone.key() + "&status=eq.queued&order=issued_at.asc,id.asc&limit=64");
        for (int i = 0; i < rows.length(); i++) {
            try {
                var row = rows.getJSONObject(i);
                result.add(new Queued(uuid(row, "id"), uuid(row, "user_id"), uuid(row, "device_id"),
                        uuid(row, "device_key_id"), optionalUuid(row, "session_id"), optionalUuid(row, "grant_id"),
                        integer(row, "generation"), integer(row, "version"),
                        Math.toIntExact(integer(row, "protocol_version")), kind(row), time(row, "issued_at"),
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
    public void upload(Phone phone, SignedDeviceResult result) throws IOException {
        JSONObject body = new JSONObject();
        put(body, "result_json", new String(result.resultUtf8(), StandardCharsets.UTF_8));
        put(body, "signature_der_base64", Base64.getEncoder().encodeToString(result.signatureDer()));
        core.request(binding, "/functions/v1/mcp/life/device-result", body);
    }

    @Override
    public AutoCloseable subscribe(Phone phone, Runnable wake) {
        return new RealtimeSocket(() -> core.current(phone.owner(), phone.authSession()),
                "realtime:life-command:" + phone.owner() + ":" + phone.key(), wake);
    }

    private JSONObject first(String query) throws IOException {
        var rows = core.array(binding, REST + query + "&limit=1");
        return rows.length() == 0 ? null : rows.optJSONObject(0);
    }

    private static Kind kind(JSONObject json) throws JSONException {
        return Kind.valueOf(text(json, "kind").toUpperCase(Locale.ROOT));
    }

    private static IOException invalid(Exception cause) {
        return new IOException("Invalid command state returned by Core", cause);
    }
}
