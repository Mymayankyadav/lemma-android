@file:Suppress("PackageDirectoryMismatch", "UNUSED_PARAMETER")
package org.lemma.browser.shell.history

import android.content.Context
import org.lemma.browser.shell.features.geckoWebAddress

/** Records what the Kit's own [HistoryVisits] asks it to write. */
class HistoryStore {
    fun visit(address: String, title: String, failed: () -> Unit): String { visits += address; return "${visits.size}" }
    fun title(id: String, title: String) {}

    companion object {
        val visits = mutableListOf<String>()
        fun personal(context: Context) = HistoryStore()
    }
}

internal fun historyAddress(address: String): String? = geckoWebAddress(address)?.toASCIIString()?.takeIf { it.length <= 8192 }
