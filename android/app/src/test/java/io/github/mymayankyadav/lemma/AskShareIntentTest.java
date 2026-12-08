package io.github.mymayankyadav.lemma;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public final class AskShareIntentTest {
    private static final String SEND = "android.intent.action.SEND";
    private static final String IMAGE = "content://example.test.share/picture.jpeg";

    @Test public void acceptsTextAndPreservesLiteralContent() {
        String text = " <b>Plain text</b>\nShared link: https://example.test/path?a=1&b=2 ";
        assertEquals(new AskShareIntent(text, null), AskShareIntent.parse(SEND, "text/plain", new StringBuilder(text), null));
    }

    @Test public void acceptsImageWithoutInventingCaption() {
        assertEquals(new AskShareIntent(null, IMAGE), AskShareIntent.parse(SEND, "image/jpeg", null, IMAGE));
        assertEquals(new AskShareIntent(null, IMAGE), AskShareIntent.parse(SEND, "image/*", "", IMAGE));
    }

    @Test public void keepsBothTextAndImageFromMixedShares() {
        AskShareIntent expected = new AskShareIntent("Look at this", IMAGE);
        assertEquals(expected, AskShareIntent.parse(SEND, "image/png", expected.text(), IMAGE));
        assertEquals(expected, AskShareIntent.parse(SEND, "text/plain", expected.text(), IMAGE));
    }

    @Test public void refusesUnsupportedTypesAndActionsEvenWhenExplicitlyInvoked() {
        assertNull(AskShareIntent.parse(SEND, "application/pdf", "Question", IMAGE));
        assertNull(AskShareIntent.parse(SEND, "text/html", "<b>Question</b>", null));
        assertNull(AskShareIntent.parse(SEND, "*/*", "Question", IMAGE));
        assertNull(AskShareIntent.parse("android.intent.action.SEND_MULTIPLE", "image/jpeg", null, IMAGE));
    }

    @Test public void refusesEmptyOrMalformedPayloadWithoutUsingPartOfIt() {
        assertNull(AskShareIntent.parse(SEND, "image/jpeg", "The image is missing", null));
        assertNull(AskShareIntent.parse(SEND, "text/plain", "", null));
        assertNull(AskShareIntent.parse(SEND, "text/plain", 1, null));
        assertNull(AskShareIntent.parse(SEND, "text/plain", "Question", "file:///sdcard/private.jpg"));
        assertNull(AskShareIntent.parse(SEND, "image/jpeg", "Question", "https://example.test/image.jpg"));
        assertNull(AskShareIntent.parse(SEND, "image/jpeg", "Question", "content:/without-provider"));
    }

    @Test public void obeysTheCaptureTextLimitWithoutTruncatingTheDraft() {
        String text = "x".repeat(8_000);
        assertEquals(text, AskShareIntent.parse(SEND, "text/plain", text, null).text());
        assertNull(AskShareIntent.parse(SEND, "text/plain", text + "x", IMAGE));
    }
}
