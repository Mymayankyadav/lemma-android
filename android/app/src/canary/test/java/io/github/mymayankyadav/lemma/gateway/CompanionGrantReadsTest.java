package io.github.mymayankyadav.lemma.gateway;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import io.github.mymayankyadav.lemma.browser.siteaccess.SignedSiteGrant;
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteGrant;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import org.json.JSONObject;
import org.junit.Test;

public final class CompanionGrantReadsTest {
    private static final String A = "a".repeat(64);
    private static final String B = "b".repeat(64);
    private static final String S = "1234567890123456";
    private static final String T = "fedcba9876543210";

    private static JSONObject policy() throws Exception {
        return new JSONObject().put("revision", A).put("defaultsRevision", B).put("sessionId", JSONObject.NULL);
    }

    @Test public void concurrentRuleOrGroupChangeOrBorrowedSessionRefuses() throws Exception {
        CompanionGrantReads.requireSamePolicy(policy(), policy());
        assertThrows(IOException.class, () -> CompanionGrantReads.requireSamePolicy(policy(), policy().put("revision", B)));
        assertThrows(IOException.class, () -> CompanionGrantReads.requireSamePolicy(policy(), policy().put("defaultsRevision", A)));
        assertThrows(IOException.class, () -> CompanionGrantReads.requireSamePolicy(policy(), policy().put("sessionId", "other")));
    }

    @Test public void onlyConfirmedWatchCanReadWithItsActiveSiteWindow() throws Exception {
        UUID session = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        var expires = Instant.parse("2026-12-11T10:00:00Z");
        var watch = new CommandGateway.Permit(CommandGateway.Mode.WATCH, session, null, null, 7, expires);
        var drive = new CommandGateway.Permit(CommandGateway.Mode.DRIVE, session, null, null, 7, expires);
        var binding = new Object();
        assertTrue(CompanionGrantReads.watchWindow(session, watch, binding, binding, true));
        assertFalse(CompanionGrantReads.watchWindow(session, watch, binding, binding, false));
        assertFalse(CompanionGrantReads.watchWindow(session, watch, binding, new Object(), true));
        assertFalse(CompanionGrantReads.watchWindow(session, watch, null, null, true));
        assertFalse(CompanionGrantReads.watchWindow(other, watch, binding, binding, true));
        assertFalse(CompanionGrantReads.watchWindow(session, drive, binding, binding, true));

        var source = policy().put("sessionId", session.toString());
        var foreign = policy().put("sessionId", other.toString());
        CompanionGrantReads.requireSamePolicy(source, source, session);
        assertThrows(IOException.class, () -> CompanionGrantReads.requireSamePolicy(source, source));
        assertThrows(IOException.class, () -> CompanionGrantReads.requireSamePolicy(policy(), policy(), session));
        assertThrows(IOException.class, () -> CompanionGrantReads.requireSamePolicy(foreign, source, session));
        assertThrows(IOException.class, () -> CompanionGrantReads.requireSamePolicy(source, foreign, session));
        assertThrows(IOException.class, () -> CompanionGrantReads.requireSamePolicy(source,
                policy().put("sessionId", session.toString()).put("revision", B), session));
    }

    @Test public void customSourceNeedsIdenticalActiveDurableGrantAndEnrollment() throws Exception {
        var grant = new SiteGrant("g", "owner", "phone", "https://custom.example", SiteGrant.GENERAL,
                SiteGrant.UNTIL_REVOKED, null, 100, SiteGrant.UNTIL_REVOKED_EXPIRES_AT_EPOCH_SECOND, A);
        var proof = new SignedSiteGrant(grant, S, T);
        var good = new JSONObject().put("grant_id", grant.grantId()).put("duration", grant.duration())
                .put("session_id", JSONObject.NULL).put("revoked_at", JSONObject.NULL).put("origin", grant.origin())
                .put("signed_statement", new String(grant.signingBytes(), StandardCharsets.US_ASCII))
                .put("rules_signature", S).put("approval_signature", T).put("rules_key_id", A).put("approval_key_id", B);
        assertTrue(CompanionGrantReads.matchesProof(good, proof, A, B));
        for (String field : new String[] {"grant_id", "duration", "origin", "session_id", "revoked_at",
                "signed_statement", "rules_signature", "approval_signature", "rules_key_id", "approval_key_id"}) {
            assertFalse(field, CompanionGrantReads.matchesProof(new JSONObject(good.toString()).put(field, "changed"), proof, A, B));
        }
    }
}
