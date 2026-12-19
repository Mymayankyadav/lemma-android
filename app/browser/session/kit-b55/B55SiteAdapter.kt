package io.github.mymayankyadav.lemma.browser.activity

import io.github.mymayankyadav.lemma.browser.activity.ledger.LocalSignal
import io.github.mymayankyadav.lemma.browser.activity.ledger.Selection
import org.lemma.browser.shell.activity.SelectedSite
import org.lemma.browser.shell.activity.SiteActivityGrant
import org.lemma.browser.shell.activity.SiteActivityHost
import org.lemma.browser.shell.activity.SiteActivitySignal
import org.lemma.browser.shell.history.HistoryPrivacy

/** Build against the approved B55 source. The legacy pin cannot install a site activity capability. */
internal object B55SiteAdapter {
    fun install(erase: () -> Boolean): AutoCloseable = HistoryPrivacy.install(erase)

    fun bind(
        revision: Long, choices: List<Selection>, current: () -> Boolean, emit: (LocalSignal) -> Unit,
        attach: (SiteActivityGrant, SiteActivityHost) -> AutoCloseable?,
    ): AutoCloseable? {
        if (choices.isEmpty() || !current()) return null
        val grant = SiteActivityGrant(revision, choices.map {
            SelectedSite(it.alias, it.hostname, it.subdomains, it.visits, it.active)
        })
        return attach(grant, object : SiteActivityHost {
            override fun habitGoalsEnabled() = current()
            override fun runtimeAvailable() = current()
            override fun grantedRevision() = revision.takeIf { current() }
            override fun onSignal(signal: SiteActivitySignal) {
                if (!current()) return
                emit(when (signal) {
                    is SiteActivitySignal.Visit -> LocalSignal.Visit(signal.alias, signal.atMillis)
                    is SiteActivitySignal.Active -> LocalSignal.Active(signal.alias, signal.startMillis, signal.endMillis)
                    is SiteActivitySignal.Gap -> LocalSignal.Gap(signal.alias, signal.startMillis, signal.endMillis)
                })
            }
        })
    }
}
