@file:Suppress("unused", "UNUSED_PARAMETER", "ClassName")
package io.github.mymayankyadav.lemma.browser

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import java.util.function.BooleanSupplier
import java.util.function.Consumer
import org.lemma.browser.shell.PrivateWindowActivity
import org.lemma.browser.shell.profiles.PersonalHandoff

class R { class bool { companion object { const val lemma_browser_enabled = 1 } } }
class BuildConfig { companion object { const val NEW_TABS_PRIVATE = false } }
class BrowserSearch {
    companion object {
        @JvmStatic fun openAskHandoff(context: Context, text: String?, jpeg: ByteArray?, current: BooleanSupplier?,
            delivered: Consumer<Boolean>?) = Unit
    }
}

/**
 * Stands in for the browser window. one-window.test.mjs holds the installed BrowserActivity to the same steps: which
 * request it takes, what it accepts from it, and when it reports that it is open or closed.
 */
class BrowserActivity : Activity() {
    val done = mutableListOf<String>()
    private val thisWindow = object : BrowserWindows.Window {
        override val context get() = this@BrowserActivity
        override val task get() = taskId
        override val first get() = isTaskRoot
        override val inBrowserTask get() = isTaskRoot || phone.taskOf(this@BrowserActivity)?.records?.first()?.type in
            setOf(MainActivity::class.java, BrowserActivity::class.java, PrivateWindowActivity::class.java)
        override fun start(intent: Intent) = startActivity(intent)
        override fun close() = finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val request = BrowserWindows.created(thisWindow, intent, rebuilt = savedInstanceState != null) ?: return
        if (!carryOut(request, fresh = savedInstanceState == null)) finish()
    }

    override fun onNewIntent(intent: Intent) { carryOut(BrowserWindows.startedAgain(intent), fresh = true) }

    private fun carryOut(request: Intent, fresh: Boolean): Boolean {
        if (request.action == PersonalHandoff.ACTION) {
            val transfer = PersonalHandoffReceiver.take(request) ?: return false
            transfer.select(SystemClock.elapsedRealtime()) { done(it.url) }
        } else {
            val launch = BrowserIntent.parse(request.action, request.dataString) ?: return false
            if (!fresh) return true
            val address = launch.address() ?: BrowserLinks.takeOwn(SystemClock.elapsedRealtime())
            if (address != null) done(address)
            request.getStringExtra(HOST_REQUEST)?.takeIf(waiting::remove)?.let(::done)
            BrowserEntry.accessRequest(request)?.let { done(it.toString()) }
        }
        return true
    }

    private fun done(what: String) = true.also { done += what; all += what }

    override fun finish() {
        BrowserWindows.closed(thisWindow)
        super.finish()
    }

    override fun onDestroy() = BrowserWindows.closed(thisWindow)

    companion object {
        const val HOST_REQUEST = "io.github.mymayankyadav.lemma.browser.HOST_REQUEST"
        /** Requests of the workspace that wait in this process, as in BrowserSearch. */
        val waiting = mutableSetOf<String>()
        /** What every window of a test carried out, in order. */
        val all = mutableListOf<String>()
    }
}

/** The Android task model for the workspace. The Java intake tests check the real entrance and its grants. */
class MainActivity : Activity() {
    val received = mutableListOf<String>()
    private val forward = Consumer<Intent> {
        it.flags = Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP
        startActivity(it)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val owner = phone.owner
        if (owner != null && owner.taskId >= 0 && !(isTaskRoot && owner.taskId == taskId)) {
            finish()
            if (savedInstanceState == null && intent.getStringExtra(DOOR) != null) owner.forward.accept(intent)
            return
        }
        phone.owner = this
        BrowserEntry.workspaceOpened(forward)
        if (savedInstanceState == null) onNewIntent(intent)
    }

    override fun onNewIntent(intent: Intent) { intent.getStringExtra(DOOR)?.let(received::add) }

    override fun onDestroy() {
        if (phone.owner === this) phone.owner = null
        BrowserEntry.workspaceClosed(forward)
    }

    companion object {
        const val DOOR = "test:checked-request"
        fun open(from: Activity, request: Intent) {
            val owner = from.phone.owner
            request.component = ComponentName(from, MainActivity::class.java)
            if (owner != null) owner.forward.accept(request)
            else if (!BrowserEntry.fromBrowser(request)) {
                from.startActivity(request.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            }
        }
    }
}

class LemmaEntrance : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        if (savedInstanceState == null) MainActivity.open(this,
            Intent(intent.action, intent.data).putExtra(MainActivity.DOOR, intent.getStringExtra(MainActivity.DOOR)))
        finish()
    }
}
