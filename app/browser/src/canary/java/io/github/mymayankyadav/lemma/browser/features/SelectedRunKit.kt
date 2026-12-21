package io.github.mymayankyadav.lemma.browser.features

import java.lang.reflect.Proxy
import org.lemma.browser.agent.tabs.DriveObservationBinding
import org.lemma.browser.approvals.DriveChrome
import org.lemma.browser.core.resources.LocalResourceTabs
import org.lemma.browser.shell.companion.drive.DriveTaskCompanionHost
import org.lemma.browser.shell.companion.drive.DriveTaskRef

/**
 * The A43 parent ships B54. Resolve only B56's public interface, once, on the Companion that owns
 * the task. A missing interface or mount keeps Search on the web run page. No identifiers, classes
 * or method names from core are used to choose an API.
 */
internal class SelectedRunKit private constructor(
    private val companion: DriveTaskCompanionHost,
    private val editor: Editor,
) : AutoCloseable {
    data class State(
        val selected: String, val run: String, val participant: String, val session: String,
        val binding: DriveObservationBinding, val label: String, val phase: String,
        val version: Long, val epoch: Long, val resume: Boolean,
    )

    interface Editor {
        fun current(): State?
        fun stop()
        fun pause(paused: Boolean)
        fun open()
    }

    private val api = Api(editor)
    private val mount = companion.javaClass.getMethod("mountWorkflowBar", DriveChrome::class.java,
        DriveTaskRef::class.java, String::class.java)
    private var chrome: DriveChrome? = null
    private var task: DriveTaskRef? = null
    private var session: String? = null
    private var bar: AutoCloseable? = null

    init {
        companion.javaClass.getMethod("bindWorkflows", api.type, LocalResourceTabs::class.java)
            .invoke(companion, api.host, null)
    }

    fun mounted(taskId: String, sessionRef: String) =
        bar != null && task?.value == taskId && session == sessionRef

    fun attach(view: DriveChrome, ref: DriveTaskRef, sessionRef: String) {
        if (chrome === view && mounted(ref.value, sessionRef)) return
        close()
        bar = runCatching { mount.invoke(companion, view, ref, sessionRef) as AutoCloseable }.getOrNull() ?: return
        chrome = view
        task = ref
        session = sessionRef
    }

    override fun close() {
        api.clear()
        bar?.close()
        bar = null
        chrome = null
        task = null
        session = null
    }

    companion object {
        fun bind(companion: DriveTaskCompanionHost, editor: Editor) =
            runCatching { SelectedRunKit(companion, editor) }.getOrNull()
    }

    /** Only the two immutable B56 projections cross this boundary. No history or draft authority. */
    internal class Api(private val editor: Editor) {
        private fun lookup(name: String) = Class.forName("org.lemma.browser.shell.companion.drive.$name")
        private val text = String::class.java
        private val number = Long::class.javaPrimitiveType!!
        private val flag = Boolean::class.javaPrimitiveType!!
        private val observation = DriveObservationBinding::class.java
        private val owner = lookup("WorkflowOwner").getConstructor(text, text, number, text)
        private val phase = checkNotNull(lookup("WorkflowPhase").enumConstants).associateBy { (it as Enum<*>).name }
        private val run = lookup("WorkflowRun").getConstructor(text, number, owner.declaringClass,
            observation, text, lookup("WorkflowPhase"), lookup("WorkflowFile"))
        private val selection = lookup("WorkflowSelection").getConstructor(owner.declaringClass, number,
            text, observation, flag, text, flag)
        val type = lookup("DriveWorkflowHost")
        private var revision = 0L
        private var state: State? = null
        private var selected: Any? = null
        private var displayed: Any? = null

        fun clear() {
            state = null
            selected = null
            displayed = null
        }

        private fun refresh() {
            val current = editor.current()
            if (state == current) return
            clear()
            if (current == null || current.run != current.selected) return
            val binding = current.binding
            val who = owner.newInstance(binding.taskId, current.session, binding.generation, current.participant)
            revision++
            val status = phase[current.phase] ?: return
            selected = selection.newInstance(who, revision, current.selected, binding, current.resume, null, false)
            displayed = run.newInstance(current.run, revision, who, binding, current.label, status, null)
            state = current
        }

        val host: Any = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { proxy, method, args ->
            when (method.name) {
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "Selected Drive run"
                "history" -> emptyList<Any>()
                "draftFromHistory" -> null
                else -> {
                    refresh()
                    when (method.name) {
                        "workflowsEnabled", "runtimeAvailable" -> state != null
                        "selection" -> selected
                        "editorRun" -> displayed
                        else -> {
                            // The link checked the snapshot at tap. Re-check identity after its final read.
                            val current = state
                            if (current != null && args?.firstOrNull() === displayed) {
                                when (method.name) {
                                    "stop" -> editor.stop()
                                    "pause" -> editor.pause(true)
                                    "resumeOnCurrentTab" -> if (current.resume && args?.getOrNull(1) == current.binding)
                                        editor.pause(false)
                                    // A43 leaves the browser. No return callback may refocus a retired view.
                                    "openRun" -> editor.open()
                                }
                            }
                            null
                        }
                    }
                }
            }
        }
    }
}
