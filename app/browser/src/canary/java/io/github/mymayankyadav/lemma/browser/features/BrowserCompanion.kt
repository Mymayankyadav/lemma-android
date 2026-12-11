package io.github.mymayankyadav.lemma.browser.features

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import org.lemma.browser.shell.companion.CompanionBrowser
import org.lemma.browser.shell.companion.CompanionDefault
import org.lemma.browser.shell.companion.CompanionHost
import org.lemma.browser.shell.companion.CompanionTab
import org.lemma.browser.shell.companion.companionTabs
import org.lemma.browser.shell.settings.AskSharing
import org.lemma.browser.shell.settings.BrowserPreferences

internal fun installCompanion(c: BrowserFeatureContext): AutoCloseable {
    val preferences = c.shell.browserPreferences
    val host = CompanionHost(
        transport = CompanionRelay.forPersonal(c),
        contextDefault = {
            when (preferences[BrowserPreferences.AskShares]) {
                AskSharing.NOTHING -> CompanionDefault.NOTHING
                AskSharing.SELECTION -> CompanionDefault.SELECTION
                AskSharing.VISIBLE_TEXT -> CompanionDefault.VISIBLE_TEXT
                AskSharing.PAGE_MAP -> CompanionDefault.PAGE_MAP
            }
        },
        personalTabs = c.personalTabs?.let { it::companionTabs },
        selectPersonalTab = c.personalTabs?.let { c.shell::selectSharedTab },
        pickFile = c.pickFile,
        openChat = c::openChat,
        makeCard = { tab, text -> LemmaCaptures.makeCard(c.activity, text, tab.address, c.sourceTitle(tab)) },
        saveToNotes = { tab, text ->
            if (!LemmaCaptures.saveToNotes(c.activity, text, tab.address, c.sourceTitle(tab))) {
                Toast.makeText(c.activity, "Could not save to notes.", Toast.LENGTH_SHORT).show()
            }
        },
    )
    return CompanionBrowser.mountExisting(c.activity, c.shell, host)
}

private fun BrowserFeatureContext.openChat(prompt: String): Boolean {
    if (activity.companionPage(this) == null) return false
    val link = Uri.parse(CompanionChatLink.forPrompt(prompt).toASCIIString())
    val intent = Intent(Intent.ACTION_VIEW, link).addCategory(Intent.CATEGORY_BROWSABLE)
    return try {
        activity.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
}

private fun BrowserFeatureContext.sourceTitle(tab: CompanionTab): String {
    if (tab.title.isNotBlank()) return tab.title
    val live = personalTabs?.knownPage(tab.id)
    if (live != null && live.address == tab.address && live.title.isNotBlank()) return live.title
    return shell.personalSearchTabs().singleOrNull { it.address == tab.address }?.title.orEmpty()
}
