package io.github.mymayankyadav.lemma.browser.journey

/**
 * Native owner client only. These reads must be current, thread-safe and free of network or UI work.
 * No permission comes from a URL, an activity extra, page JavaScript or the presence of a Kit class.
 */
interface JourneyAuthority {
    fun approvedKit(): Boolean
    fun current(owner: String, session: String): Boolean
    fun workflows(): Boolean
    fun habitGoals(): Boolean
    fun localFilesAvailable(): Boolean
    fun expiresAtElapsed(): Long
}

/** Only one installation is valid at a time. A stale cancellation cannot unlink its replacement. */
object JourneyAccess {
    internal class Grant(
        val source: JourneyAuthority, val owner: String, val session: String, val until: Long,
    ) {
        fun current(elapsed: Long) = runCatching {
            elapsed in 0 until until && source.expiresAtElapsed() == until &&
                source.approvedKit() && source.current(owner, session) && live === this
        }.getOrDefault(false)

        fun files(elapsed: Long) = runCatching {
            source.workflows() && source.localFilesAvailable() && current(elapsed)
        }.getOrDefault(false)

        fun sites(elapsed: Long) = runCatching {
            source.habitGoals() && current(elapsed)
        }.getOrDefault(false)
    }

    @Volatile private var live: Grant? = null

    @JvmStatic @Synchronized fun bind(source: JourneyAuthority, owner: String, session: String): AutoCloseable {
        require(owner.isNotBlank() && session.isNotBlank())
        val next = Grant(source, owner, session, source.expiresAtElapsed())
        live = next
        return AutoCloseable {
            synchronized(this) { if (live === next) live = null }
        }
    }

    @JvmStatic @Synchronized fun revoke() { live = null }

    internal fun active(owner: String, session: String, elapsed: Long): Grant? =
        live?.takeIf { it.owner == owner && it.session == session && it.current(elapsed) }
}
