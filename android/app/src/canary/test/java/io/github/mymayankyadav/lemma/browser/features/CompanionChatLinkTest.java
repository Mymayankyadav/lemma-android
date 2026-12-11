package io.github.mymayankyadav.lemma.browser.features;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import org.junit.Test;
import static org.junit.Assert.*;

public final class CompanionChatLinkTest {
    @Test public void promptRoundTripsAsOneQueryValue() throws Exception {
        String prompt = "Look up déjà vu & details=x+y;100% #1? / धुन 🌙 e\u0301\nnext";
        var uri = CompanionChatLink.forPrompt(prompt);
        assertEquals("https", uri.getScheme());
        assertEquals("claude.ai", uri.getRawAuthority());
        assertEquals("/new", uri.getRawPath());
        assertNull(uri.getFragment());
        String raw = uri.getRawQuery();
        assertTrue(raw.startsWith("q="));
        assertFalse(raw.contains("&"));
        assertFalse(raw.contains(";"));
        assertFalse(raw.contains("+"));
        assertEquals(prompt, URLDecoder.decode(raw.substring(2), StandardCharsets.UTF_8.name()));
        assertEquals(uri.toString(), uri.toASCIIString());
    }
}
