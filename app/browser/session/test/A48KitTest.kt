package io.github.mymayankyadav.lemma.browser.features

import org.lemma.browser.agent.tabs.DriveObservationBinding
import org.lemma.browser.agent.tabs.DriveTabBinding
import org.lemma.browser.agent.tabs.DriveTabProfile
import org.lemma.browser.shell.companion.drive.DriveWorkflowHost
import org.lemma.browser.shell.companion.drive.DriveWorkflowLink
import org.lemma.browser.shell.companion.drive.WorkflowTask

/** Compile the real public B56 link against the app's optional adapter. No Android views are created. */
object A48KitTest {
    @JvmStatic fun main(args: Array<String>) {
        val tab = DriveTabBinding("selected-tab", 7, DriveTabProfile.PERSONAL)
        val binding = DriveObservationBinding("test-task", "preview", "item", 2, tab, 10_000)
        val id = "aabbccdd-0000-4000-8000-000000000001"
        val active = SelectedRunKit.State(id, id, "participant", "session", binding,
            "Preview · read", "RUNNING", 1, 0, false)
        var state: SelectedRunKit.State? = null
        var task = WorkflowTask(binding.taskId, active.session, binding.generation, listOf(active.participant), listOf(tab))
        val actions = mutableListOf<String>()
        val editor = object : SelectedRunKit.Editor {
            override fun current() = state
            override fun stop() { actions.add("stop") }
            override fun pause(paused: Boolean) { actions.add(if (paused) "pause" else "resume") }
            override fun open() { actions.add("open") }
        }
        val api = SelectedRunKit.Api(editor)
        val host = api.host as DriveWorkflowHost
        val link = DriveWorkflowLink(host, { task }, { 900L })
        check(!host.runtimeAvailable() && link.status() == null)
        state = active.copy(selected = "other")
        check(link.status() == null)
        state = active
        val shown = checkNotNull(link.status())
        check(!shown.lostBinding && !shown.canResume && shown.history.isEmpty())
        check(link.status() === shown)
        task = task.copy(activeParticipants = emptyList())
        check(!link.stop(shown) && actions.isEmpty())
        task = task.copy(activeParticipants = listOf(active.participant))
        val recovered = checkNotNull(link.status())
        check(recovered !== shown && !link.open(shown) {})
        check(link.pause(recovered) && !link.pause(recovered))
        state = active.copy(phase = "PAUSED", resume = true, version = 2)
        val paused = checkNotNull(link.status())
        check(!link.stop(recovered) && paused.canResume)
        task = task.copy(liveTabs = listOf(tab.copy(tabVersion = 8)))
        check(!link.resume(paused) && link.status()?.lostBinding == true)
        task = task.copy(liveTabs = listOf(tab))
        check(link.resume(checkNotNull(link.status())))
        state = active.copy(version = 3)
        val resumed = checkNotNull(link.status())
        check(link.open(resumed) { error("Do not refocus a retired view") })
        api.clear()
        check(!link.stop(resumed))
        val latest = checkNotNull(link.status())
        check(link.stop(latest) && !link.stop(latest) && link.status() == null)
        check(actions == listOf("pause", "resume", "open", "stop"))
        println("A48 B56 projection, stale controls, participant, tab, pause, resume, return and Stop passed")
    }
}
