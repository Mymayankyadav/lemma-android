package io.github.mymayankyadav.lemma.mail;

import static org.junit.Assert.assertEquals;

import java.util.List;
import org.junit.Test;

public final class MailCredentialTest {
    @Test public void redactsVerificationInstructionsAndPunctuatedAccountCodes() {
        try (MailCredential credential = new MailCredential("fixture-user", "native-test-secret".toCharArray())) {
            for (String subject : List.of(
                    "Use 123456 to verify your email address",
                    "Your Apple Account Code is: 123456",
                    "Verify your email: Z5J8K3",
                    "Sign-up confirmation: 728436",
                    "Your Example code is - Z5J8K3",
                    "Your Example code is\uFF1A \uFF14\uFF12\uFF18\uFF11\uFF19\uFF17")) {
                assertEquals("(Redacted subject)", credential.filterSubject(subject));
            }
        }
    }

    @Test public void preservesOrdinaryNonCredentialSubjects() {
        try (MailCredential credential = new MailCredential("fixture-user", "native-test-secret".toCharArray())) {
            assertEquals("Synthetic seminar notice", credential.filterSubject("Synthetic seminar notice"));
            assertEquals("Your Example code is ready for review in 2026",
                credential.filterSubject("Your Example code is ready for review in 2026"));
        }
    }
}
