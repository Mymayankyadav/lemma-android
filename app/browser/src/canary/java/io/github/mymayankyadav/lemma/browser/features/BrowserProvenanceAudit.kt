package io.github.mymayankyadav.lemma.browser.features

import android.content.Context
import io.github.mymayankyadav.lemma.browser.siteaccess.AndroidSiteAccessAudit
import org.lemma.browser.guard.AuditDestination
import org.lemma.browser.guard.NetworkAudit
import org.lemma.browser.guard.NetworkAuditPhase
import java.util.UUID

internal fun provenanceAudit(context: Context, audit: AndroidSiteAccessAudit, current: () -> Boolean): AuditDestination {
    val writer = audit.provenanceWriter { current() }
    val sink = NetworkAudit { decision ->
        writer.record(decision.phase == NetworkAuditPhase.DENIAL, decision.requestId, decision.method, decision.destination)
    }
    val key = audit.provenanceRoute()
    // The pinned GuardedProvenance.forReads derives an independent BF3 route for each read guard.
    // Resume staged denials after process death, even if the owner never starts another lookup.
    // A live run installs the Kit's full read-policy receiver before dispatching its first request.
    for (provider in listOf(true, false)) {
        val route = UUID.nameUUIDFromBytes("provenance-read/$provider/$key".toByteArray(Charsets.UTF_8))
        AuditDestination("b37-$route", NetworkAudit { decision ->
            check(decision.phase == NetworkAuditPhase.DENIAL)
            sink.record(decision)
        }).resume(context)
    }
    return AuditDestination(key, sink).also { it.resume(context) }
}
