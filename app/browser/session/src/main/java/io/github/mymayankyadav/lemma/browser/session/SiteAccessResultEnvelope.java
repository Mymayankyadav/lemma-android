package io.github.mymayankyadav.lemma.browser.session;

import io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessCoordinator.Level;
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessCoordinator.Refusal;
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessCoordinator.SiteEntry;
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteGrant;
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteGrantStore;
import io.github.mymayankyadav.lemma.browser.siteaccess.SignedSiteGrant;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Serializes the OS-L38 result bytes for A5 to sign. */
final class SiteAccessResultEnvelope {
    private SiteAccessResultEnvelope() {}

    static byte[] list(UUID command, Instant completed, String defaultsRevision, List<SiteEntry> installed,
            SiteGrantStore.Snapshot snapshot, String approvalKeyId) throws JSONException {
        var sites = new JSONArray();
        for (var site : installed) {
            sites.put(new JSONObject().put("origin", site.origin()).put("level", site.level().wireName)
                    .put("since", site.since().toString()));
        }
        var grants = new JSONArray();
        for (var grant : snapshot.grants()) {
            var statement = grant.statement();
            if (!defaultsRevision.equals(statement.defaultsRevision())
                    || snapshot.revokedGrantIds().contains(statement.grantId())) {
                throw new IllegalArgumentException("The grant does not belong to this site inventory");
            }
            grants.put(grantDetails(grant, approvalKeyId).put("origin", statement.origin()));
        }
        var payload = new JSONObject().put("defaults_revision", defaultsRevision).put("installed", sites)
                .put("grants", grants);
        return done(command, completed, payload);
    }

    static byte[] revoke(UUID command, Instant completed, UUID operation) throws JSONException {
        return done(command, completed, new JSONObject().put("operation_id", operation.toString())
                .put("status", "revoked"));
    }

    static byte[] granted(UUID command, Instant completed, UUID request, SignedSiteGrant grant, String approvalKeyId)
            throws JSONException {
        var result = grantDetails(grant, approvalKeyId).put("request_id", request.toString()).put("status", "granted");
        return utf8(envelope(2, command, completed).put("result", result));
    }

    static byte[] refused(UUID command, Instant completed, UUID request, Refusal reason) throws JSONException {
        var result = new JSONObject().put("request_id", request.toString()).put("status", "refused")
                .put("reason", reason.wireName);
        return utf8(envelope(2, command, completed).put("result", result));
    }

    private static JSONObject grantDetails(SignedSiteGrant grant, String approvalKeyId) throws JSONException {
        var statement = grant.statement();
        var proof = new JSONObject().put("statement", new String(statement.signingBytes(), StandardCharsets.US_ASCII))
                .put("signature_base64", grant.signatureBase64()).put("passkey_signature_base64", grant.passkeySignatureBase64())
                .put("approval_key_id", approvalKeyId);
        var level = SiteGrant.REFERENCE.equals(statement.group()) ? Level.READ_ONLY : Level.EVERYDAY;
        return new JSONObject().put("grant_id", statement.grantId()).put("level", level.wireName)
                .put("duration", statement.duration()).put("proof", proof);
    }

    private static byte[] done(UUID command, Instant completed, JSONObject payload) throws JSONException {
        return utf8(envelope(1, command, completed).put("outcome", "done").put("payload", payload));
    }

    private static JSONObject envelope(int version, UUID command, Instant completed) throws JSONException {
        return new JSONObject().put("protocol_version", version).put("command_id", command.toString())
                .put("completed_at", completed.truncatedTo(ChronoUnit.SECONDS).toString());
    }

    private static byte[] utf8(JSONObject envelope) {
        return envelope.toString().getBytes(StandardCharsets.UTF_8);
    }
}
