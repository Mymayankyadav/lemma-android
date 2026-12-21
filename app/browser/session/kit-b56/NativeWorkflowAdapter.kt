package io.github.mymayankyadav.lemma.browser.journey

import io.github.mymayankyadav.lemma.browser.drive.NativeWait
import io.github.mymayankyadav.lemma.browser.drive.NativeWorkflowSession
import io.github.mymayankyadav.lemma.browser.drive.workflow.WorkflowObservation
import java.util.concurrent.CompletableFuture
import org.lemma.browser.agent.tabs.*
import org.lemma.browser.shell.companion.drive.*

/** Minimal, content-free callback from a native B53 page read. No DOM selector or action authority. */
internal data class ReadyPage(
    val binding: DriveObservationBinding, val revision: String?, val sampled: Long, val freshUntil: Long,
    val reads: Int, val pageReady: Boolean,
)

/** A single authorized Personal Watch, native runner and Companion participant. All callbacks run on UI. */
internal class NativeWorkflowAdapter(
    private val session: NativeWorkflowSession,
    private val approved: () -> Boolean,
    private val elapsed: () -> Long,
    private val now: () -> Long,
    private val open: (String) -> Unit,
    private val withdraw: () -> Unit,
) : DriveWorkflowHost, DriveObservationHost {
    private val device = session.device
    private val target = device.binding
    private val owner = WorkflowOwner(target.task, target.session, target.generation, device.participant)
    private val until = Math.addExact(elapsed(), (target.expiresAt - now()).coerceAtLeast(0))
    private var consumed = 0
    private var attached = false

    override val taskId = target.task

    fun approvedKit() = runCatching {
        target.profile == DriveTabProfile.PERSONAL.wireName && target.tabVersion > 0 && now() < target.expiresAt &&
            elapsed() < until && approved() && session.current()
    }.getOrDefault(false)

    fun lease(): ControlLease? {
        if (!approvedKit()) return null
        val state = device.projection() ?: return null
        if (state.state !in setOf("running", "pending", "waiting", "needs_owner", "paused") ||
            (state.state == "paused") != state.ownerPaused) return null
        return ControlLease(owner, device.run, state.node, state.resource,
            DriveTabBinding(target.tab, target.tabVersion, DriveTabProfile.PERSONAL),
            state.version, state.epoch, state.version, until)
    }

    private fun ControlLease.binding() = DriveObservationBinding(owner.taskId, step, resource,
        owner.generation, tab, expiresAtElapsed)

    override fun workflowsEnabled() = approvedKit()
    override fun runtimeAvailable() = lease() != null && session.observationsAvailable()
    override fun current() = lease()?.binding()
    override fun onInvalidated(listener: () -> Unit) = session.invalidated(listener)

    override fun selection(): WorkflowSelection? {
        val lease = lease() ?: return null
        val state = device.projection()?.takeIf { it.version == lease.version } ?: return null
        return WorkflowSelection(owner, lease.selectionRevision, device.run, lease.binding(), state.ownerPaused)
    }

    override fun editorRun(): WorkflowRun? {
        val lease = lease() ?: return null
        val state = device.projection()?.takeIf { it.version == lease.version } ?: return null
        val phase = when {
            state.ownerPaused -> WorkflowPhase.PAUSED
            state.state == "running" -> WorkflowPhase.RUNNING
            else -> WorkflowPhase.WAITING
        }
        return WorkflowRun(device.run, state.version, owner, lease.binding(), state.node, phase)
    }

    override fun pause(run: WorkflowRun) {
        if (run == editorRun() && run.phase != WorkflowPhase.PAUSED) session.pause(true)
    }

    override fun resumeOnCurrentTab(run: WorkflowRun, current: DriveObservationBinding) {
        if (run == editorRun() && run.phase == WorkflowPhase.PAUSED && current == this.current()) session.pause(false)
    }

    override fun openRun(run: WorkflowRun, returned: () -> Unit) {
        if (run == editorRun()) WorkflowRoute.run(taskId, run.id)?.let(open)
    }

    override fun stop(run: WorkflowRun) {
        if (run.owner == owner && run.id == device.run) withdraw()
    }

    // The runner has no opt-in history grant. Showing a step never grants capture or drafting.
    override fun draftFromHistory(selection: WorkflowSelection, orderedIds: List<String>) = Unit

    fun attachWaits(controller: DriveObservations) = observe { binding, deadline, freshness, budget ->
        val read = controller.waitFor(binding, DriveWait.PageReady, deadline, freshness, budget)
        val result = read.thenApply { sample ->
            ReadyPage(sample.binding, sample.sourceRevision, sample.sampledAtMillis, sample.freshUntilMillis,
                sample.readCount, sample.kind == DriveSignalKind.PAGE_READY && sample.invalidation == null)
        }
        result.whenComplete { _, _ -> if (result.isCancelled) read.cancel(false) }
        result
    }

    internal fun observe(
        read: (DriveObservationBinding, Long, Long, Int) -> CompletableFuture<ReadyPage>,
    ): AutoCloseable {
        check(!attached && approvedKit())
        var pending: CompletableFuture<ReadyPage>? = null
        var prior: NativeWait? = null
        fun refresh() {
            if (!attached) return
            val wait = session.waiting()?.takeIf { approvedKit() }
            if (wait == prior) return
            prior = wait
            pending?.cancel(false)
            pending = null
            val lease = lease() ?: return
            if (wait == null || wait.signal != "page_ready" || wait.alias != lease.resource ||
                wait.stamp.run != lease.run || wait.stamp.epoch != lease.epoch || wait.stamp.version != lease.version ||
                wait.stamp.revision != device.program.revision || wait.freshnessMillis <= 0) return
            val binding = lease.binding()
            val remaining = minOf(wait.deadlineMillis, target.expiresAt) - now()
            val budget = wait.readBudget - consumed
            if (remaining <= 0 || budget <= 0) return
            val deadline = minOf(until, Math.addExact(elapsed(), remaining))
            // Reserve the full allowance until a counted result arrives. Unknown reads cannot be replayed.
            consumed += budget
            val job = read(binding, deadline, wait.freshnessMillis, budget)
            pending = job
            job.whenComplete { sample, error ->
                if (!attached || pending !== job || error != null || sample == null || sample.reads !in 1..budget)
                    return@whenComplete
                pending = null
                consumed -= budget - sample.reads
                val revision = sample.revision?.takeIf { it.isNotBlank() } ?: return@whenComplete
                val clock = elapsed()
                if (!sample.pageReady || sample.binding != binding || !approvedKit() || this.lease() != lease ||
                    prior != wait || session.waiting() != wait || now() >= wait.deadlineMillis ||
                    sample.sampled !in 0..clock || clock >= minOf(sample.freshUntil, deadline) ||
                    sample.freshUntil - sample.sampled > wait.freshnessMillis) return@whenComplete
                session.observation(WorkflowObservation(wait.stamp, taskId, target.generation,
                    target.tab, target.profile, target.tabVersion, lease.step, wait.signal, wait.alias,
                    binding.resourceId, revision, sample.sampled, minOf(sample.freshUntil, deadline)))
            }
        }
        val subscription = session.invalidated(::refresh)
        attached = true
        val close = AutoCloseable {
            if (attached) {
                attached = false
                subscription.close()
                pending?.cancel(false)
                pending = null
                session.observationPort(false)
            }
        }
        try {
            session.observationPort(true)
            refresh()
            return close
        } catch (failed: RuntimeException) {
            close.close()
            throw failed
        }
    }
}
