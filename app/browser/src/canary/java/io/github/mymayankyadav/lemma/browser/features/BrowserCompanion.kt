package io.github.mymayankyadav.lemma.browser.features

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.net.Uri
import android.widget.Toast
import io.github.mymayankyadav.lemma.browser.BrowserActivity
import org.lemma.browser.agent.watch.WatchPolicy
import org.lemma.browser.shell.companion.CompanionBrowser
import org.lemma.browser.shell.companion.CompanionDefault
import org.lemma.browser.shell.companion.CompanionHost
import org.lemma.browser.shell.companion.CompanionTab
import org.lemma.browser.shell.companion.companionTabs
import org.lemma.browser.shell.settings.AskSharing
import org.lemma.browser.shell.settings.BrowserPreferences

internal fun installCompanion(c: BrowserFeatureContext): AutoCloseable {
    val preferences = c.shell.browserPreferences
    val relay = CompanionRelay.forPersonal(c)
    // A34: Ask hands the question to Claude on the device when the relay cannot send, so it is never a dead end.
    val transport = HandOffTransport(relay, CompanionRelay.availability(c), onAttachUnavailable = { message ->
        Handler(Looper.getMainLooper()).post { Toast.makeText(c.activity, message, Toast.LENGTH_LONG).show() }
    })
    val host = CompanionHost(
        transport = transport,
        driveTasks = (c.activity as? BrowserActivity)?.driveController?.companion(),
        watchPolicy = relay?.watchPolicy ?: WatchPolicy { _, _ -> false },
        watchAudit = relay?.watchAudit,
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
        openChat = { prompt -> c.openChat(transport.promptFor(prompt) ?: prompt) },
        makeCard = { tab, text -> LemmaCaptures.makeCard(c.activity, text, tab.address, c.sourceTitle(tab)) },
        saveToNotes = { tab, text ->
            if (!LemmaCaptures.saveToNotes(c.activity, text, tab.address, c.sourceTitle(tab))) {
                Toast.makeText(c.activity, "Could not save to notes.", Toast.LENGTH_SHORT).show()
            }
        },
    )
    return CompanionBrowser.mountExisting(c.activity, c.shell, host)
}

private const val CLAUDE_PACKAGE = "com.anthropic.claude"

private fun BrowserFeatureContext.openChat(prompt: String): Boolean {
    val browser = activity as? BrowserActivity ?: return false
    if (browser.companionPage(this) == null) return false
    val link = Uri.parse(CompanionChatLink.forPrompt(prompt).toASCIIString())
    fun view() = Intent(Intent.ACTION_VIEW, link).addCategory(Intent.CATEGORY_BROWSABLE)
    // A34: the Claude app first, so the question opens there; any other app that opens the link next.
    for (intent in listOf(view().setPackage(CLAUDE_PACKAGE), view())) {
        try {
            activity.startActivity(intent)
            return true
        } catch (_: RuntimeException) {
        }
    }
    return false
}

private fun BrowserFeatureContext.sourceTitle(tab: CompanionTab): String {
    if (tab.title.isNotBlank()) return tab.title
    val live = personalTabs?.knownPage(tab.id)
    if (live != null && live.address == tab.address && live.title.isNotBlank()) return live.title
    return shell.personalSearchTabs().singleOrNull { it.address == tab.address }?.title.orEmpty()
}
