package io.github.mymayankyadav.lemma.mail;

import jakarta.mail.MessagingException;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.internet.ContentType;
import jakarta.mail.internet.MimeUtility;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

record MailBody(String text, boolean html) {
    static final int MAX_TEXT_BYTES = 1024 * 1024;

    static MailBody read(Part root) throws MessagingException, IOException {
        Part part = textPart(root, 0);
        if (part == null) return new MailBody("(No text body)", false);
        ContentType type = new ContentType(part.getContentType());
        String name = type.getParameter("charset");
        Charset charset;
        try {
            charset = name == null ? StandardCharsets.US_ASCII : Charset.forName(MimeUtility.javaCharset(name));
        } catch (IllegalArgumentException unsupported) {
            charset = StandardCharsets.UTF_8;
        }
        try (InputStream stream = part.getInputStream()) {
            ByteArrayOutputStream text = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = stream.read(buffer, 0, Math.min(buffer.length, MAX_TEXT_BYTES + 1 - text.size()))) != -1) {
                ImapReadClient.checkRunning();
                if (text.size() + count > MAX_TEXT_BYTES) throw new IOException("Message text is too large to preview");
                text.write(buffer, 0, count);
            }
            return new MailBody(new String(text.toByteArray(), charset), type.match("text/html"));
        }
    }

    /** Angus exposes multipart structure and opens the selected section when its stream is read. */
    private static Part textPart(Part part, int depth) throws MessagingException, IOException {
        if (depth > 10 || Part.ATTACHMENT.equalsIgnoreCase(part.getDisposition()) || part.getFileName() != null) {
            return null;
        }
        if (part.isMimeType("text/plain") || part.isMimeType("text/html")) return part;
        if (part.isMimeType("multipart/*") && part.getContent() instanceof Multipart parts) {
            Part fallback = null;
            for (int i = 0; i < parts.getCount(); i++) {
                Part candidate = textPart(parts.getBodyPart(i), depth + 1);
                if (candidate == null) continue;
                if (candidate.isMimeType("text/plain")) return candidate;
                if (fallback == null) fallback = candidate;
            }
            return fallback;
        }
        return null;
    }
}
