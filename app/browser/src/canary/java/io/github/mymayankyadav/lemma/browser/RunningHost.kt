package io.github.mymayankyadav.lemma.browser

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.PixelCopy
import android.view.WindowManager
import io.github.mymayankyadav.lemma.browser.features.LemmaCaptures
import io.github.mymayankyadav.lemma.browser.mini.MiniBrowserLayer
import io.github.mymayankyadav.lemma.browser.mini.PersonalBrowserSession
import org.json.JSONObject
import org.lemma.browser.shell.ManualTabView
import org.lemma.browser.shell.PrivateTabsActivity
import org.lemma.browser.shell.PrivateWindowActivity
import org.lemma.browser.shell.TabPreferences
import java.util.function.Consumer

/** All transitions use the existing two browser holders. The workspace never opens a new page for a return. */
object RunningHost {
    private const val SAVED = "lemma.running.personal"
    private const val TICKET = "lemma.running.window"
    private const val ALIVE = "lemma.running.lifetime"
    private const val LOCKED = "lemma.running.locked"
    private val main = Handler(Looper.getMainLooper())
    private var requested: String? = null
    private var lifetime: IBinder? = null
    private var death: IBinder.DeathRecipient? = null
    private var image: Bitmap? = null
    private var captureNumber = 0

    @JvmStatic fun install() {
        RunningHooks.install { activity ->
            if (activity !is PrivateWindowActivity || !RunningHooks.enabled(activity)) false
            else bringForward(activity, privateWindow = true)
        }
    }

