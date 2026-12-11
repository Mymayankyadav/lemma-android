package io.github.mymayankyadav.lemma.browser.features;

import java.io.UnsupportedEncodingException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

final class CompanionChatLink {
    private CompanionChatLink() {}

    static URI forPrompt(String prompt) {
        try {
            URI endpoint = new URI("https", "claude.ai", "/new", "q=", null);
            // URI quotes a whole query. Encode its sole value separately so '&' and '+' stay literal.
            String value = URLEncoder.encode(prompt, StandardCharsets.UTF_8.name()).replace("+", "%20");
            return URI.create(endpoint.toASCIIString() + value);
        } catch (URISyntaxException | UnsupportedEncodingException invalidConstant) {
            throw new IllegalStateException(invalidConstant);
        }
    }
}
