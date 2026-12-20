package io.github.mymayankyadav.lemma.browser

import android.annotation.TargetApi
import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.inspector.WindowInspector
import org.mozilla.geckoview.GeckoView
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A bounded Instrumentation.waitForIdleSync. When the main thread never goes idle, the caller fails
 * at the deadline with what kept it busy: the queued main-thread messages by sender, main-thread
 * stacks, and each GeckoView's attach, surface and session churn. Only class names, identity
 * hashes, sizes and counts are recorded: never page text, titles or addresses.
 */
object BrowserIdle {
    const val TAG = "LemmaIdle"
    private const val DEADLINE_MS = 20_000L
    private const val CHURN_MS = 2_000L

    /** Fails the step when the main thread is not idle within the suite's 20-second UI deadline. */
    @JvmStatic fun await(instrumentation: Instrumentation, label: String) {
        if (idle(instrumentation, DEADLINE_MS)) return
        throw AssertionError("$label: main thread not idle after $DEADLINE_MS ms; ${report(label)}")
    }

    /** Like [await] within [timeoutMs], but reports and returns false instead of failing. */
    @JvmStatic fun tryAwait(instrumentation: Instrumentation, label: String, timeoutMs: Long): Boolean {
        if (idle(instrumentation, timeoutMs.coerceAtLeast(1L))) return true
        report(label)
        return false
    }

    /**
     * Observe the fixture's existing window draws without scheduling work or replacing Gecko's
     * texture listener. These are tree traversals, not a frame rate or a count of texture updates.
     * All methods run on the UI thread. Only aggregate counts and view state leave the fixture.
     */
    internal class DrawSample(private val host: Activity, private val view: GeckoView, private val label: String) :
        ViewTreeObserver.OnDrawListener, AutoCloseable {
        private val observer = host.window.decorView.viewTreeObserver
        private val backend = surface(view) as? TextureView
        private val start = SystemClock.elapsedRealtime()
        private var draws = 0
        private var attached = 0
        private var texture = System.identityHashCode(backend?.surfaceTexture)
        private var session = System.identityHashCode(view.session)
        private var textureChanges = 0
        private var sessionChanges = 0

        init { observer.addOnDrawListener(this) }

        override fun onDraw() {
            draws++
            if (!view.isAttachedToWindow) return
            attached++
            val nextTexture = System.identityHashCode(backend?.surfaceTexture)
            val nextSession = System.identityHashCode(view.session)
            if (texture != nextTexture) { textureChanges++; texture = nextTexture }
            if (session != nextSession) { sessionChanges++; session = nextSession }
        }

        fun mark(stage: String) {
            Log.w(TAG, "$label $stage elapsedMs=${SystemClock.elapsedRealtime() - start} " +
                "treeDraws=$draws attachedDraws=$attached textureChanges=$textureChanges sessionChanges=$sessionChanges " +
                "sameBackend=${surface(view) === backend} attached=${view.isAttachedToWindow} " +
                "sessionPresent=${view.session != null} destroyed=${host.isDestroyed}")
        }

        override fun close() {
            if (observer.isAlive) observer.removeOnDrawListener(this)
            mark("cleanup")
        }
    }

    /** Logs every GeckoView in this process's windows, for the steps after a failed one. */
    @JvmStatic fun census(label: String) {
        val lines = mutableListOf<String>()
        val ran = onMain(2_000) { geckoViews().forEach { lines.add(describe(it)) } }
        log("census $label views=${lines.size}${if (ran) "" else " main=busy"} processes=${processes()}", lines)
    }

    /**
     * Ends this app's own processes whose name ends with [suffix] (for example ":lemma_private") and waits up to
     * 20 seconds for them to go. Each such process runs its own GeckoRuntime and holds Gecko child services that
     * the test process's runtime also needs; one left running from an earlier step belongs to no later step.
     * Returns true when none is left. Logs the process names and IDs only.
     */
    @JvmStatic fun endProcesses(label: String, suffix: String): Boolean {
        val deadline = SystemClock.elapsedRealtime() + DEADLINE_MS
        val found = appProcesses().filter { it.second.endsWith(suffix) }
        found.forEach { Process.killProcess(it.first) }
        var left = found
        while (left.isNotEmpty() && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(100)
            val running = appProcesses().map { it.first }.toSet()
            left = left.filter { it.first in running }
        }
        val names = found.joinToString { "${it.second.substringAfter(':', it.second)}/${it.first}" }
        if (found.isNotEmpty() || left.isNotEmpty()) {
            Log.w(TAG, "processes $label ended=[$names] left=${left.size} now=${processes()}")
        }
        return left.isEmpty()
    }

