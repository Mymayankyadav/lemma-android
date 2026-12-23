package io.github.mymayankyadav.lemma.browser

/** The workspace can only know whether a Private window is locked. No Private page metadata crosses processes. */
internal object RunningBrowser {
    sealed interface Page
    data class Private(val locked: Boolean) : Page
    data class Personal(
        val id: String, val site: String, val title: String, val count: Int,
        val recent: List<Previous> = emptyList(), val connected: Boolean = true, val loading: Boolean = false,
        val playing: Boolean = false, val pausedAt: Long? = null, val taskName: String? = null,
        val needsOwner: Boolean = false,
    ) : Page
    data class Previous(val id: String, val name: String)
    enum class Key(val words: String) { STOP("Stop"), PAUSE("Pause"), PLAY("Play") }
    enum class Status { NEEDS_YOU, PAUSED, PRIVATE_LOCKED, PRIVATE, OFFLINE, PLAYING, SILENT, LOADING, PAGE }

    data class Face(val status: Status, val words: String, val letter: String = "", val count: Int = 0, val key: Key? = null) {
        val task get() = key == Key.STOP
        val isPrivate get() = status == Status.PRIVATE || status == Status.PRIVATE_LOCKED
        val size get() = when { key != null -> "key"; count >= 2 -> "count"; else -> "disc" }
    }

    fun face(page: Page, now: Long, assistant: String = "Claude"): Face {
        if (page is Private) return if (page.locked) Face(Status.PRIVATE_LOCKED, "Private pages, locked")
            else Face(Status.PRIVATE, "Private pages")
        page as Personal
        val site = page.site.ifBlank { "Page" }
        val letter = site.firstOrNull { it.isLetterOrDigit() }?.uppercase().orEmpty()
        val count = page.count.coerceIn(1, 99)
        val name = if (count == 1) "$site, 1 page open" else "$site, $count pages open"
        return when {
            page.needsOwner -> Face(Status.NEEDS_YOU, "$assistant needs you. $site", letter, key = Key.STOP)
            page.taskName != null -> Face(Status.PAUSED, "$assistant is paused. $site", letter, key = Key.STOP)
            !page.connected -> Face(Status.OFFLINE, "$site, no connection", letter)
            page.playing -> Face(Status.PLAYING, "$site, sound is playing", count = count, key = Key.PAUSE)
            page.pausedAt != null && now - page.pausedAt in 0L until 60_000L ->
                Face(Status.SILENT, "$site, sound is paused", count = count, key = Key.PLAY)
            page.loading -> Face(Status.LOADING, "$site, loading", letter, count)
            else -> Face(Status.PAGE, name, letter, count)
        }
    }

    var waiting: Page? = null
        private set
    var putAway = false
        private set
    private var listener: (() -> Unit)? = null

    fun observe(changed: () -> Unit): AutoCloseable {
        listener = changed
        changed()
        return AutoCloseable { if (listener === changed) listener = null }
    }

    fun aside(page: Page) {
        waiting = page
        putAway = false
        listener?.invoke()
    }

    fun changePage(page: Personal) {
        if (waiting !is Personal) return
        waiting = page
        listener?.invoke()
    }

    fun update(page: Personal) {
        val old = waiting as? Personal ?: return
        if (old.id != page.id || old == page) return
        waiting = page
        listener?.invoke()
    }

    fun putAway(pause: () -> Unit): Boolean {
        val page = waiting ?: return false
        if (page is Personal) {
            if (page.taskName != null || page.needsOwner) return false
            if (page.playing) pause()
        }
        putAway = true
        listener?.invoke()
        return true
    }

    fun clear() {
        waiting = null
        putAway = false
        listener?.invoke()
    }
}
