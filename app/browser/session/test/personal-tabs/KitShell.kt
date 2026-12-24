@file:Suppress("PackageDirectoryMismatch", "UNUSED_PARAMETER")
package org.lemma.browser.shell

import android.content.Context
import java.io.File
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.MediaSession
import org.mozilla.geckoview.WebExtension

/** The tab list on disk, the shell and the media observer. The registry, tab model and visit recorder are real. */
internal class PersonalTabStore(private val file: File?, private val startPage: String) {
    fun load(): TabSnapshot? = null
    fun save(before: TabSnapshot, after: TabSnapshot) {}
    fun addressFor(location: String): String? = location.takeIf { it != startPage && webAddress(it) != null }

    companion object { fun personal(context: Context, startPage: String) = PersonalTabStore(null, startPage) }
}

class ManualTabView {
    data class PersonalSearchTab(val address: String, val title: String)
    fun selectSharedTab(id: String) = false
    fun refreshSharedTabs() {}

    companion object {
        internal fun pendingHostAddress(id: String): String? = null
        internal fun takePendingHostAddress(id: String): String? = null
        internal fun searchableAddress(address: String?): String? = address
        internal fun appendHostTab(tabs: ManualTabs, store: PersonalTabStore, target: String, background: Boolean) = false
    }
}

internal fun ManualTabs.personalSearchTabs(privateMode: Boolean): List<ManualTab> = snapshot.tabs

internal class TabInlineVideo : AutoCloseable {
    override fun close() {}
    companion object { fun bind(session: GeckoSession, extension: WebExtension) = TabInlineVideo() }
}

internal class PersonalInlineMedia(runtime: GeckoRuntime) {
    val ready = java.util.concurrent.CompletableFuture.completedFuture(Unit)
    fun observe(session: GeckoSession, location: String, report: (Boolean?) -> Unit) = Document()
    class Document : AutoCloseable {
        fun locationChanged(location: String?) {}
        fun navigationStarted(location: String) {}
        fun pageStopped(location: String?, success: Boolean) {}
        override fun close() {}
    }
}
