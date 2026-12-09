package io.github.mymayankyadav.lemma;

import java.net.URI;
import java.net.URISyntaxException;

/** Validates the small part of ACTION_SEND used by the Ask Claude target. */
record AskShareIntent(String text, String imageUri) {
    static final String ACTION = "android.intent.action.SEND";
    private static final int MAX_TEXT_LENGTH = 8_000;

    static AskShareIntent parse(String action, String mimeType, Object text, String imageUri) {
        if (!ACTION.equals(action) || mimeType == null) return null;
        boolean imageType = mimeType.startsWith("image/") && mimeType.length() > "image/".length();
        if (!imageType && !"text/plain".equals(mimeType)) return null;
        if (text != null && !(text instanceof CharSequence)) return null;

        String plainText = text == null ? null : text.toString();
        if (plainText != null && plainText.isEmpty()) plainText = null;
        if (plainText != null && plainText.length() > MAX_TEXT_LENGTH) return null;
        if (imageUri == null) {
            return !imageType && plainText != null ? new AskShareIntent(plainText, null) : null;
        }

        try {
            URI uri = new URI(imageUri);
            if (!"content".equals(uri.getScheme()) || uri.getRawAuthority() == null) return null;
            return new AskShareIntent(plainText, imageUri);
        } catch (URISyntaxException invalid) {
            return null;
        }
    }
}
