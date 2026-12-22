package io.github.mymayankyadav.lemma.browser.drive.workflow

import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

/** No identity is accepted from a route. The installed Drive controller builds this scope from
 * the current enrollment, bound session and single selected native Personal tab. */
internal data class WorkflowSeat(
    val owner: String, val device: String, val task: String, val session: String,
    val generation: Long, val tab: String, val profile: String, val tabVersion: Long,
) {
    init {
        require(listOf(owner, device, session).all { UUID.fromString(it).toString() == it })
        require(task.matches(Regex("[A-Za-z0-9_-]{8,96}")) && tab.matches(opaqueId))
        require(generation in 1..Int.MAX_VALUE.toLong() && tabVersion in 1..Int.MAX_VALUE.toLong() && profile == "personal")
    }

    fun arguments() = JSONObject().put("browser_session_ref", session).put("generation", generation)
        .put("tab_ref", tab).put("profile", profile).put("tab_version", tabVersion)

    fun matches(value: JSONObject) = value.text("browser_session_ref") == session &&
        value.number("generation") == generation && value.text("tab_ref") == tab &&
        value.text("profile") == profile && value.number("tab_version") == tabVersion
}

internal data class WorkflowChoice(
    val run: String, val plan: String, val revision: Long, val state: String, val epoch: Long, val version: Long,
    val ownerPaused: Boolean, val canResume: Boolean,
) {
    init {
        require(UUID.fromString(run).toString() == run && plan.matches(Regex("[A-Za-z][A-Za-z0-9_.-]{0,63}")))
        require(revision in 1..Int.MAX_VALUE.toLong() && epoch <= Int.MAX_VALUE && version <= Int.MAX_VALUE)
        require(!ownerPaused || state == "paused")
        require(!canResume || ownerPaused)
        require(state in setOf("running", "waiting", "pending", "needs_owner", "paused", "needs_reconciliation"))
    }

    companion object {
        fun read(row: JSONObject) = WorkflowChoice(row.text("run_id"), row.text("plan_id"), row.number("revision"),
            row.text("state"), row.number("epoch"), row.number("version"),
            row.get("owner_paused") as Boolean, row.get("can_resume") as Boolean)
    }
}

/** The only external calls this executor can make. Owner controls are independent of worker claims. */
internal interface WorkflowDevicePort {
    fun signed(operation: String, args: JSONObject, current: () -> Boolean): JSONObject?
    fun ownerPause(run: String, epoch: Long, version: Long, paused: Boolean, current: () -> Boolean): Boolean
    fun ownerStop(run: String, epoch: Long): Boolean
    /** The owner stopped this run and Core has not confirmed it yet. Such a run is never offered again. */
    fun stopping(run: String): Boolean = false
}

