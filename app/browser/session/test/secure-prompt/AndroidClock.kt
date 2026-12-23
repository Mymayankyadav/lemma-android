@file:Suppress("UNUSED_PARAMETER", "PackageDirectoryMismatch")
package android.os

object Looper {
    fun myLooper() = this
    fun getMainLooper() = this
}

object SystemClock {
    var now = 0L
    fun uptimeMillis() = now
}

/** Explicit time advances exercise both the opening gate and deferred approval after focus returns. */
class Handler(looper: Looper) {
    companion object {
        private val jobs = mutableListOf<Triple<Long, Any, () -> Unit>>()

        fun advance(delta: Long) {
            val end = SystemClock.now + delta
            while (true) {
                val job = jobs.minByOrNull { it.first } ?: break
                if (job.first > end) break
                jobs.remove(job)
                SystemClock.now = job.first
                job.third()
            }
            SystemClock.now = end
        }
    }

    fun post(work: () -> Unit) { work() }
    fun postAtTime(work: () -> Unit, token: Any, at: Long) { jobs.add(Triple(at, token, work)) }
    fun removeCallbacksAndMessages(token: Any) { jobs.removeAll { it.second === token } }
}
