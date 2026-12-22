package io.github.mymayankyadav.lemma.browser.features

import org.lemma.browser.shell.MenuIds
import org.lemma.browser.shell.MenuRegistry

/**
 * The Menu's Drive tasks row. The Kit's own handler works only inside a running Drive window, so the host fills the
 * row. It stays visible when Drive cannot start here, and then says so.
 */
internal class DriveTasksRow(
    private val look: () -> Boolean,
    private val afterMenu: (() -> Unit) -> Unit,
    private val open: () -> Boolean,
    private val tell: (String) -> Unit,
) {
    fun register(registry: MenuRegistry) = registry.register(MenuIds.DriveTasks, { look() }) {
        afterMenu { if (!open()) tell(UNAVAILABLE) }
    }

    companion object {
        const val UNAVAILABLE = "Drive is not available yet for this account or phone."
    }
}
