@file:Suppress("PackageDirectoryMismatch", "UNUSED_PARAMETER")
package android.os

class Looper {
    companion object {
        private val main = Looper()
        @JvmStatic fun getMainLooper(): Looper = main
    }
}

/** Runs nothing by itself. The test decides when posted work runs. */
class Handler(looper: Looper) {
    fun post(work: Runnable): Boolean = queue.add(work)
    fun postDelayed(work: Runnable, delay: Long): Boolean = queue.add(work)
    fun removeCallbacks(work: Runnable) { queue.remove(work) }

    companion object { val queue = mutableListOf<Runnable>() }
}

/** The test's own clock. */
object SystemClock {
    var now = 1_000L
    @JvmStatic fun uptimeMillis(): Long = now
    @JvmStatic fun elapsedRealtime(): Long = now
}