internal class WorkflowDiscovery(
    private val seat: WorkflowSeat,
    private val port: WorkflowDevicePort,
    private val nativeCurrent: (participant: String?) -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private var offered = emptyList<WorkflowChoice>()

    fun list(): List<WorkflowChoice> {
        offered = emptyList()
        fun current() = nativeCurrent(null)
        if (!current()) return emptyList()
        val reply = port.signed("workflow_list", seat.arguments(), ::current) ?: return emptyList()
        val items = reply.rows("runs").map(WorkflowChoice::read)
        require(items.size <= 100 && items.distinctBy { it.run }.size == items.size)
        if (!current()) return emptyList()
        offered = items.filterNot { port.stopping(it.run) }
        return offered
    }

    /** Only a tap on a row returned by this discovery may spend it. A stale tap needs a fresh list. */
    fun resume(choice: WorkflowChoice): Boolean {
        val selected = offered.singleOrNull { it === choice }
        offered = emptyList()
        return selected != null && selected.canResume && !port.stopping(choice.run) && nativeCurrent(null) &&
            port.ownerPause(choice.run, choice.epoch, choice.version, false) { nativeCurrent(null) }
    }

    fun select(choice: WorkflowChoice, journal: () -> JSONObject?): WorkflowDeviceSession? {
        val selected = offered.singleOrNull { it === choice }
        offered = emptyList()
        if (selected == null || port.stopping(choice.run) || !nativeCurrent(null) || choice.ownerPaused ||
            choice.state == "paused") return null
        val request = seat.arguments().put("run_id", choice.run).put("epoch", choice.epoch).put("version", choice.version)
        val row = port.signed("workflow_context", request) { nativeCurrent(null) } ?: return null
        require(seat.matches(row) && WorkflowChoice.read(row) == choice)
        val participant = row.text("participant_ref")
        require(participant.matches(Regex("[A-Za-z0-9_-]{8,96}")) && nativeCurrent(participant))
        val expires = minOf(Instant.parse(row.text("grant_expires")).toEpochMilli(),
            Instant.parse(row.text("deadline")).toEpochMilli())
        require(now() < expires)
        val wire = row.text("program")
        require(wire.length <= 1_048_576 && fingerprint(wire.toByteArray()) == row.text("program_digest"))
        val program = WorkflowProgram(wire)
        require(program.id == choice.plan && program.revision == choice.revision)
        val checkpoint = row.getJSONObject("checkpoint")
        val node = checkpoint.text("node_id")
        require(program.ops.count { it.text("node_id") == node } == 1)
        val versions = row.getJSONObject("versions").let { v ->
            v.keys().asSequence().associateWith { v.number(it) }
        }
        val operations = row.getJSONArray("capabilities").let { a ->
            List(a.length()) { a.get(it) as String }.toSet()
        }
        val stages = row.rows("stages").map(::readStage)
        require(stages.size <= program.budgets.number("writes") + 1 &&
            stages.distinctBy { it.stageRef }.size == stages.size)
        val reconcileOnly = "reconcile" in operations
        if (reconcileOnly && stages.none { it.decisionRef != null && versions[it.alias] == it.expectedVersion + 1 }) return null
        if (!program.admitted(operations, versions, seat)) return null
        val inputRef = row.text("input_ref")
        val bindingId = row.text("binding_id")
        require(listOf(inputRef, bindingId).all { it.matches(handle) })
        // Materialize typed inputs only under the initial lease. Never claim a persisted delivery
        // until its encrypted predecessor is available and its binding has been checked.
        val saved = journal()
        var first: JSONObject? = null
        val inputs = if (saved == null) {
            require(!reconcileOnly && choice.version == 0L && choice.epoch == 0L && choice.state == "running" &&
                checkpoint.text("state") == "running" && node == program.ops.first().text("node_id") &&
                checkpoint.number("steps") == 0L && checkpoint.getJSONArray("loop_path").length() == 0 &&
                checkpoint.text("value_ref") == inputRef)
            first = port.signed("workflow_claim", seat.arguments().put("run_id", choice.run)
                .put("epoch", choice.epoch).put("binding_id", bindingId)) {
                now() < expires && nativeCurrent(participant)
            } ?: return null
            require(RunStamp.read(first) == RunStamp(choice.run, choice.revision, choice.epoch, choice.version) &&
                first.text("binding_id") == bindingId && first.text("plan_id") == choice.plan)
            first.getJSONObject("inputs").copyObject()
        } else {
            require(saved.text("program") == program.digest && saved.text("native_input_ref") == inputRef)
            saved.getJSONObject("cursor").getJSONObject("inputs").copyObject()
        }
        val schema = program.header.rows("input_schema")
        require(sampleProblem(schema, inputs) == null && schema.none { inputs.isNull(it.text("name")) })
        val candidateRefs = program.ops.filter { it.text("kind") == "stage" }.associate { op ->
            val target = op.getJSONObject("document")
            require(target.text("kind") == "input" && schema.single { it.text("name") == target.text("port") }
                .text("value_type") == "document")
            val proposed = inputs.text(target.text("port"))
            require(proposed.matches(handle))
            op.text("alias") to proposed
        }
        val binding = WorkflowBinding(seat.owner, seat.device, seat.task, seat.session, bindingId,
            seat.generation, seat.tab, seat.profile, seat.tabVersion, expires, inputRef, fingerprint(inputs.toString().toByteArray()))
        require(saved == null || saved.text("binding") == binding.pin())
        return WorkflowDeviceSession(seat, port, binding, choice, program, node, participant, now,
            versions, stages, first, inputs, reconcileOnly, candidateRefs) { nativeCurrent(participant) }.takeIf { it.current() }
    }
}

