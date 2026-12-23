package io.github.mymayankyadav.lemma.browser

import android.app.Activity
import android.app.Application
import android.content.Context
import java.lang.ref.WeakReference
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

    private var button = WeakReference<RunningButton>(null)
    internal data class Transfer(val share: Float, val source: RunningSeat.Box? = null)
    private var transfer: Transfer? = null
    private var resting: String? = null

    internal fun atRest() {
        val id = resting ?: return
        if (RunningBrowser.waiting is RunningBrowser.Personal)
            PersonalBrowserSession.activeRegistry()?.knownPage(id)?.putAside(true)
    }

    private fun wake() {
        val id = resting ?: return
        resting = null
        PersonalBrowserSession.activeRegistry()?.knownPage(id)?.putAside(false)
    }

    internal fun fromMini(page: RunningBrowser.Personal, bounds: RunningSeat.Box?) {
        discardPicture()
        transfer = Transfer(0f, bounds)
        resting = page.id
        RunningBrowser.aside(page)
    }
    private var cover: ReturnCover? = null
    private var opening = false

    @JvmStatic fun install(application: Application) {
        application.registerActivityLifecycleCallbacks(PrivateFlight)
        BrowserEntry.pageTransition(::opening)
        RunningHooks.install { activity ->
            if (activity !is PrivateWindowActivity || !RunningHooks.enabled(activity)) false
            else {
                PrivateFlight.cover(activity)
                val started = bringForward(activity, privateWindow = true)
                if (!started) PrivateFlight.remove(activity)
                started
            }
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
        @Suppress("DEPRECATION")
        activity.overridePendingTransition(0, 0)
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
            transfer = Transfer(0f)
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
        val control = RunningButton(activity, seat)
        button = WeakReference(control)
        layer.setRunningLayer(control)
    }

    internal fun picture(): Bitmap? = image?.takeUnless { it.isRecycled }
    internal fun handingOff() = transfer != null
    internal fun beginFlight() = (transfer ?: Transfer(0f)).also { transfer = null }
    internal fun pullTarget() = button.get()?.personalSeat()

    private fun opening(context: Context, start: Runnable): Boolean {
        if (context !is Activity || context is BrowserActivity || context is BrowserEntrance ||
            !RunningHooks.enabled(context) || !context.hasWindowFocus()) return false
        return button.get()?.startPage {
            if (!context.isDestroyed && !context.isFinishing && context.hasWindowFocus()) {
                discardPicture()
                opening = true
                try {
                    start.run()
                    true
                } catch (_: RuntimeException) {
                    opening = false
                    false
                }
            } else false
        } == true
    }

    @JvmStatic fun workspaceClosed() {
        wake()
        requested = null
        button.clear()
        transfer = null
        opening = false
        cover?.remove()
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
            next == null -> {
                discardPicture()
                RunningBrowser.clear()
            }
            next.id != before.id -> {
                discardPicture()
                RunningBrowser.changePage(next)
            }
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
        val previous = resting
        wake()
        val browser = BrowserActivity.runningWindow()
        val mounted = if (browser == null) PersonalBrowserSession.fromButton(id)
            else browser.releaseAsideToMini(id) { PersonalBrowserSession.fromButton(id) }
        if (!mounted) {
            resting = previous
            atRest()
            return false
        }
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
        if (requested != current.id) discardPicture()
        opening = requested != null
        if (BrowserEntry.reopen(activity)) return true
        opening = false
        requested = null
        return false
    }

    internal fun closePrivate(activity: Activity) {
        if (RunningBrowser.waiting !is RunningBrowser.Private) return
        PrivateTabsActivity.stop(activity)
        forgetPrivate()
        RunningBrowser.clear()
    }

    internal fun returned(view: android.view.View, ready: () -> Boolean): String? {
        wake()
        forgetPrivate()
        transfer = null
        RunningBrowser.clear()
        cover?.remove()
        if (opening && android.animation.ValueAnimator.areAnimatorsEnabled()) {
            cover = ReturnCover(view, picture(), ready) {
                cover = null
                discardPicture()
            }.also { it.mount() }
        } else discardPicture()
        opening = false
        return requested.also { requested = null }
    }

    internal fun hidden() { cover?.remove() }

    internal fun showWorkspace(activity: Activity, page: RunningBrowser.Personal, share: Float = 0f): Boolean {
        if (!bringForward(activity)) return false
        transfer = Transfer(share)
        resting = PersonalBrowserSession.activeRegistry()?.activePersonalId() ?: page.id
        forgetPrivate()
        RunningBrowser.aside(page)
        return true
    }

    internal fun discardPicture() {
        captureNumber++
        // A render thread can still be committing the prior frame. Release the last strong reference only.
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
        main.postDelayed(timeout, 32L)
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
