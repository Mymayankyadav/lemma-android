package io.github.mymayankyadav.lemma.browser.drive

import io.github.mymayankyadav.lemma.gateway.CommandGateway.Work
import io.github.mymayankyadav.lemma.gateway.WireValues
import java.util.UUID
import org.json.JSONObject
import org.lemma.browser.agent.tabs.DriveTabBinding

/** Captured by one guarded seat. A task cannot borrow an unrelated session or generation. */
class DriveTaskBinding internal constructor(
    val task: String,
    val generation: Int,
    val session: UUID,
    val current: () -> Boolean,
    val observe: (DriveTabBinding, String, List<DriveTabBinding>) -> Unit,
    val retire: () -> Unit,
    val activate: () -> Unit = {},
    val files: () -> List<Pair<String, Long>> = { emptyList() },
    val showThread: () -> Unit = {},
    val unavailable: () -> Unit = {},
) {
    internal var installFiles: (DriveFilePort) -> Unit = {}
    internal var fileCurrent: (DriveFileTarget) -> Boolean = { false }
    internal var signedPrompt: () -> Boolean = { false }

    /** An enrolled Owner prompt may temporarily have window focus. It never admits a command. */
    internal fun authenticating(): Boolean = current() && signedPrompt()

    fun matches(work: Work, args: JSONObject): Boolean =
        work.command().protocol() == 3 && work.command().session() == session &&
            args.opt("task_ref") == task && WireValues.integer(args, "generation") == generation.toLong() &&
            work.active().asBoolean && current()
}
