package io.github.mymayankyadav.lemma.browser.mini;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

/** Canonical network URL for the guarded entry; owner consent remains bound to the original page. */
final class MiniDriveAddress {
    private MiniDriveAddress() {}

    static String forGuardedEntry(String selected) {
        if (selected == null) return null;
        try {
            URI page = new URI(selected);
            if (!"https".equals(page.getScheme()) || page.getHost() == null || page.getRawUserInfo() != null
                    || page.getPort() == 0 || page.getPort() < -1 || page.getPort() > 65535) return null;
            String authority = page.getHost().toLowerCase(Locale.ROOT);
            if (page.getPort() != -1 && page.getPort() != 443) authority += ":" + page.getPort();
            String path = page.getRawPath() == null ? "" : page.getRawPath();
            String query = page.getRawQuery() == null ? "" : "?" + page.getRawQuery();
            // Raw components preserve existing escapes. A fragment is not part of a network request.
            String target = new URI("https://" + authority + path + query).normalize().toASCIIString();
            if (target.length() > 4096 || target.chars().anyMatch(c -> c < '!' || c > '~' || c == '\\')) return null;
            return target;
        } catch (URISyntaxException | IllegalArgumentException invalid) {
            return null;
        }
    }
}
