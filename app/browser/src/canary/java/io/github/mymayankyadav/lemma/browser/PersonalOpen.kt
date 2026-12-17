package io.github.mymayankyadav.lemma.browser

/** Neither hand-off can carry a referrer or other extras alongside its Binder. */
internal enum class PersonalHandoffPayload(val key: String) {
    SOURCE("org.lemma.browser.personalHandoff"),
    TICKET("io.github.mymayankyadav.lemma.browser.PERSONAL_TICKET");

    fun accepts(keys: Set<String>): Boolean = keys == setOf(key)
}

/** The local ticket can shorten the source lifetime. Only the source can release a live request. */
internal class PersonalOpen<T : Any>(
    private val created: Long,
    read: () -> T?,
    private val complete: (T?, Boolean) -> Unit,
) {
    private var pending: (() -> T?)? = read

    fun valid(now: Long): Boolean = pending != null && now - created in 0 until TIMEOUT

    /** Consume on the main thread only once the shell can select the new tab synchronously. */
    fun select(now: Long, open: (T) -> Boolean): Boolean {
        val read = pending ?: return false
        val admitted = valid(now)
        pending = null
        val request = if (admitted) try { read() } catch (_: RuntimeException) { null } else null
        val opened = request != null && try { open(request) } catch (_: RuntimeException) { false }
        complete(request, opened)
        return opened
    }

    fun cancel() {
        if (pending == null) return
        pending = null
        complete(null, false)
    }

    companion object {
        const val TIMEOUT = 10_000L
    }
}
