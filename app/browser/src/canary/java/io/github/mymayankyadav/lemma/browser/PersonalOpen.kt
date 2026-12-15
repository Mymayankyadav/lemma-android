package io.github.mymayankyadav.lemma.browser

/** A Personal launch is a fresh selection. It cannot forward a referrer, form data or a browsing session. */
internal class PersonalOpen<T>(
    url: String,
    origin: T?,
    private val created: Long,
    complete: (Boolean) -> Unit,
) {
    private class Pending<T>(val address: String, val origin: T?, val complete: (Boolean) -> Unit)
    private var pending: Pending<T>? = Pending(url, origin, complete)

    fun valid(now: Long): Boolean = pending != null && now - created in 0 until TIMEOUT

    /** Main thread only. Consume before calling the shell, including when it refuses or re-enters. */
    fun select(now: Long, open: (String, T?) -> Boolean): Boolean {
        val item = pending ?: return false
        val admitted = valid(now)
        pending = null
        val opened = admitted && try { open(item.address, item.origin) } catch (_: RuntimeException) { false }
        item.complete(opened)
        return opened
    }

    fun cancel() {
        val item = pending ?: return
        pending = null
        item.complete(false)
    }

    companion object {
        const val TIMEOUT = 10_000L
    }
}