internal data class NativeProjection(
    val node: String, val version: Long, val epoch: Long, val state: String,
    val resource: String, val ownerPaused: Boolean,
)

/** Mutations run on the Drive task's serial worker. The main thread only reads the immutable projection. */
internal class WorkflowDeviceSession(
    private val seat: WorkflowSeat, private val port: WorkflowDevicePort,
    val binding: WorkflowBinding, choice: WorkflowChoice, val program: WorkflowProgram,
    node: String, val participant: String, private val now: () -> Long, val versions: Map<String, Long>,
    stages: List<DriveRevision>, private var first: JSONObject?, private var initial: JSONObject?,
    val reconcileOnly: Boolean, private val candidateRefs: Map<String, String>, private val nativeCurrent: () -> Boolean,
) : WorkflowAuthority {
    val run = choice.run
    private val retired = AtomicBoolean()
    private val epoch = choice.epoch
    private var priorState: String? = null
    private val revisions = stages.associateBy { it.stageRef }.toMutableMap()
    @Volatile private var activeLease: JSONObject? = null
    @Volatile private var candidate: DriveRevision? = null

    fun classifying(ref: String, revision: Int, digest: String, document: String): Boolean {
        val proposal = candidate ?: return false
        val lease = activeLease ?: return false
        val state = projection() ?: return false
        return !state.ownerPaused && state.state == "pending" && state.version == lease.number("version") &&
            now() < Instant.parse(lease.text("lease_until")).toEpochMilli() &&
            proposal.ref == ref && proposal.revision == revision && proposal.digest == digest &&
            candidateRefs[proposal.alias] == document
    }
    val requiresObservation = program.ops.any { it.value("signal") == "page_ready" }

    fun start(runner: WorkflowRunner): Boolean {
        if (!current()) return false
        val saved = runner.status()
        val inputs = initial
        initial = null
        if (saved == null) return inputs != null && runner.start(inputs)
        if (saved.stopPending) return runner.syncStop()
        if (saved.stamp.run != run || saved.stamp.epoch != epoch || saved.state in terminal) return false
        if (!saved.awaitingCommit && saved.stamp.version != snapshot.version && !runner.acknowledgeOwnerResume()) return false
        if (saved.state == "paused" && !runner.resume()) return false
        return !saved.awaitingCommit || runner.flush()
    }

    @Volatile private var snapshot = project(node, choice.version, choice.state, false)

    private fun project(node: String, version: Long, state: String, paused: Boolean): NativeProjection {
        val op = program.ops.single { it.text("node_id") == node }
        return NativeProjection(node, version, epoch, state, op.value("alias") as? String ?: binding.bindingId, paused)
    }

    fun retire() { retired.set(true) }
    fun current() = !retired.get() && now() < binding.expiresAt && nativeCurrent()
    fun projection(): NativeProjection? = snapshot.takeIf { current() }
    private fun args() = seat.arguments().put("run_id", run).put("epoch", epoch).put("binding_id", binding.bindingId)

    override fun claim(run: String, epoch: Long): JSONObject? {
        val before = projection() ?: return null
        if (this.run != run || this.epoch != epoch || before.ownerPaused) return null
        fun valid() = current() && snapshot === before
        val response = first ?: port.signed("workflow_claim", args(), ::valid) ?: return null
        first = null
        response.remove("inputs")
        if (!valid() || RunStamp.read(response) != RunStamp(run, program.revision, epoch, before.version)) return null
        activeLease = response.copyObject()
        return response
    }

    override fun advance(batch: JSONObject): JSONObject? {
        val before = projection() ?: return null
        val from = batch.number("expected_version")
        if (before.ownerPaused || batch.text("run_id") != run || batch.number("epoch") != epoch ||
            batch.text("binding_id") != binding.bindingId || batch.number("revision") != program.revision ||
            before.version !in from..from + 1) return null
        fun valid() = current() && snapshot === before
        val response = port.signed("workflow_advance", seat.arguments().put("batch", batch.copyObject()), ::valid)
            ?: return null
        if (!valid() || response.text("run_id") != run || response.number("epoch") != epoch ||
            response.number("version") != from + 1 || response.text("event_id") != batch.text("event_id") ||
            response.getJSONArray("deliveries").length() != batch.getJSONArray("requests").length()) return null
        activeLease = null
        val next = batch.getJSONObject("checkpoint")
        snapshot = project(next.text("node_id"), from + 1, next.text("state"), false)
        return response
    }

    fun revision(stage: String, decision: String?): DriveRevision? =
        revisions[stage]?.takeIf { current() && it.decisionRef == decision }

    fun effect(call: DriveDispatch, recovering: Boolean): JSONObject? {
        val held = activeLease ?: return null
        val before = projection() ?: return null
        if (before.ownerPaused || RunStamp.read(held) != RunStamp(run, program.revision, epoch, before.version)) return null
        if (!recovering) {
            if (reconcileOnly || call.op.text("kind") == "stage" &&
                candidateRefs[call.op.text("alias")] != call.inputs.value("document")) return null
            val delivery = held.rows("pending").singleOrNull { it.text("delivery_id") == call.delivery } ?: return null
            if (delivery.text("node_id") != call.op.text("node_id") || delivery.text("operation") != action(call.op)) return null
        }
        fun valid() = current() && snapshot === before && activeLease === held && call.current()
        if (!valid()) return null
        val payload = args().put("lease_id", held.text("lease_id")).put("delivery_id", call.delivery)
        val operation = if (recovering) "workflow_reconcile" else "workflow_effect"
        val result = port.signed(operation, payload, ::valid) ?: return null
        if (!valid() || result.text("delivery_id") != call.delivery) return null
        if (result.value("state") == "classifying") {
            val request = readStage(result)
            require(call.op.text("kind") == "stage" && request.alias == call.op.text("alias") &&
                request.expectedVersion == call.op.number("expected_version") && request.decisionRef == null &&
                (candidate == null || candidate == request))
            candidate = request
        }
        return result
    }

    fun accept(call: DriveDispatch, result: JSONObject, runner: WorkflowRunner, recovering: Boolean): Boolean {
        if (!call.current() || result.text("delivery_id") != call.delivery) return false
        val ref = result.text("result_ref")
        require(ref.matches(handle))
        var approved: Boolean? = null
        val receipt = when (call.op.text("kind")) {
            "stage" -> {
                val stage = readStage(result)
                require(ref == stage.stageRef && stage.decisionRef == null && stage.alias == call.op.text("alias") &&
                    stage.expectedVersion == call.op.number("expected_version") &&
                    revisions[stage.stageRef]?.let { it != stage } != true)
                require(candidate == null || candidate == stage)
                candidate = null
                revisions[stage.stageRef] = stage
                stage.stageRef
            }
            "request_approval", "write" -> {
                val stage = checkNotNull(revisions[call.inputs.text("stage")])
                require(result.text("stage_ref") == stage.stageRef && result.text("request_ref") == stage.ref &&
                    result.number("revision") == stage.revision.toLong() && result.text("digest") == stage.digest &&
                    result.text("alias") == stage.alias && result.number("expected_version") == stage.expectedVersion)
                if (call.op.text("kind") == "request_approval") {
                    require(result.text("state") in setOf("approved", "denied"))
                    approved = result.text("state") == "approved"
                    val decision = result.text("decision_ref").also { require(it.matches(handle)) }
                    require(ref == decision && (stage.decisionRef == null || stage.decisionRef == decision))
                    if (approved) revisions[stage.stageRef] = stage.copy(decisionRef = decision)
                    decision
                } else {
                    require(ref == candidateRefs[stage.alias] && result.text("decision_ref") == stage.decisionRef && stage.decisionRef == call.inputs.text("decision"))
                    result.text("receipt_ref").also { require(it.matches(handle)) }
                }
            }
            else -> return false
        }
        return if (recovering) runner.reconcile(call.delivery, JSONObject(), ref, receipt, approved)
            else runner.complete(call.delivery, JSONObject(), ref, receipt, approved)
    }

    fun setPaused(paused: Boolean, before: NativeProjection): Boolean {
        if (!current() || snapshot !== before || before.ownerPaused == paused ||
            before.state in terminal || before.state == "needs_reconciliation") return false
        val restored = if (paused) before.state else priorState ?: return false
        fun valid() = current() && snapshot === before
        if (!port.ownerPause(run, epoch, before.version, paused, ::valid) || !valid()) return false
        activeLease = null
        priorState = if (paused) restored else null
        snapshot = before.copy(version = before.version + 1, state = if (paused) "paused" else restored, ownerPaused = paused)
        return true
    }

    override fun controlReceipt(run: String, fromVersion: Long): JSONObject? {
        val before = projection() ?: return null
        if (this.run != run || fromVersion >= before.version || before.ownerPaused) return null
        fun valid() = current() && snapshot === before
        val receipt = port.signed("workflow_control_receipt", args().put("from_version", fromVersion), ::valid)
        return receipt?.takeIf { valid() && it.number("version") == before.version }
    }

    override fun withdrawInitial(run: String): Boolean =
        run == this.run && epoch == 0L && snapshot.version == 0L && snapshot.state == "running" &&
            stop(run, epoch)

    override fun stop(run: String, epoch: Long): Boolean {
        if (this.run != run || this.epoch != epoch) return false
        retire()
        // Withdrawal remains possible when the tab disappeared or workflows were turned off.
        val confirmed = runCatching {
            if (!nativeCurrent()) false else port.signed("workflow_stop",
                seat.arguments().put("run_id", run).put("epoch", epoch), nativeCurrent)?.number("epoch") == epoch + 1
        }.getOrDefault(false)
        return confirmed || port.ownerStop(run, epoch)
    }
}

