package io.github.mymayankyadav.lemma.browser.features

import org.lemma.browser.shell.MenuContext
import org.lemma.browser.shell.MenuIds
import org.lemma.browser.shell.MenuRegistry
import org.lemma.browser.shell.MenuTarget
import org.lemma.browser.shell.V12BrowserOverflow

/** The Menu's Drive tasks row, with the Kit's own registry and its v12 order. */
object A51DriveTasksRowTest {
    private val page = MenuContext(MenuTarget.PAGE, false, url = "https://example.org/")

    @JvmStatic fun main(args: Array<String>) {
        val registry = MenuRegistry()
        fun offered(context: MenuContext = page) =
            V12BrowserOverflow.moreActions(registry.actions(context)).map { it.label }
        // The Kit's own rule: nothing encloses the tabs on a phone.
        registry.register(MenuIds.DriveTasks, { false }) { error("The Kit's handler ran") }
        check("Drive tasks" !in offered())

        var look = true
        var drive = true
        var opened = 0
        val told = mutableListOf<String>()
        val waiting = mutableListOf<() -> Unit>()
        DriveTasksRow({ look }, { waiting += it }, { if (drive) opened++; drive }, { told += it }).register(registry)
        check("Drive tasks" in offered()) { "More tools has no Drive tasks row" }
        check("Drive tasks" !in offered(page.copy(isPrivate = true))) { "A private tab offered Drive tasks" }

        // The Kit closes its menu dialog just before it runs the row.
        check(registry.perform(MenuIds.DriveTasks, page) && opened == 0 && waiting.size == 1)
        waiting.removeFirst()()
        check(opened == 1 && told.isEmpty())

        // Without Drive the row stays and says so, without a reason from the server.
        drive = false
        check("Drive tasks" in offered() && registry.perform(MenuIds.DriveTasks, page))
        waiting.removeFirst()()
        check(opened == 1 && told == listOf("Drive is not available yet for this account or phone."))

        look = false
        check("Drive tasks" !in offered() && !registry.perform(MenuIds.DriveTasks, page) && waiting.isEmpty())
        println("A51_DRIVE_TASKS_ROW_PASS")
    }
}
