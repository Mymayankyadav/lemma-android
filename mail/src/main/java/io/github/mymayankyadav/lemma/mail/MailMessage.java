package io.github.mymayankyadav.lemma.mail;

import java.time.Instant;

record MailMessage(Pointer pointer, String subject, Instant receivedAt) {
    record Pointer(String account, long uidValidity, long uid) {
        String key() {
            return "imsc:" + account + ":" + uidValidity + ":" + uid;
        }
    }
}
