package io.github.mymayankyadav.lemma.mail;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.regex.Pattern;

final class MailCredential implements AutoCloseable {
    private static final Pattern FORMAT_MARKS = Pattern.compile("\\p{Cf}");
    private static final Pattern DASH = Pattern.compile("\\p{Pd}");
    private static final Pattern SPACE = Pattern.compile("[\\s\\p{Z}\\p{Cc}]+");
    // Codes may be numeric, alphabetic or recovery phrases. Do not guess a secret's grammar or
    // require a known issuer/label: ambiguous code subjects are intentionally kept off the index.
    private static final Pattern AUTH_SUBJECT = Pattern.compile(
        "\\bo[. _-]*t[. _-]*p(?=\\b|\\p{Nd}|_)"
        + "|\\b(?:codes?|c[oó]digos?|pass[ -]?codes?|passwords?|pin|cvv|[2m]fa|magic[ -]link"
        + "|auth(?:enticate|entication|orization)?|verif(?:y|ication)|validat(?:e|ion)"
        + "|confirm(?:ation)?|recover(?:y)?|backup|rescue|security|access|tokens?"
        + "|sign[ -]?(?:in|up)|log[ -]?in|two[ -]?factor)\\b"
        + "|ओटीपी|पासवर्ड|सत्यापन कोड|पिन|सीवीवी", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    // Numeric OTPs can arrive with unfamiliar or localized labels. False positives (including
    // years and order numbers) are preferable to exporting a secret into Core's mail index.
    private static final Pattern NUMERIC_SECRET = Pattern.compile("(?:\\p{Nd}[ ._-]*){4,}");

    final String user;
    final char[] password;

    MailCredential(String user, char[] password) {
        this.user = user;
        this.password = password;
    }

    String filterSubject(String subject) {
        if (subject == null) return "(No subject)";
        String clean = subject.replaceAll("[\\p{Cc}\\p{Cf}]", " ").trim();
        if (clean.isEmpty()) return "(No subject)";
        if (containsPassword(subject) || containsPassword(clean) || isCredentialSubject(subject)) {
            return "(Redacted subject)";
        }
        int codePoints = clean.codePointCount(0, clean.length());
        return codePoints <= 240 ? clean : clean.substring(0, clean.offsetByCodePoints(0, 240));
    }

    private static boolean isCredentialSubject(String subject) {
        // Screen the entire decoded subject while preserving the spelling of regular subjects.
        String normalized = Normalizer.normalize(subject, Normalizer.Form.NFKC);
        String unformatted = FORMAT_MARKS.matcher(normalized).replaceAll("");
        String plainDashes = DASH.matcher(unformatted).replaceAll("-");
        String text = SPACE.matcher(plainDashes).replaceAll(" ").trim();
        return AUTH_SUBJECT.matcher(text).find() || NUMERIC_SECRET.matcher(text).find();
    }

    private boolean containsPassword(String value) {
        if (password.length > 0) {
            for (int offset = 0; offset <= value.length() - password.length; offset++) {
                int i = 0;
                while (i < password.length && password[i] == value.charAt(offset + i)) i++;
                if (i == password.length) return true;
            }
        }
        return false;
    }

    @Override public void close() {
        Arrays.fill(password, '\0');
    }
}
