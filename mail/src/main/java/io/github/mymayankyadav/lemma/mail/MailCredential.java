package io.github.mymayankyadav.lemma.mail;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.regex.Pattern;

final class MailCredential implements AutoCloseable {
    private static final Pattern FORMAT_MARKS = Pattern.compile("\\p{Cf}");
    private static final Pattern DASH = Pattern.compile("\\p{Pd}");
    private static final Pattern SPACE = Pattern.compile("[\\s\\p{Z}\\p{Cc}]+");
    private static final String NUMERIC_CODE = "(?:\\p{Nd}[ -]*){4,8}";
    // Codes may be numeric, alphabetic or recovery phrases. Do not guess a secret's grammar or
    // require a known issuer/label: ambiguous code subjects are intentionally kept off the index.
    private static final Pattern AUTH_SUBJECT = Pattern.compile(
        "\\bo[. _-]*t[. _-]*p(?=\\b|\\p{Nd}|_)"
        + "|\\b(?:codes?|pass[ -]?codes?|passwords?|pin|cvv|[2m]fa|magic[ -]link"
        + "|(?:one[ -]?time|verification|confirmation|authentication|security|access|log[ -]?in|sign[ -]?in"
        + "|two[ -]?factor)[ -]+(?:codes?|numbers?|tokens?|pin)"
        + "|use [\\p{Nd} -]{4,20} to (?:continue|sign[ -]?in|log[ -]?in))\\b"
        + "|\\b(?:verify|authenticate|sign[ -]?(?:in|up)|log[ -]?in"
        + "|confirm (?:your )?(?:email|account|identity|phone))\\b"
        + "|ओटीपी|पासवर्ड|सत्यापन कोड|पिन|सीवीवी", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern CODE_ONLY = Pattern.compile(NUMERIC_CODE + "[.!]?");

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
        return AUTH_SUBJECT.matcher(text).find() || CODE_ONLY.matcher(text).matches();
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
