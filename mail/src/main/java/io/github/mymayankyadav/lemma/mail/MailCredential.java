package io.github.mymayankyadav.lemma.mail;

import java.util.Arrays;

final class MailCredential implements AutoCloseable {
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
        if (containsPassword(subject) || containsPassword(clean)) return "(Redacted subject)";
        int codePoints = clean.codePointCount(0, clean.length());
        return codePoints <= 240 ? clean : clean.substring(0, clean.offsetByCodePoints(0, 240));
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
