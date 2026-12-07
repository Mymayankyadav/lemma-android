package io.github.mymayankyadav.lemma.browser.session

import org.lemma.browser.rules.Origin
import java.net.URI
import java.util.Locale

/** Admission of the owner's selected page does not grant the Kit permission to read or act on it. */
internal object SessionPage {
    fun origin(uri: URI): Origin? {
        if (uri.scheme != "https" || uri.rawUserInfo != null) return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        val port = if (uri.port == -1 || uri.port == 443) "" else ":${uri.port}"
        return Origin.parse("https://$host$port")
    }
}
