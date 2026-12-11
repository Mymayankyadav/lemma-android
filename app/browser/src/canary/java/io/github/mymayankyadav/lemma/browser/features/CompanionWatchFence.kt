package io.github.mymayankyadav.lemma.browser.features

import io.github.mymayankyadav.lemma.gateway.CommandGateway.Kind
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Mode
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Permit
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Work
import java.time.Instant

/** The invitation names a page. Once confirmed the lease follows only its original ordinary tab. */
internal class CompanionWatchFence(private val original: Pair<String, String>) {
    fun sameTab(selected: Pair<String, String>?, confirmed: Boolean) =
        selected != null && if (confirmed) selected.first == original.first else selected == original

    fun current(selected: Pair<String, String>?, viewing: Boolean, accountAndLease: Boolean, accepted: Boolean,
                confirmed: Boolean, deadline: Instant?, now: Instant): Boolean {
        if (!accountAndLease || deadline != null && !now.isBefore(deadline)) return false
        // An unused code can survive an excursion to the chat app under A8's paused window.
        if (!viewing) return !accepted && !confirmed
        return sameTab(selected, confirmed)
    }

    companion object {
        /** A8's ATTACH is the only browser command with null command/claim session; its authenticated
         * permit and verified code reference identify the Watch session. ACTs carry the session. */
        fun attachWork(permit: Permit, work: Work) = permit.mode() == Mode.WATCH && permit == work.permit() &&
            work.command().kind() == Kind.ATTACH && work.claim().kind() == Kind.ATTACH &&
            work.command().session() == null && work.claim().session() == null && work.command().grant() != null
    }
}
