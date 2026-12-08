package org.lemma.browser.shell

import org.lemma.browser.shell.ask.AddressBarInput
import org.lemma.browser.shell.ask.AskProvider
import org.lemma.browser.shell.ask.addressBarInput
import java.net.URI

/** The existing B18a editable draft, with the owner's optional page link. */
object PersonalCompanionDraft {
    fun pageLink(address: String): URI? {
        val uri = runCatching { URI(address) }.getOrNull() ?: return null
        if (uri.scheme !in listOf("http", "https") || uri.host == null || uri.rawUserInfo != null ||
            uri.port == 0 || uri.port > 65535) return null
        return URI.create("${uri.scheme}://${uri.rawAuthority}${uri.rawPath.orEmpty()}")
    }

    fun claude(rawQuestion: String, address: URI?): URI? {
        val question = (addressBarInput(rawQuestion) as? AddressBarInput.Ask)?.question ?: return null
        val page = address?.let { pageLink(it.toASCIIString()) }
        val draft = if (page == null) question else "$question\n\nPage link\n${page.toASCIIString()}"
        return URI.create(AskProvider.CLAUDE.draft(draft))
    }
}
