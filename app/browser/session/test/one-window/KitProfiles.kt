@file:Suppress("unused", "UNUSED_PARAMETER", "PackageDirectoryMismatch")
package org.lemma.browser.shell.profiles

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Binder

/** The Kit's one-use Binder and its answer to a host that asks how to start its window. */
object PersonalHandoff {
    const val ACTION = "org.lemma.browser.action.OPEN_PERSONAL"
    const val EXTRA = "org.lemma.browser.personalHandoff"
    var oneWindow = true

    class Source(val url: String) : Binder() { var read = false }
    class ReceivedPersonalOpen(val url: String) { fun complete(opened: Boolean) = Unit }

    fun receiveRequest(intent: Intent): ReceivedPersonalOpen? {
        val source = intent.extras?.getBinder(EXTRA) as? Source ?: return null
        return if (source.read) null else ReceivedPersonalOpen(source.url).also { source.read = true }
    }

    fun oneWindowFlags(context: Context, browser: ComponentName): Int? = if (!oneWindow) null else
        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP or
            Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_NO_USER_ACTION
}
