package io.github.mymayankyadav.lemma.browser;

import android.content.Intent;
import android.icu.text.IDNA;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.function.UnaryOperator;

/** The public browser entry accepts only launcher starts and absolute web addresses. */
record BrowserIntent(String address) {
    private static final String HEX = "0123456789ABCDEF";

    /** A validated public VIEW is standalone. Internal mini and search transfers use MAIN. */
    boolean standalone() {
        return address != null;
    }

    static BrowserIntent parse(String action, String data) {
        return parse(action, data, BrowserIntent::platformAsciiHost);
    }

    static BrowserIntent parse(String action, String data, UnaryOperator<String> toAsciiHost) {
        if (Intent.ACTION_MAIN.equals(action) && data == null) return new BrowserIntent(null);
        if (!Intent.ACTION_VIEW.equals(action)) return null;

        String address = webAddress(data, toAsciiHost);
        return address == null ? null : new BrowserIntent(address);
    }

    static String webAddress(String data) {
        return webAddress(data, BrowserIntent::platformAsciiHost);
    }

    private static String webAddress(String data, UnaryOperator<String> toAsciiHost) {
        if (data == null) return null;
        try {
            URI uri = new URI(data);
            String scheme = uri.getScheme();
            if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) return null;
            uri = withAsciiHost(uri, toAsciiHost);
            if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getPort() > 65535) return null;
            return scheme.toLowerCase(Locale.ROOT) + percentEncodeUnicode(uri.toString().substring(scheme.length()));
        } catch (URISyntaxException | CharacterCodingException | IllegalArgumentException invalid) {
            return null;
        }
    }

    private static String percentEncodeUnicode(String value) throws CharacterCodingException {
        // URI.toASCIIString would normalize Unicode path and query data before escaping it.
        var utf8 = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(value));
        StringBuilder ascii = new StringBuilder(utf8.remaining());
        while (utf8.hasRemaining()) {
            int octet = Byte.toUnsignedInt(utf8.get());
            if (octet < 128) ascii.append((char) octet);
            else ascii.append('%').append(HEX.charAt(octet >>> 4)).append(HEX.charAt(octet & 15));
        }
        return ascii.toString();
    }

    private static URI withAsciiHost(URI uri, UnaryOperator<String> toAsciiHost) throws URISyntaxException {
        String authority = uri.getRawAuthority();
        if (uri.getHost() != null || authority == null || authority.indexOf('@') >= 0
                || authority.chars().allMatch(character -> character <= 127)) return uri;

        int port = authority.lastIndexOf(':');
        String host = port < 0 ? authority : authority.substring(0, port);
        String ascii = toAsciiHost.apply(host);
        String prefix = uri.getScheme() + "://";
        return new URI(prefix + ascii + uri.toString().substring(prefix.length() + host.length()));
    }

    private static String platformAsciiHost(String host) {
        IDNA.Info info = new IDNA.Info();
        IDNA idna = IDNA.getUTS46Instance(IDNA.NONTRANSITIONAL_TO_ASCII | IDNA.USE_STD3_RULES
            | IDNA.CHECK_BIDI | IDNA.CHECK_CONTEXTJ);
        StringBuilder ascii = new StringBuilder();
        idna.nameToASCII(host, ascii, info);
        if (info.hasErrors()) throw new IllegalArgumentException("Invalid international hostname");
        return ascii.toString();
    }
}
