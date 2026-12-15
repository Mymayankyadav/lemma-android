package io.github.mymayankyadav.lemma.browser;

import android.content.Intent;
import java.util.Objects;

public final class BrowserIntentTest {
    public static void main(String[] args) {
        assertEquals(false, BrowserIntent.parse(Intent.ACTION_MAIN, null).standalone());
        assertEquals(true, BrowserIntent.parse(Intent.ACTION_VIEW, "https://example.org/").standalone());
        assertEquals(null, BrowserIntent.parse("org.lemma.browser.action.OPEN_PERSONAL", "https://example.org/"));
        assertEquals(null, BrowserIntent.parse("org.lemma.browser.action.OPEN_PERSONAL", null));
        assertEquals(new BrowserIntent(null), BrowserIntent.parse(Intent.ACTION_MAIN, null));
        assertEquals(new BrowserIntent("http://example.org/"),
            BrowserIntent.parse(Intent.ACTION_VIEW, "http://example.org/"));
        assertEquals(new BrowserIntent("https://example.org/a%2Fb?first=%20#section"),
            BrowserIntent.parse(Intent.ACTION_VIEW, "HTTPS://example.org/a%2Fb?first=%20#section"));
        assertEquals(new BrowserIntent("https://example.org/caf%C3%A9"),
            BrowserIntent.parse(Intent.ACTION_VIEW, "https://example.org/café"));
        assertEquals(new BrowserIntent("https://example.org/cafe%CC%81?search=%E2%84%AB#%F0%9F%92%A1"),
            BrowserIntent.parse(Intent.ACTION_VIEW, "https://example.org/cafe\u0301?search=\u212B#💡"));
        assertEquals(new BrowserIntent("https://xn--bcher-kva.de:8443/a%2Fb?x=1#note"),
            BrowserIntent.parse(Intent.ACTION_VIEW, "https://bücher.de:8443/a%2Fb?x=1#note", host -> {
                assertEquals("bücher.de", host);
                return "xn--bcher-kva.de";
            }));
        assertEquals(null, BrowserIntent.parse(Intent.ACTION_VIEW, "https://bücher.de:invalid/",
            host -> "xn--bcher-kva.de"));
        assertEquals(new BrowserIntent("http://[::1]:8080/"),
            BrowserIntent.parse(Intent.ACTION_VIEW, "http://[::1]:8080/"));

        for (String value : new String[] {
            null, "", "example.org", "//example.org", "https:/missing-host", "https://bad host/",
            "https://person@example.org/", "https://person@bücher.de/",
            "http://example.org:65536/", "http://example.org:-1/",
            "https://example.org/with space", "https://example.org/\nother", "https://example.org/%zz",
            "https://example.org/\uD800",
            "javascript:alert(1)", "content://example.org/", "file:///example.org/", "intent://example.org/",
            "ftp://example.org/", "io.github.mymayankyadav.lemma://auth/callback"
        }) {
            assertEquals(null, BrowserIntent.parse(Intent.ACTION_VIEW, value));
        }
        assertEquals(null, BrowserIntent.parse(Intent.ACTION_MAIN, "https://example.org/"));
        assertEquals(null, BrowserIntent.parse(Intent.ACTION_SEND, "https://example.org/"));
        assertEquals(null, BrowserIntent.parse(null, "https://example.org/"));

        System.out.println("Browser intent tests passed");
    }

    private static void assertEquals(Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError("Expected " + expected + " and received " + actual);
        }
    }
}
