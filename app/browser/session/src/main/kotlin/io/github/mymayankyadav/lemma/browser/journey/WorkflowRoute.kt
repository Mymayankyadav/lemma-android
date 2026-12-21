package io.github.mymayankyadav.lemma.browser.journey

/** OS-L72 library and OS-L73 owner run destinations only. A route grants no read or action. */
object WorkflowRoute {
    const val LIBRARY = "/life?section=workflows"
    private val taskRef = Regex("[A-Za-z0-9_-]{8,96}")
    private val runId = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}", RegexOption.IGNORE_CASE)

    fun run(task: String, id: String): String? =
        if (task.matches(taskRef) && id.matches(runId)) "$LIBRARY&task=$task&run=$id" else null

    @JvmStatic fun accepted(route: String): Boolean {
        if (route == LIBRARY) return true
        if (route.length > 180 || !route.startsWith("$LIBRARY&task=")) return false
        val task = route.substringAfter("&task=").substringBefore("&run=")
        return run(task, route.substringAfter("&run=", "")) == route
    }
}
