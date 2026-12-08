package io.github.mymayankyadav.lemma;

import java.nio.charset.StandardCharsets;

/** The launcher action and route shared with the core Lemma bar. */
final class LemmaSearchShortcut {
    static final String ACTION = "io.github.mymayankyadav.lemma.action.SEARCH_LEMMA";
    static final String QUERY = "io.github.mymayankyadav.lemma.extra.LEMMA_BAR_QUERY";
    private static final int MAX_QUERY_LENGTH = 512;
    private static final String HEX = "0123456789ABCDEF";

    private LemmaSearchShortcut() {}

    static String route(String query) {
        StringBuilder route = new StringBuilder("/?lemmaBar=");
        if (query == null || query.length() > MAX_QUERY_LENGTH) return route.toString();

        for (byte value : query.getBytes(StandardCharsets.UTF_8)) {
            int octet = Byte.toUnsignedInt(value);
            if ((octet >= 'A' && octet <= 'Z') || (octet >= 'a' && octet <= 'z')
                    || (octet >= '0' && octet <= '9') || octet == '-' || octet == '.'
                    || octet == '_' || octet == '~') {
                route.append((char) octet);
            } else {
                route.append('%').append(HEX.charAt(octet >>> 4)).append(HEX.charAt(octet & 15));
            }
        }
        return route.toString();
    }
}
