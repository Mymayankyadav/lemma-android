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
    fun customViews(): Boolean = false
    fun tutorWidgets(): Boolean = false
    fun localFilesAvailable(): Boolean
    fun expiresAtElapsed(): Long
}

/** Only one installation is valid at a time. A stale cancellation cannot unlink its replacement. */
object JourneyAccess {
    /** A revocation boundary only. It never grants access or supplies identities to a page. */
    class WorkflowReads internal constructor() {
        private val pending = java.util.concurrent.CopyOnWriteArraySet<Runnable>()

        fun current() = live?.reads === this

        /** The returned action releases a finished observation without cancelling it. */
        fun onStop(cancel: Runnable): Runnable {
            pending.add(cancel)
            if (!current() && pending.remove(cancel)) cancel.run()
            return Runnable { pending.remove(cancel) }
        }

        internal fun stop() {
            pending.forEach { if (pending.remove(it)) runCatching { it.run() } }
        }
    }

    internal class Grant(
        val source: JourneyAuthority, val owner: String, val session: String, val until: Long,
    ) {
        @Volatile var reads = WorkflowReads()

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
    private val observers = java.util.concurrent.CopyOnWriteArraySet<Runnable>()

    /** Observers receive no owner identity. They only schedule a fresh UI-thread admission check. */
    @JvmStatic fun observe(listener: Runnable): AutoCloseable {
        observers.add(listener)
        return AutoCloseable { observers.remove(listener) }
    }

    private fun invalidate() { observers.forEach { runCatching { it.run() } } }

    @JvmStatic fun habits(owner: String, session: String, elapsed: Long) =
        active(owner, session, elapsed)?.sites(elapsed) == true

    @JvmStatic fun workflows(owner: String, session: String, elapsed: Long) = runCatching {
        active(owner, session, elapsed)?.source?.workflows() == true
    }.getOrDefault(false)

    @JvmStatic fun workflowReads(owner: String, session: String, elapsed: Long): WorkflowReads? =
        active(owner, session, elapsed)?.reads

    /** Drive and the workspace have different session IDs. The authenticated owner is shared.
     * The measure wire carries a revision digest, not a run ID, so fence all of this owner's
     * workflow grants. Stop does not require a live feature flag, network or fresh lease. */
    @JvmStatic fun stopWorkflow(owner: String) {
        val previous = synchronized(this) {
            val grant = live?.takeIf { it.owner == owner } ?: return
            grant.reads.also { grant.reads = WorkflowReads() }
        }
        previous.stop()
    }

    @JvmStatic fun sharing(owner: String, session: String, elapsed: Long, placement: String) = runCatching {
        val grant = active(owner, session, elapsed) ?: return@runCatching false
        grant.sites(elapsed) && grant.source.customViews() &&
            (placement == "today" || (placement == "tutor" && grant.source.tutorWidgets()))
    }.getOrDefault(false)

    @JvmStatic @Synchronized fun bind(source: JourneyAuthority, owner: String, session: String): AutoCloseable {
        require(owner.isNotBlank() && session.isNotBlank())
        val next = Grant(source, owner, session, source.expiresAtElapsed())
        live = next
        invalidate()
        return AutoCloseable {
            synchronized(this) { if (live === next) revoke() }
        }
    }

    @JvmStatic @Synchronized fun revoke() {
        if (live != null) {
            live = null
            invalidate()
        }
    }

    internal fun active(owner: String, session: String, elapsed: Long): Grant? =
        live?.takeIf { it.owner == owner && it.session == session && it.current(elapsed) }
}
