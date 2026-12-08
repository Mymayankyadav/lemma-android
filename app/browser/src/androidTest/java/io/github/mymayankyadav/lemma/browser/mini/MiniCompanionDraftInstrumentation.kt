package io.github.mymayankyadav.lemma.browser.mini

import android.app.Activity
import android.app.AlertDialog
import android.app.Instrumentation
import android.content.Intent
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import io.github.mymayankyadav.lemma.browser.BrowserEntryInstrumentation
import io.github.mymayankyadav.lemma.browser.R
import org.mozilla.geckoview.GeckoView
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Exercises the real mounted Companion up to the outgoing external draft Intent. */
internal object MiniCompanionDraftInstrumentation {
    private const val question = "What does this reference explain?"

    fun run(instrumentation: Instrumentation, activity: MiniBrowserHostInstrumentation.FixtureActivity,
            adapter: MiniBrowserKit, controller: Any) {
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            thread(isDaemon = true, name = "a24-companion-draft-page") { BrowserEntryInstrumentation.serveFixture(server) }
            val address = "http://127.0.0.1:${server.localPort}/companion"
            val requests = LinkedBlockingQueue<Intent>()
            val monitor = object : Instrumentation.ActivityMonitor() {
                override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                    if (intent.action != Intent.ACTION_CHOOSER) return null
                    @Suppress("DEPRECATION")
                    val child = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return null
                    if (child.data?.host != "claude.ai") return null
                    requests.add(child)
                    return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
                }
            }
            instrumentation.addMonitor(monitor)
            try {
                val tab = ui(instrumentation) { checkNotNull(adapter.open("$address?session=fixture#section", MiniBrowserKit.Mode.FLOAT)) }
                await(instrumentation, "The Personal draft page did not render") {
                    val current = B39.call(controller, "getSnapshot") ?: return@await null
                    val title = PersonalBrowserSession.registry(activity).knownPage(tab)?.title
                    true.takeIf { title == "Browser entry test" && B39.call(current, "getPageVisible") == true }
                }
                tap(instrumentation, ui(instrumentation) { field(adapter.view(), "askButton") as View })
                val launch = await(instrumentation, "The mounted Companion does not offer a question draft") {
                    find(adapter.view()) { view ->
                        (view as? Button)?.takeIf { it.text == activity.getString(R.string.mini_companion_draft) }
                    }
                }
                check(requests.isEmpty())

                fun review(): AlertDialog {
                    tap(instrumentation, launch)
                    return await(instrumentation, "The question draft did not open for owner review") {
                        dialog(adapter)?.takeIf { it.window?.decorView?.hasWindowFocus() == true }
                    }
                }

                val canceled = review()
                ui(instrumentation) { stage(canceled, includeLink = true) }
                check(requests.isEmpty()) { "Staging a question or link opened the external app" }
                tap(instrumentation, ui(instrumentation) { canceled.getButton(AlertDialog.BUTTON_NEGATIVE) })
                await(instrumentation, "Cancel did not dismiss the question review") { true.takeIf { dialog(adapter) == null } }
                check(requests.isEmpty()) { "Cancel opened the external app" }

                val approved = review()
                ui(instrumentation) { stage(approved, includeLink = true) }
                check(requests.isEmpty())
                tap(instrumentation, ui(instrumentation) { approved.getButton(AlertDialog.BUTTON_POSITIVE) })
                val intent = checkNotNull(requests.poll(5, TimeUnit.SECONDS)) { "The owner tap did not launch an editable Claude draft" }
                val url = checkNotNull(intent.data)
                check(intent.action == Intent.ACTION_VIEW && intent.hasCategory(Intent.CATEGORY_BROWSABLE))
                check(url.scheme == "https" && url.host == "claude.ai" && url.path == "/new")
                check(url.getQueryParameter("q") == "$question\n\nPage link\n$address") {
                    "The draft missed the approved question/link or included a query or fragment"
                }
                await(instrumentation, "The successful hand-off did not dismiss review") { true.takeIf { dialog(adapter) == null } }

                val stale = review()
                ui(instrumentation) {
                    stage(stale, includeLink = true)
                    val gecko = B39.call(adapter.view(), "getGeckoView") as GeckoView
                    checkNotNull(gecko.session).loadUri("$address/next")
                }
                await(instrumentation, "Navigation did not cancel the review for the previous page") {
                    true.takeIf { dialog(adapter) == null }
                }
                check(requests.isEmpty()) { "Navigation shared the previous unconfirmed draft" }
            } finally {
                instrumentation.removeMonitor(monitor)
                ui(instrumentation) { adapter.closeBrowser() }
            }
        }
    }

    private fun dialog(adapter: MiniBrowserKit): AlertDialog? {
        val watch = field(adapter, "watch") ?: return null
        val panel = field(watch, "companion") ?: return null
        return field(panel, "draftDialog") as? AlertDialog
    }

    private fun stage(dialog: AlertDialog, includeLink: Boolean) {
        val root = checkNotNull(dialog.window?.decorView)
        val link = checkNotNull(find(root) { it as? CheckBox })
        check(!link.isChecked) { "The page link was selected before the owner opted in" }
        link.isChecked = includeLink
        checkNotNull(find(root) { it as? EditText }).setText(question)
    }

    private fun field(target: Any, name: String): Any? = target.javaClass.getDeclaredField(name).let {
        it.isAccessible = true
        it.get(target)
    }

    private fun <T : View> find(root: View, match: (View) -> T?): T? {
        if (!root.isShown) return null
        match(root)?.let { return it }
        if (root is ViewGroup) for (index in 0 until root.childCount) {
            find(root.getChildAt(index), match)?.let { return it }
        }
        return null
    }

    private fun tap(instrumentation: Instrumentation, view: View) {
        val center = ui(instrumentation) {
            val location = IntArray(2)
            view.getLocationOnScreen(location)
            floatArrayOf(location[0] + view.width / 2f, location[1] + view.height / 2f)
        }
        val down = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, center[0], center[1], 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
        }
    }

    private fun <T : Any> await(instrumentation: Instrumentation, failure: String, value: () -> T?): T {
        val until = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < until) {
            ui(instrumentation, value)?.let { return it }
            SystemClock.sleep(50)
        }
        error(failure)
    }

    private fun <T> ui(instrumentation: Instrumentation, value: () -> T): T {
        val result = AtomicReference<T>()
        instrumentation.runOnMainSync { result.set(value()) }
        return result.get()
    }
}
