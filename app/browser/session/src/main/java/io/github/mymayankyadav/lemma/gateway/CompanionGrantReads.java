package io.github.mymayankyadav.lemma.gateway;

import io.github.mymayankyadav.lemma.browser.siteaccess.SignedSiteGrant;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** First-party views of current site access. Never accept a phone-local grant without its live mirror. */
public final class CompanionGrantReads {
    private CompanionGrantReads() {}

    public static JSONArray sites(CoreAccess core, AndroidLifeGateway.Connection connection) throws IOException, JSONException {
        var owner = connection.phone().owner();
        var response = core.object(connection.binding(), "/rest/v1/rpc/life_site_access_list",
                new JSONObject().put("p_expected_owner", owner.toString()));
        if (response == null) throw new IOException("Site access is unavailable");
        return response.getJSONArray("sites");
    }

    public static boolean mirrored(CoreAccess core, AndroidLifeGateway.Connection connection, SignedSiteGrant proof,
            String rulesKey, String approvalKey) throws IOException, JSONException {
        var grant = proof.statement();
        var phone = connection.phone();
        if (!phone.owner().toString().equals(grant.ownerId()) || !phone.device().toString().equals(grant.phoneId())
                || !grant.grantId().matches("[a-z0-9_-]{1,64}")) return false;
        String query = "/rest/v1/life_site_grants?select=grant_id,origin,duration,signed_statement,rules_signature,"
                + "approval_signature,rules_key_id,approval_key_id,session_id,revoked_at&user_id=eq." + phone.owner()
                + "&phone_id=eq." + phone.device() + "&grant_id=eq." + grant.grantId() + "&limit=2";
        var rows = core.array(connection.binding(), query);
        if (rows.length() != 1) return false;
        var row = rows.getJSONObject(0);
        return JSONObject.NULL.equals(row.get("revoked_at")) && JSONObject.NULL.equals(row.get("session_id"))
                && "until-revoked".equals(row.get("duration")) && grant.grantId().equals(row.get("grant_id"))
                && grant.origin().equals(row.get("origin")) && rulesKey.equals(row.get("rules_key_id"))
                && approvalKey.equals(row.get("approval_key_id"))
                && new String(grant.signingBytes(), StandardCharsets.US_ASCII).equals(row.get("signed_statement"))
                && proof.signatureBase64().equals(row.get("rules_signature"))
                && proof.passkeySignatureBase64().equals(row.get("approval_signature"));
    }
}