private val handle = Regex("[A-Za-z0-9_-]{8,96}")

private fun readStage(row: JSONObject) = DriveRevision(row.text("stage_ref"), row.value("decision_ref") as? String,
    row.text("alias"), row.number("expected_version"), row.text("request_ref"),
    row.number("revision").also { require(it in 1..Int.MAX_VALUE.toLong()) }.toInt(), row.text("digest")).also {
    require(it.stageRef.matches(handle) && it.ref.matches(handle) && it.digest.matches(Regex("[a-f0-9]{64}")))
}

private fun WorkflowProgram.admitted(capabilities: Set<String>, versions: Map<String, Long>, seat: WorkflowSeat): Boolean =
    ops.all { op ->
        when (val kind = op.text("kind")) {
            "start", "branch", "repeat", "end" -> true
            "wait" -> when (op.text("signal")) {
                "time" -> true
                "page_ready" -> {
                    val alias = op.text("alias")
                    val source = resources.getValue(alias)
                    "page_ready" in capabilities && source.text("kind") == "tab" &&
                        versions[alias] == seat.tabVersion && source.number("version") == seat.tabVersion
                }
                else -> false
            }
            "stage", "write" -> {
                val version = versions[op.text("alias")]
                val expected = op.number("expected_version")
                kind in capabilities && version == expected || "reconcile" in capabilities && version == expected + 1
            }
            "request_approval" -> kind in capabilities || "reconcile" in capabilities
            else -> false
        }
    }
