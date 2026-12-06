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

    @Test public void redactsCodeSubjectsRegardlessOfLabelOrValueSyntax() {
        try (MailCredential credential = new MailCredential("fixture-user", "native-test-secret".toCharArray())) {
            for (String subject : List.of(
                    "Auth code: 482913",
                    "Recovery code: 511482",
                    "Authorization code: 813362",
                    "Backup code: 360841",
                    "Your recovery code is ZDPQWX",
                    "Your rescue codes: violet maple river",
                    "Synthetic code review 2026",
                    "Course code: CS101")) {
                assertEquals("(Redacted subject)", credential.filterSubject(subject));
            }
        }
    }

    @Test public void preservesOrdinaryNonCredentialSubjects() {
        try (MailCredential credential = new MailCredential("fixture-user", "native-test-secret".toCharArray())) {
            assertEquals("Synthetic seminar notice", credential.filterSubject("Synthetic seminar notice"));
            assertEquals("Draft seminar programme is ready for review",
                credential.filterSubject("Draft seminar programme is ready for review"));
        }
    }

    @Test public void redactsDirectAuthenticationLabelsAndUnlabelledNumericCodes() {
        try (MailCredential credential = new MailCredential("fixture-user", "native-test-secret".toCharArray())) {
            for (String subject : List.of(
                    "Verification: 418260",
                    "Authentication: 418260",
                    "Código de verificación: 418260",
                    "認証: 418260",
                    "418260 is needed to continue",
                    "Use ４１８２６０ now",
                    "Recovery: ZDPQWX",
                    "Authorization: ZDPQWX",
                    "418 260",
                    "Draft seminar 2026")) {
                assertEquals("(Redacted subject)", credential.filterSubject(subject));
            }
        }
    }

    @Test public void screensTheFullSubjectBeforeTruncatingIt() {
        try (MailCredential credential = new MailCredential("fixture-user", "native-test-secret".toCharArray())) {
            String prefix = "Synthetic announcement " + "x".repeat(240);
            assertEquals("(Redacted subject)", credential.filterSubject(prefix + " is your one\u2011time code"));
            assertEquals("(Redacted subject)", credential.filterSubject(prefix + " native-test-secret"));
            assertEquals(prefix.substring(0, 240), credential.filterSubject(prefix));
        }
    }
}