    private fun windowIntent(activity: Activity) = Intent(activity, PrivateWindowActivity::class.java)
        .setAction("org.lemma.browser.shell.SHOW_PRIVATE_WINDOW")
        .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        .addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)

    private fun bringForward(activity: Activity, privateWindow: Boolean = false): Boolean = try {
        val intent = Intent(Intent.ACTION_MAIN)
            .setClassName(activity.packageName, LemmaCaptures.WORKSPACE_ACTIVITY)
            .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
        if (privateWindow) {
            // The lock is already set in the other process. Only a liveness handle and lock bit cross.
            val origin = PendingIntent.getActivity(activity, 61, windowIntent(activity), PendingIntent.FLAG_IMMUTABLE)
            intent.putExtra(TICKET, origin).putExtra(LOCKED, TabPreferences(activity).lockPrivateTabs)
                .putExtras(Bundle().apply { putBinder(ALIVE, Binder()) })
        }
        activity.startActivity(intent)
        true
    } catch (_: RuntimeException) { false }

    @JvmStatic fun receive(activity: Activity, intent: Intent?) {
        if (intent?.action != Intent.ACTION_MAIN || intent.data != null || !RunningHooks.enabled(activity)) return
        try {
            val extras = intent.extras ?: return
            val alive = extras.getBinder(ALIVE) ?: return
            @Suppress("DEPRECATION")
            val origin = extras.getParcelable<PendingIntent>(TICKET) ?: return
            val locked = extras.getBoolean(LOCKED, true)
            for (key in listOf(TICKET, LOCKED, ALIVE)) intent.removeExtra(key)
            // Never send a received intent, even one from our own UID.
            if (origin.creatorUid != Process.myUid() || origin.creatorPackage != activity.packageName) return
            val lost = IBinder.DeathRecipient {
                main.post {
                    if (lifetime === alive) {
                        forgetPrivate()
                        if (RunningBrowser.waiting is RunningBrowser.Private) RunningBrowser.clear()
                    }
                }
            }
            alive.linkToDeath(lost, 0)
            forgetPrivate()
            lifetime = alive
            death = lost
            discardPicture()
            RunningBrowser.aside(RunningBrowser.Private(locked))
        } catch (_: Exception) { /* A dead process or malformed launch has no page to show. */ }
    }

    private fun forgetPrivate() {
        death?.let { runCatching { lifetime?.unlinkToDeath(it, 0) } }
        death = null
        lifetime = null
    }

    @JvmStatic fun attach(activity: Activity, layer: MiniBrowserLayer, seat: Consumer<JSONObject>, saved: Bundle?) {
        if (!RunningHooks.enabled(activity)) return
        if (RunningBrowser.waiting == null) saved?.getString(SAVED)?.let { id ->
            personal(activity, id)?.let(RunningBrowser::aside)
        }
        layer.setRunningLayer(RunningButton(activity, seat))
    }

    @JvmStatic fun workspaceClosed() {
        requested = null
        forgetPrivate()
        discardPicture()
        RunningBrowser.clear()
    }

    @JvmStatic fun save(state: Bundle) {
        val page = RunningBrowser.waiting as? RunningBrowser.Personal ?: return
        if (!RunningBrowser.putAway && page.taskName == null) state.putString(SAVED, page.id)
    }

    internal fun personal(activity: Activity, selected: String, task: String? = null,
                          needsOwner: Boolean = false): RunningBrowser.Personal? {
        val tabs = PersonalBrowserSession.registry(activity)
        val ids = tabs.personalPageIds()
        if (selected !in ids) return null
        val id = if (task != null) selected else ids.firstOrNull { tabs.knownPage(it)?.playing == true } ?: selected
        val page = tabs.knownPage(id)
        fun host(key: String) = Uri.parse(tabs.knownPage(key)?.address ?: tabs.existingAddress(key))
            .host.orEmpty().removePrefix("www.").take(120).ifBlank { "Page" }
        fun title(key: String) = tabs.knownPage(key)?.title.orEmpty().ifBlank { tabs.existingTitle(key) }
            .take(160).ifBlank { host(key) }
        val recent = if (task != null) emptyList() else ids.filterNot { it == id }.take(2)
            .map { RunningBrowser.Previous(it, title(it)) }
        val connected = try { activity.getSystemService(ConnectivityManager::class.java)?.activeNetwork != null }
            catch (_: SecurityException) { true }
        return RunningBrowser.Personal(id, host(id), title(id), ids.size, recent, connected, page?.loading == true,
            page?.playing == true, taskName = task, needsOwner = needsOwner)
    }

    internal fun refresh(activity: Activity) {
        val before = RunningBrowser.waiting as? RunningBrowser.Personal ?: return
        val tabs = PersonalBrowserSession.activeRegistry() ?: return
        val open = tabs.personalPageIds()
        val id = before.id.takeIf { it in open } ?: open.firstOrNull()
        val task = before.taskName?.takeIf { BrowserActivity.runningWindow()?.waitingAsideTask() == true }
        val next = id?.let { personal(activity, it, task, task != null && before.needsOwner) }
        when {
            next == null -> RunningBrowser.clear()
            next.id != before.id -> RunningBrowser.changePage(next)
            else -> {
                val paused = when {
                    next.playing -> null
                    before.playing -> SystemClock.uptimeMillis()
                    else -> before.pausedAt
                }
                RunningBrowser.update(next.copy(pausedAt = paused))
            }
        }
    }

    internal fun stop(page: RunningBrowser.Personal) {
        if (RunningBrowser.waiting !== page || page.taskName == null) return
        BrowserActivity.runningWindow()?.stopAsideTask()
        RunningBrowser.update(page.copy(taskName = null, needsOwner = false))
    }

    internal fun sound(id: String, play: Boolean) {
        val media = PersonalBrowserSession.activeRegistry()?.knownPage(id)?.media ?: return
        if (play) media.play() else media.pause()
    }

    internal fun small(id: String): Boolean {
        val page = RunningBrowser.waiting as? RunningBrowser.Personal ?: return false
        if (page.taskName != null || page.id != id) return false
        val browser = BrowserActivity.runningWindow()
        val mounted = if (browser == null) PersonalBrowserSession.fromButton(id)
            else browser.releaseAsideToMini(id) { PersonalBrowserSession.fromButton(id) }
        if (!mounted) return false
        discardPicture()
        return true
    }

    internal fun open(activity: Activity, id: String? = null): Boolean {
        val current = RunningBrowser.waiting ?: return false
        if (current is RunningBrowser.Private) {
            if (lifetime?.isBinderAlive != true) return false
            return try {
                activity.startActivity(windowIntent(activity))
                forgetPrivate()
                RunningBrowser.clear()
                true
            } catch (_: RuntimeException) { false }
        }
        current as RunningBrowser.Personal
        requested = if (current.taskName == null) id ?: current.id else null
        if (BrowserEntry.reopen(activity)) return true
        requested = null
        return false
    }

    internal fun closePrivate(activity: Activity) {
        if (RunningBrowser.waiting !is RunningBrowser.Private) return
        PrivateTabsActivity.stop(activity)
        forgetPrivate()
        RunningBrowser.clear()
    }

    internal fun returned(): String? {
        forgetPrivate()
        discardPicture()
        RunningBrowser.clear()
        return requested.also { requested = null }
    }

    internal fun showWorkspace(activity: Activity, page: RunningBrowser.Personal): Boolean {
        if (!bringForward(activity)) return false
        @Suppress("DEPRECATION")
        activity.overridePendingTransition(0, 0)
        forgetPrivate()
        RunningBrowser.aside(page)
        return true
    }

    internal fun discardPicture() {
        captureNumber++
        image?.recycle()
        image = null
    }

    /** Never wait on the browser renderer, save an image or sample a task, local file or Private surface. */
    internal fun capture(activity: BrowserActivity, shell: ManualTabView, page: RunningBrowser.Personal,
                         allowed: Boolean, ready: () -> Unit) {
        discardPicture()
        val current = captureNumber
        val rect = Rect()
        fun isProtected() = activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
        fun permitted() = allowed && page.taskName == null && !isProtected() && activity.hasWindowFocus() &&
            activity.allowsPersonalPreview(shell) && shell.selectedOrdinaryTabId() == page.id
        fun cached(): Bitmap? = if (permitted()) RunningHooks.preview(activity, shell, page.id) else null
        if (!permitted() || !shell.pageBounds(rect) || rect.isEmpty) {
            image = cached()
            ready()
            return
        }
        val scale = minOf(1f, 512f / maxOf(rect.width(), rect.height()))
        val bitmap = Bitmap.createBitmap((rect.width() * scale).toInt().coerceAtLeast(1),
            (rect.height() * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        var done = false
        val timeout = Runnable {
            if (!done && current == captureNumber) {
                done = true
                image = cached()
                ready()
            }
        }
        main.postDelayed(timeout, 60L)
        try {
            PixelCopy.request(activity.window, rect, bitmap, { result ->
                main.removeCallbacks(timeout)
                if (done || current != captureNumber) bitmap.recycle()
                else {
                    done = true
                    if (result == PixelCopy.SUCCESS && permitted()) image = bitmap else {
                        bitmap.recycle()
                        image = cached()
                    }
                    ready()
                }
            }, main)
        } catch (_: IllegalArgumentException) {
            bitmap.recycle()
            main.removeCallbacks(timeout)
            timeout.run()
        }
    }
}
