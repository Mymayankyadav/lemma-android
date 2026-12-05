package io.github.mymayankyadav.lemma.gateway.keys;

import io.github.mymayankyadav.lemma.bridge.PolicyEditStatement;
import io.github.mymayankyadav.lemma.bridge.PolicyEditStatement.Scope;
import io.github.mymayankyadav.lemma.bridge.PolicyEditStatement.TargetKind;
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Action;
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Decision;
import java.security.GeneralSecurityException;
import java.util.Base64;
import java.util.Objects;

/** Verifies a policy edit against the caller's trusted enrollment and current policy. */
public final class PolicyEditVerifier {
    private PolicyEditVerifier() {}

    /** Supply these claims from trusted state and the proposed edit before applying it. */
    public record Expected(String keyId, String ownerId, String phoneId, String policyRevision,
            String defaultsRevision, TargetKind targetKind, String target, Action action, Scope scope,
            Decision from, Decision to) {
        public Expected {
            Objects.requireNonNull(from, "from");
            Objects.requireNonNull(to, "to");
        }

        private boolean matches(PolicyEditStatement statement) {
            return equals(new Expected(statement.keyId(), statement.ownerId(), statement.phoneId(),
                statement.policyRevision(), statement.defaultsRevision(), statement.targetKind(), statement.target(),
                statement.action(), statement.scope(), statement.from(), statement.to()));
        }
    }

    public static boolean verify(Expected expected, byte[] pinnedRulesSpki, byte[] canonicalStatement,
            String signatureBase64, long now) {
        if (expected == null || signatureBase64 == null || signatureBase64.length() < 12
                || signatureBase64.length() > 96) return false;
        try {
            PolicyEditStatement statement = PolicyEditStatement.parse(canonicalStatement);
            if (!statement.isCurrent(now) || !expected.matches(statement)) return false;

            byte[] signature = Base64.getDecoder().decode(signatureBase64);
            if (!signatureBase64.equals(Base64.getEncoder().encodeToString(signature))) return false;

            var key = LocalKeyRegistration.decodePublicKey(pinnedRulesSpki);
            return statement.keyId().equals(LocalKeyRegistration.keyId(key.getEncoded()))
                && LocalKeyRegistration.verifySignature(key, statement.signingBytes(), signature);
        } catch (IllegalArgumentException | GeneralSecurityException invalid) {
            return false;
        }
    }

    /**
     * Checks the proof requirement for an edit. Commit it against the same prior policy revision
     * and advance that revision atomically so the authorization can only apply once.
     */
    public static boolean acceptsEdit(Expected expected, byte[] pinnedRulesSpki, byte[] canonicalStatement,
            String signatureBase64, long now) {
        if (expected == null) return false;
        if (expected.to().ordinal() <= expected.from().ordinal()) {
            return canonicalStatement == null && signatureBase64 == null;
        }
        return verify(expected, pinnedRulesSpki, canonicalStatement, signatureBase64, now);
    }
}