    /** This app's processes (same Linux user), as name/pid, read from /proc; the caller's own process included. */
    private fun appProcesses(): List<Pair<Int, String>> {
        val uid = Process.myUid().toString()
        return File("/proc").listFiles().orEmpty().mapNotNull { dir ->
            val pid = dir.name.toIntOrNull() ?: return@mapNotNull null
            try {
                val owner = File(dir, "status").useLines { lines ->
                    lines.firstOrNull { it.startsWith("Uid:") }?.split(Regex("\\s+"))?.getOrNull(1)
                }
                if (owner != uid) return@mapNotNull null
                val name = File(dir, "cmdline").readText().substringBefore('\u0000')
                if (name.isEmpty()) null else pid to name
            } catch (gone: IOException) {
                null
            }
        }
    }

    private fun processes(): String = appProcesses().sortedBy { it.first }
        .joinToString(prefix = "[", postfix = "]") { "${it.second.substringAfter(':', "main")}/${it.first}" }

    private fun idle(instrumentation: Instrumentation, timeoutMs: Long): Boolean {
        val reached = CountDownLatch(1)
        instrumentation.waitForIdle { reached.countDown() }
        return reached.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    private fun report(label: String): String {
        val queue = queue()
        val senders = queue.mapNotNull(::sender).groupingBy { it }.eachCount()
            .entries.sortedByDescending { it.value }.take(8).map { "${it.value}x ${it.key}" }
        log("queue $label messages=${queue.size}", queue.take(60))
        log("senders $label", senders)
        log("stacks $label", stacks())
        log("processes $label", listOf(processes()))
        val churn = churn()
        log("churn $label", churn)
        return "queue=${queue.size} senders=${senders.take(3)} churn=${churn.firstOrNull() ?: "none"}"
    }

    /** The main looper's pending messages, without their payloads. */
    private fun queue(): List<String> {
        val lines = mutableListOf<String>()
        try {
            Looper.getMainLooper().dump({ line -> if (lines.size < 400) lines.add(redact(line)) }, "")
        } catch (failure: RuntimeException) {
            lines.add("dump unavailable: ${failure.javaClass.simpleName}")
        }
        return lines
    }

    private val payload = Regex("""\s(obj|data)=.*?(?=\s(target|callback|barrier)=|\s\}|$)""")
    private fun redact(line: String) = payload.replace(line, " $1=<omitted>")

    private val callback = Regex("""callback=(\S+)""")
    private val target = Regex("""target=(\S+)""")
    private val what = Regex("""what=(\S+)""")
    private fun sender(line: String): String? {
        if (!line.contains("Message")) return null
        val by = callback.find(line)?.groupValues?.get(1)?.substringBefore('@')
            ?: what.find(line)?.groupValues?.get(1)?.let { "what=$it" }
        val to = target.find(line)?.groupValues?.get(1)?.substringBefore('@') ?: "?"
        return "$to ${by ?: ""}".trim()
    }

    private fun stacks(): List<String> {
        val main = Looper.getMainLooper().thread
        val seen = LinkedHashSet<String>()
        repeat(4) {
            seen.add(main.stackTrace.take(24).joinToString(" < ") { "${it.className}.${it.methodName}:${it.lineNumber}" })
            SystemClock.sleep(250)
        }
        return seen.toList()
    }

    /** Samples every GeckoView for [CHURN_MS]: attaches, detaches, surface textures, parents and sessions. */
    private fun churn(): List<String> {
        val views = LinkedHashMap<Int, GeckoView>()
        val attaches = HashMap<Int, AtomicInteger>()
        val detaches = HashMap<Int, AtomicInteger>()
        val listeners = HashMap<Int, View.OnAttachStateChangeListener>()
        val textures = HashMap<Int, MutableSet<Int>>()
        val parents = HashMap<Int, MutableSet<Int>>()
        val sessions = HashMap<Int, MutableSet<Int>>()
        val firstSeen = HashMap<Int, Int>()
        val lastVisibility = HashMap<Int, Int>()
        val visibilityFlips = HashMap<Int, Int>()
        val samples = AtomicInteger()
        var busy = 0
        val end = SystemClock.elapsedRealtime() + CHURN_MS
        while (SystemClock.elapsedRealtime() < end) {
            val ran = onMain(1_000) {
                for (view in geckoViews()) {
                    val id = System.identityHashCode(view)
                    if (views.put(id, view) == null) {
                        firstSeen[id] = samples.get()
                        attaches[id] = AtomicInteger()
                        detaches[id] = AtomicInteger()
                        val listener = object : View.OnAttachStateChangeListener {
                            override fun onViewAttachedToWindow(v: View) { attaches.getValue(id).incrementAndGet() }
                            override fun onViewDetachedFromWindow(v: View) { detaches.getValue(id).incrementAndGet() }
                        }
                        listeners[id] = listener
                        view.addOnAttachStateChangeListener(listener)
                    }
                }
                for ((id, view) in views) {
                    surface(view)?.let { (it as? TextureView)?.surfaceTexture }?.let {
                        textures.getOrPut(id) { HashSet() }.add(System.identityHashCode(it))
                    }
                    view.parent?.let { parents.getOrPut(id) { HashSet() }.add(System.identityHashCode(it)) }
                    view.session?.let { sessions.getOrPut(id) { HashSet() }.add(System.identityHashCode(it)) }
                    // A stopped window destroys a TextureView's surface without a detach.
                    val visibility = view.windowVisibility
                    if (lastVisibility.put(id, visibility).let { it != null && it != visibility }) {
                        visibilityFlips[id] = (visibilityFlips[id] ?: 0) + 1
                    }
                }
                samples.incrementAndGet()
            }
            if (!ran) busy++
            SystemClock.sleep(50)
        }
        val lines = mutableListOf<String>()
        val summarized = onMain(2_000) {
            for ((id, view) in views) {
                view.removeOnAttachStateChangeListener(listeners.getValue(id))
                lines.add("attach=${attaches.getValue(id).get()} detach=${detaches.getValue(id).get()} " +
                    "textures=${textures[id]?.size ?: 0} parents=${parents[id]?.size ?: 0} " +
                    "sessions=${sessions[id]?.size ?: 0} windowFlips=${visibilityFlips[id] ?: 0} firstSample=${firstSeen[id]} ${describe(view)}")
            }
        }
        if (!summarized) return listOf("churn summary unavailable: main thread busy; samples=${samples.get()} busy=$busy")
        lines.sortByDescending { line -> Regex("""attach=(\d+)""").find(line)?.groupValues?.get(1)?.toInt() ?: 0 }
        lines.add("samples=${samples.get()} busy=$busy views=${views.size} over ${CHURN_MS}ms")
        return lines
    }

    private fun geckoViews(): List<GeckoView> {
        val found = mutableListOf<GeckoView>()
        fun walk(view: View) {
            if (view is GeckoView) found.add(view)
            if (view is ViewGroup) for (index in 0 until view.childCount) walk(view.getChildAt(index))
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) windowRoots().forEach(::walk)
        return found
    }

    @TargetApi(29)
    private fun windowRoots(): List<View> = WindowInspector.getGlobalWindowViews()

    private fun surface(view: GeckoView): View? = (0 until view.childCount).map(view::getChildAt)
        .firstOrNull { it is TextureView || it is SurfaceView }

    private fun describe(view: GeckoView): String {
        val backend = when (surface(view)) {
            is TextureView -> "texture"
            is SurfaceView -> "surface"
            else -> "none"
        }
        val session = view.session
        val owner = activity(view.context)
        val chain = generateSequence(view.parent) { it.parent }.take(10)
            .joinToString(">") { it.javaClass.name.substringAfterLast('.') }
        return "gecko@${Integer.toHexString(System.identityHashCode(view))} ${view.javaClass.name.substringAfterLast('.')} " +
            "backend=$backend attached=${view.isAttachedToWindow} shown=${view.isShown} " +
            "window=${view.windowVisibility} size=${view.width}x${view.height} " +
            "session=${session?.let { Integer.toHexString(System.identityHashCode(it)) }} open=${session?.isOpen} " +
            "owner=${owner?.javaClass?.name?.substringAfterLast('.')} finishing=${owner?.isFinishing} " +
            "destroyed=${owner?.isDestroyed} focus=${owner?.hasWindowFocus()} parents=$chain"
    }

    private fun activity(context: Context?): Activity? {
        var current = context
        while (current is ContextWrapper) {
            if (current is Activity) return current
            current = current.baseContext
        }
        return null
    }

    /** Runs [action] ahead of the queued work, giving up after [timeoutMs] so a probe never hangs. */
    private fun onMain(timeoutMs: Long, action: () -> Unit): Boolean {
        val done = CountDownLatch(1)
        Handler(Looper.getMainLooper()).postAtFrontOfQueue {
            try { action() } catch (failure: RuntimeException) {
                Log.e(TAG, "probe failed: ${failure.javaClass.simpleName}")
            } finally { done.countDown() }
        }
        return done.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    private fun log(header: String, lines: List<String>) {
        Log.e(TAG, header)
        for (line in lines) line.chunked(3_000).forEach { Log.e(TAG, "  $it") }
    }
}
