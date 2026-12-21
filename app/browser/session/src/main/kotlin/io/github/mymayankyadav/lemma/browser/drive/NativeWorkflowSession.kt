package io.github.mymayankyadav.lemma.browser.drive

import io.github.mymayankyadav.lemma.browser.drive.workflow.*
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal interface WorkflowRuntime {
    fun capabilities(): LiveWorkflow?
    fun observationsAvailable(): Boolean
    fun deliver(call: DriveDispatch)
    fun revision(stage: String, decision: String?): DriveRevision?
    fun cancel(run: String)
}

internal data class NativeWait(
    val stamp: RunStamp, val alias: String, val signal: String, val deadlineMillis: Long,
    val freshnessMillis: Long, val readBudget: Int,
)

/** One selected run on the existing Drive serial worker. The owner thread only sees immutable
 * projections. The injected deadline scheduler posts a single bounded wake, never a second writer. */
internal class NativeWorkflowSession(
    val device: WorkflowDeviceSession,
    private val worker: Executor, private val main: Executor,
    private val after: (Long, Runnable) -> Unit, private val elapsed: () -> Long,
    private val report: (String) -> Unit, private val finish: () -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) : WorkflowRuntime {
    private val closed = AtomicBoolean()
    private val scheduled = AtomicLong()
    private val listeners = mutableSetOf<() -> Unit>()
    @Volatile private var executor: WorkflowRunner? = null
    @Volatile private var mounted = false
    @Volatile private var wait: NativeWait? = null
    @Volatile private var evidence: WorkflowObservation? = null
    private var polling: DriveDispatch? = null
    private var recovering = false
    private var last: NativeProjection? = null

    fun classifying(ref: String, revision: Int, digest: String, document: String) =
        !closed.get() && device.classifying(ref, revision, digest, document)

    fun current() = !closed.get() && device.current()

    fun observationPort(enabled: Boolean) {
        mounted = enabled
        if (!enabled && executor != null && device.requiresObservation) end("Tab observations unavailable")
    }

    fun invalidated(listener: () -> Unit): AutoCloseable {
        check(!closed.get())
        listeners.add(listener)
        return AutoCloseable { listeners.remove(listener) }
    }

    private fun notifyChange() = main.execute { listeners.toList().forEach { it() } }

    override fun observationsAvailable() = !closed.get() && device.current() &&
        (executor == null || !device.requiresObservation || mounted)

    override fun capabilities(): LiveWorkflow? {
        val current = device.projection() ?: return null
        if (!observationsAvailable()) return null
        // These positives come only from signed context + current enrolled participant and Gecko
        // seat. AndroidWorkflowHost independently checks the actual visible and unlocked Watch.
        return LiveWorkflow(device.binding, current.epoch, device.program.digest, workflows = true, runtime = true,
            ownerPresent = true, activeDevice = true, visibleWatch = true, selectedCount = 1,
            versions = device.versions, serviceVersion = current.version, ownerPaused = current.ownerPaused,
            observation = evidence, elapsedMillis = elapsed())
    }

    fun attach(runner: WorkflowRunner) {
        check(executor == null)
        executor = runner
        if (!observationsAvailable()) return end("This run needs a live tab observation")
        enqueue {
            if (!device.start(runner)) return@enqueue end("Run unavailable. Reopen the task to recheck access.")
            pump(runner)
        }
    }

    private fun enqueue(body: () -> Unit) {
        if (closed.get()) return
        worker.execute {
            if (closed.get()) return@execute
            try {
                if (!device.current()) end("Drive authorization changed") else body()
            } catch (_: Exception) {
                end("Run interrupted. Check its last receipt before continuing.")
            }
        }
    }

    private fun schedule(delay: Long) {
        val token = scheduled.incrementAndGet()
        after(delay.coerceIn(1L, 30_000L), Runnable {
            if (token == scheduled.get() && !closed.get()) enqueue {
                if (token == scheduled.get()) pump(checkNotNull(executor))
            }
        })
    }

    fun waiting(): NativeWait? = wait?.takeIf {
        mounted && observationsAvailable() && now() < it.deadlineMillis &&
            device.projection()?.let { p -> !p.ownerPaused && p.version == it.stamp.version } == true
    }

    fun observation(sample: WorkflowObservation) = enqueue {
        val current = waiting() ?: return@enqueue
        if (sample.stamp != current.stamp || sample.alias != current.alias || sample.kind != current.signal) return@enqueue
        val runner = checkNotNull(executor)
        evidence = sample
        try { runner.observation(sample) } finally { evidence = null }
        pump(runner)
    }

    fun pause(paused: Boolean) {
        val before = device.projection() ?: return
        enqueue {
            val runner = checkNotNull(executor)
            if (!device.setPaused(paused, before)) {
                main.execute { report("The run changed. Recheck its current state.") }
                return@enqueue
            }
            scheduled.incrementAndGet()
            wait = null
            notifyChange()
            if (paused) return@enqueue
            if (!runner.acknowledgeOwnerResume()) return@enqueue end("Resume needs a fresh checkpoint")
            pump(runner)
        }
    }

    override fun revision(stage: String, decision: String?) = device.revision(stage, decision)

    override fun deliver(call: DriveDispatch) {
        check(call.op.text("kind") in setOf("stage", "request_approval", "write"))
        check(polling == null && call.current())
        polling = call
        recovering = false
        pollDelivery(checkNotNull(executor))
    }

    private fun pollDelivery(runner: WorkflowRunner) {
        val call = polling ?: return
        val reply = device.effect(call, recovering)
        if (reply != null && reply.value("state") in setOf("waiting", "classifying")) {
            // On the first acknowledged handoff retire the write route. All later checks can
            // only recover an existing result and cannot create another manager assignment.
            recovering = true
            polling = runner.recoverable() ?: call
            return
        }
        polling = null
        if (reply == null || !device.accept(call, reply, runner, recovering)) {
            runner.uncertain(call.delivery)
            end("Outcome unconfirmed. Reconcile the original delivery.")
        }
    }

    private fun pump(runner: WorkflowRunner) {
        if (closed.get()) return
        val prior = device.projection() ?: return end("Drive authorization changed")
        if (prior.ownerPaused) return
        val status = runner.status() ?: return end("Missing native checkpoint")
        when {
            status.awaitingCommit -> if (!runner.flush()) return end("Waiting for a confirmed checkpoint")
            status.state == "running" -> if (!runner.tick()) return end("The run needs a fresh lease")
            status.state == "waiting" -> runner.tick()
            status.state in setOf("pending", "needs_owner", "needs_reconciliation") -> {
                if (polling != null) pollDelivery(runner)
                else if (device.reconcileOnly || runner.dispatch() == 0) {
                    polling = runner.recoverable() ?: return end("Pending delivery needs a fresh review")
                    recovering = true
                    pollDelivery(runner)
                }
            }
            else -> return end("Run " + status.state.replace('_', ' '))
        }
        if (closed.get()) return
        val active = runner.activeWait()
        val projection = device.projection() ?: return end("Drive authorization changed")
        val beforeWait = wait
        wait = active?.takeIf { it.alias != null && it.signal == "page_ready" && it.readBudget > 0 }?.let {
            NativeWait(it.stamp, checkNotNull(it.alias), it.signal, it.deadlineMillis, 2_000, it.readBudget)
        }
        if (last != projection || beforeWait != wait) {
            last = projection
            notifyChange()
        }
        when {
            projection.state in terminal -> end("Run " + projection.state)
            active != null -> schedule(active.deadlineMillis - now())
            polling != null -> schedule(1_500)
            else -> schedule(1)
        }
    }

    private fun end(message: String) {
        if (!closed.compareAndSet(false, true)) return
        scheduled.incrementAndGet()
        wait = null
        device.retire()
        main.execute {
            listeners.toList().forEach { it() }
            listeners.clear()
            report(message)
            finish()
        }
    }

    override fun cancel(run: String) {
        if (device.run != run || !closed.compareAndSet(false, true)) return
        scheduled.incrementAndGet()
        wait = null
        device.retire()
        main.execute {
            listeners.toList().forEach { it() }
            listeners.clear()
        }
    }
}
