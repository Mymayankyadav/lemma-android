package io.github.mymayankyadav.lemma.browser.activity

import io.github.mymayankyadav.lemma.browser.activity.ledger.LocalSignal
import io.github.mymayankyadav.lemma.browser.activity.ledger.Selection
import org.lemma.browser.shell.ManualTabView

/** Call once after LocalSites.install when the approved integrated Kit is part of the Android build. */
internal fun installSiteActivityKit(habitGoals: () -> Boolean) {
    checkNotNull(LocalSites.installed).installKit(object : SiteKit {
        override fun enabled() = habitGoals()
        override fun registerHistory(erase: () -> Boolean) = B55SiteAdapter.install(erase)
        override fun attach(
            view: ManualTabView, revision: Long, choices: List<Selection>, current: () -> Boolean,
            emit: (LocalSignal) -> Unit,
        ) = B55SiteAdapter.bind(revision, choices, current, emit, view::bindSiteActivity)
    })
}
