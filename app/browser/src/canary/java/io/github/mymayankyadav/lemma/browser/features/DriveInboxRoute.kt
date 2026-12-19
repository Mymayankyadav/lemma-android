package io.github.mymayankyadav.lemma.browser.features

import java.time.Instant
import org.lemma.browser.shell.companion.drive.*

/** Inbox links can only select an existing live native card. They never include an action. */
internal data class DriveInboxRoute(val task: String, val ref: String, val revision: Int, val digest: String) {
    fun resolve(snapshot: DriveTaskSnapshot?, now: Instant): DecisionRequest? {
        val view = snapshot?.takeIf { it.task.value == task } ?: return null
        val card = view.events.filterIsInstance<DriveTaskEvent.Decision>().singleOrNull {
            it.request.ref.value == ref && it.request.revision == revision && it.request.digest == digest
        }?.request ?: return null
        if (view.events.filterIsInstance<DriveTaskEvent.Receipt>().any { it.ref == card.ref && it.revision == revision }) return null
        return card.takeIf {
            DecisionBinding.presentation(it, view, null, false, now) == DecisionPresentation.WAITING
        }
    }

    companion object {
        private val path = Regex("lemma://drive-request/([A-Za-z0-9_-]{8,96})/([A-Za-z0-9_-]{8,96})/([1-9][0-9]{0,9})/([a-f0-9]{64})")

        fun parse(url: String?): DriveInboxRoute? {
            val groups = path.matchEntire(url ?: return null)?.groupValues ?: return null
            return DriveInboxRoute(groups[1], groups[2], groups[3].toIntOrNull() ?: return null, groups[4])
        }
    }
}
