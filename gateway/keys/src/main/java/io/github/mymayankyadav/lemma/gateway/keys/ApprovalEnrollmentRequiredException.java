package io.github.mymayankyadav.lemma.gateway.keys;

import java.security.InvalidKeyException;

/** The trusted host must ask the owner to enroll an approval key again. */
public final class ApprovalEnrollmentRequiredException extends InvalidKeyException {
    ApprovalEnrollmentRequiredException() {
        super("Approval key enrollment is required");
    }
}
