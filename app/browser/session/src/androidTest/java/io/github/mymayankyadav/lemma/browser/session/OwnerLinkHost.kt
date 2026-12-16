package io.github.mymayankyadav.lemma.browser.session

import java.net.URI

/** Only the test page's advertised origin changes. Both listeners always bind IPv4 loopback. */
internal enum class OwnerLinkHost(val hostname: String) {
    DEFAULT("127.0.0.1"),
    SITE_ACCESS("site-access.localhost"),
    HARD_SITES("a36-hard.localhost");

    fun address(port: Int, path: String): URI = URI("https", null, hostname, port, path, null, null)
}
