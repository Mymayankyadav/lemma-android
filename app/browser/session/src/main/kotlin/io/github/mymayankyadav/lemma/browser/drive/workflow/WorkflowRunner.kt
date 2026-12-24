package io.github.mymayankyadav.lemma.browser.drive.workflow

import java.time.Instant
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Supplied by authenticated native state, independently of the request. Missing capabilities deny dispatch. */
internal data class LiveWorkflow(
    val binding: WorkflowBinding, val epoch: Long, val programDigest: String,
    val workflows: Boolean = false, val runtime: Boolean = false, val ownerPresent: Boolean = false,
    val activeDevice: Boolean = false, val visibleWatch: Boolean = false, val selectedCount: Int = 0,
    val versions: Map<String, Long> = emptyMap(),
    val serviceVersion: Long? = null, val ownerPaused: Boolean = true,
    val observation: WorkflowObservation? = null, val elapsedMillis: Long = -1,
)

internal class DriveDispatch(
    val delivery: String, val key: String, val attempt: Long, val op: JSONObject, val inputs: JSONObject,
    val resultId: String, val current: () -> Boolean,
)

/** Delivery admission happens at the final native dispatch as well as at claim. No generic execution escape. */
internal interface WorkflowDrive {
    fun live(): LiveWorkflow?
    fun observe(call: DriveDispatch)
    fun transform(call: DriveDispatch)
    fun consult(call: DriveDispatch)
    fun stage(call: DriveDispatch, alias: String, expectedVersion: Long)
    fun revision(stage: String, decision: String?): DriveRevision?
    fun review(call: DriveDispatch)
    fun write(call: DriveDispatch, alias: String, expectedVersion: Long)
    fun notifyOwner(call: DriveDispatch)
    fun cancel()
}

internal data class WorkflowStatus(
    val stamp: RunStamp, val state: String, val reason: String, val awaitingCommit: Boolean,
    val stopPending: Boolean, val deliveries: Set<String>,
)

internal data class ActiveWait(
    val stamp: RunStamp, val alias: String?, val signal: String, val deadlineMillis: Long, val readBudget: Int,
)

internal class WorkflowRunner(
    private val program: WorkflowProgram,
    private val binding: WorkflowBinding,
    private val journal: WorkflowJournal,
    private val core: WorkflowAuthority,
    private val drive: WorkflowDrive,
    private val stops: WorkflowStops? = null,
    private val clock: () -> Long,
) {
    private val interpreter = WorkflowInterpreter(program)
    private val run = journal.run
    private val instance = UUID.randomUUID().toString()
    @Volatile private var stopped = false
    @Volatile private var retired = false
    @Volatile private var lease: Lease? = null

    private fun read(): JSONObject? = journal.read()?.also {
        check(it.text("program") == program.digest && it.text("binding") == binding.pin())
        check(cursor(it).stamp.run == run && cursor(it).stamp.revision == program.revision)
    }

    private fun cursor(record: JSONObject) = Cursor(record.getJSONObject("cursor"))

    fun status(): WorkflowStatus? {
        val row = read() ?: return null
        val cp = cursor(row)
        val pending = row.getJSONObject("deliveries")
        return WorkflowStatus(cp.stamp, if (row.optBoolean("suspended") && cp.status !in terminal) "paused" else cp.status,
            cp.reason, row.has("outbox"), row.optBoolean("stop_pending"),
            pending.keys().asSequence().map { pending.text(it) }.toSet())
    }

    /** Return only the active wait, never argument values, input handles or planned later steps. */
    @Synchronized fun activeWait(): ActiveWait? {
        val row = read() ?: return null
        val cp = cursor(row)
        if (row.has("outbox") || row.optBoolean("suspended") || cp.status != "waiting" || !live(cp)) return null
        val wait = cp.wire.getJSONObject("wait")
        val deadline = minOf(cp.deadline, wait.number("until_ms"), binding.expiresAt,
            cp.frames.minOfOrNull { it.number("deadline_ms") } ?: cp.deadline)
        val remaining = program.budgets.number("reads") - cp.wire.getJSONObject("spent").number("reads")
        return ActiveWait(cp.stamp, wait.value("alias") as? String, wait.text("signal"), deadline, remaining.toInt())
    }

    private fun live(
        cp: Cursor, op: JSONObject? = null, beforeCommit: Long? = null, observation: WorkflowObservation? = null,
    ): Boolean {
        val now = clock()
        if (stopped || retired || now < cp.now || now >= binding.expiresAt || now >= cp.deadline) return false
        val state = runCatching { drive.live() }.getOrNull() ?: return false
        if (!state.workflows || !state.runtime || !state.ownerPresent || !state.activeDevice || !state.visibleWatch ||
            state.selectedCount != 1 || state.epoch != cp.stamp.epoch || state.programDigest != program.digest ||
            state.binding != binding || state.ownerPaused || state.serviceVersion == null ||
            (state.serviceVersion != cp.stamp.version && state.serviceVersion != beforeCommit)) return false
        if (observation != null && !observation.current(state, cp, program)) return false
        if (op != null && op.has("expected_version") &&
            state.versions[op.text("alias")] != op.number("expected_version")) return false
        return !stopped && !retired
    }

    private fun claim(cp: Cursor): Lease? {
        if (!live(cp)) return null
        val held = lease
        if (held != null && held.stamp == cp.stamp && clock() < held.until) return held
        val reply = runCatching { core.claim(run, cp.stamp.epoch) }.getOrNull() ?: return null
        return Lease.verify(reply, program, cp, binding, clock())?.takeIf { live(cp) }?.also { lease = it }
    }

    @Synchronized fun start(inputs: JSONObject): Boolean {
        if (read() != null || UUID.fromString(run).toString() != run) return false
        val snapshot = inputs.toString()
        if (fingerprint(snapshot.toByteArray()) != binding.inputDigest) return false
        val cp = interpreter.start(run, JSONObject(snapshot), clock())
        val claimed = claim(cp) ?: return false
        if (claimed.pending.isNotEmpty()) return false
        cp.wire.put("deadline_ms", minOf(cp.deadline, claimed.deadline, binding.expiresAt))
        val row = JSONObject().put("binding", binding.pin()).put("program", program.digest)
            .put("native_input_ref", binding.inputRef)
            .put("cursor", cp.wire).put("deliveries", JSONObject()).put("issued", JSONObject())
            .put("reviews", JSONObject())
        return !stopped && !retired && journal.replace(0, row)
    }

    @Synchronized fun tick(): Boolean = localEvent("tick")

    @Synchronized fun signal(stamp: RunStamp, signal: String, alias: String?, version: Long?): Boolean {
        if (program.resources[alias]?.text("kind") == "tab") return false
        val event = stamp.event("signal").put("signal", signal)
        if (alias != null) event.put("alias", alias)
        if (version != null) event.put("source_version", version)
        val row = read() ?: return false
        return change(row, event)
    }

    @Synchronized fun observation(sample: WorkflowObservation): Boolean {
        val row = read() ?: return false
        val cp = cursor(row)
        if (!live(cp, observation = sample)) return false
        val event = sample.stamp.event("signal").put("signal", sample.kind).put("alias", sample.alias)
            .put("source_version", program.resources.getValue(sample.alias).number("version"))
        return change(row, event, observation = sample)
    }

    private fun localEvent(kind: String): Boolean {
        val row = read() ?: return false
        return change(row, cursor(row).stamp.event(kind))
    }

    /** Irreversible instance fence on the UI thread, before queuing disk work on session retirement. */
    fun retire() {
        retired = true
        lease = null
    }

    /** Takeover is local and immediate. It neither spends an operation nor manufactures a receipt. */
    fun suspendForOwner(): Boolean {
        val suspended = setSuspended(true)
        drive.cancel()
        return suspended
    }

    @Synchronized fun resume(): Boolean = setSuspended(false)

    private fun setSuspended(value: Boolean): Boolean {
        while (!stopped) {
            val row = read() ?: return false
            val cp = cursor(row)
            val before = row.optJSONObject("outbox")?.number("expected_version")
            if (cp.status in terminal || row.optBoolean("suspended") == value ||
                (!value && !live(cp, beforeCommit = before))) return false
            if (journal.replace(row.number("serial"), row.put("suspended", value).put("fence", row.optLong("fence") + 1))) return true
        }
        return false
    }

    /** Adopt only verified owner controls on an otherwise identical cursor. This does not clear
     * a local takeover, issue a delivery, or infer the status of an in-flight effect. */
    @Synchronized fun acknowledgeOwnerResume(): Boolean {
        val row = read() ?: return false
        val cp = cursor(row)
        if (retired || stopped || row.has("outbox") || cp.status in terminal || cp.status == "paused") return false
        if (cp.status == "needs_reconciliation" ||
            cp.unresolved && row.getJSONObject("issued").length() != 0) return false
        val receipt = runCatching { core.controlReceipt(run, cp.stamp.version) }.getOrNull() ?: return false
        val next = cp.afterOwnerControls(receipt, program, binding) ?: return false
        if (!live(next)) return false
        val fresh = runCatching { core.claim(run, next.stamp.epoch) }.getOrNull() ?: return false
        val held = Lease.verify(fresh, program, next, binding, clock()) ?: return false
        if (!live(next) || clock() >= held.until) return false
        row.put("cursor", next.wire).put("fence", row.optLong("fence") + 1)
        if (!journal.replace(row.number("serial"), row)) return false
        lease = held
        return true
    }

    /** Only authenticated Drive results enter here. Delayed/duplicate callbacks must name their original delivery. */
    @Synchronized fun complete(
        delivery: String, values: JSONObject, resultRef: String, receipt: String? = null, approved: Boolean? = null,
    ): Boolean = reply(delivery, "success", values, resultRef, receipt, approved, false)

    /** Recovered receipts are obtained by explicit native reconciliation against the original delivery.
     * A process restart or owner takeover invalidates the previous transport callback. */
    @Synchronized fun reconcile(
        delivery: String, values: JSONObject, resultRef: String, receipt: String, approved: Boolean? = null,
    ): Boolean {
        if (receipt.isBlank()) return false
        return reply(delivery, "success", values, resultRef, receipt, approved, false, recovered = true)
    }

    @Synchronized fun uncertain(delivery: String): Boolean =
        reply(delivery, "uncertain", null, null, null, null, false)

    @Synchronized fun failed(delivery: String, confirmedRetryableRead: Boolean): Boolean =
        reply(delivery, "failure", null, null, null, null, confirmedRetryableRead)

    private fun reply(
        delivery: String, kind: String, values: JSONObject?, resultRef: String?,
        receipt: String?, approved: Boolean?, retryable: Boolean, recovered: Boolean = false,
    ): Boolean {
        val row = read() ?: return false
        val cp = cursor(row)
        if (cp.status in terminal || row.optBoolean("suspended") || row.has("outbox")) return false
        val ticket = cp.pending.singleOrNull {
            row.getJSONObject("deliveries").value(it.text("key")) == delivery
        } ?: return false
        // A process may have died after the server claimed a delivery and before the local handoff.
        // Only a trusted reconciliation (or recording uncertainty) can account for such a delivery.
        val issued = row.getJSONObject("issued").optJSONObject(delivery)
        if (!recovered && kind != "uncertain" &&
            (issued == null || issued.value("instance") != instance || issued.number("fence") != row.optLong("fence") ||
                clock() >= issued.number("expires"))) {
            if (clock() >= cp.deadline) localEvent("tick")
            return false
        }
        val event = cp.stamp.event(kind).put("key", ticket.text("key")).put("attempt", ticket.number("attempt"))
        if (values != null) event.put("values", values)
        if (receipt != null) event.put("receipt", receipt)
        if (approved != null) event.put("approved", approved)
        if (retryable) event.put("retryable", true)
        return change(row, event, delivery, resultRef)
    }

    /** Core associates an approval assignment with the existing Drive request by its ref.
     * Keep its digest, destination and revision pinned locally across review and write. */
    private fun bindReview(row: JSONObject, step: Transition): Boolean {
        val ticket = step.intents.singleOrNull { it.text("operation") == "request_approval" } ?: return true
        val stage = ticket.getJSONObject("inputs").text("stage")
        val card = runCatching { drive.revision(stage, null) }.getOrNull() ?: return false
        val op = program.ops[checkNotNull(step.cursor.pc)]
        val source = program.ops.singleOrNull { it.text("node_id") == op.text("staged_by") } ?: return false
        if (card.stageRef != stage || card.decisionRef != null || card.alias != source.text("alias") ||
            card.expectedVersion != source.number("expected_version") || card.revision <= 0 ||
            !card.ref.matches(Regex("[A-Za-z0-9_-]{8,96}")) || !card.digest.matches(Regex("[a-f0-9]{64}"))) return false
        ticket.put("approval_ref", card.ref)
        row.getJSONObject("reviews").put(fingerprint(stage.toByteArray()), card.pin())
        return true
    }

    private fun matchingReview(row: JSONObject, ticket: JSONObject): Boolean {
        if (ticket.text("operation") !in setOf("request_approval", "write")) return true
        val inputs = ticket.getJSONObject("inputs")
        val stage = inputs.text("stage")
        val decision = inputs.value("decision") as? String
        val card = runCatching { drive.revision(stage, decision) }.getOrNull() ?: return false
        return card.decisionRef == decision && row.getJSONObject("reviews").value(fingerprint(stage.toByteArray())) == card.pin()
    }

    private fun change(
        row: JSONObject, event: JSONObject, delivery: String? = null, resultRef: String? = null,
        observation: WorkflowObservation? = null,
    ): Boolean {
        val cp = cursor(row)
        if (stopped || cp.status in terminal || row.optBoolean("suspended") || row.has("outbox")) return false
        val step = interpreter.transition(cp, event, clock())
        if (step.cursor === cp) return false
        if (step.cursor.status == "expired") {
            row.put("cursor", step.cursor.wire)
            return journal.replace(row.number("serial"), row).also { if (it) drive.cancel() }
        }
        val held = claim(cp) ?: return false
        if (!bindReview(row, step)) return false
        val accepted = delivery != null && resultRef != null &&
            step.cursor.pending.none { it.text("key") == event.value("key") }
        val outgoing = batch(program, cp, step, binding, held, delivery, resultRef.takeIf { accepted })
        if (!live(cp, observation = observation) || clock() >= held.until) return false
        if (accepted) {
            row.getJSONObject("deliveries").remove(event.text("key"))
            row.getJSONObject("issued").remove(checkNotNull(delivery))
        }
        step.cursor.wire.put("checkpoint_ref", outgoing.text("event_id"))
        row.put("outbox", outgoing).put("cursor", step.cursor.wire)
            .put("leased_checkpoint", held.checkpoint).put("lease_until", held.until)
        if (!journal.replace(row.number("serial"), row)) return false
        return flush()
    }

    /** Reconcile an idempotent event without redispatching an action. Only an expired, uncommitted
     * event can take a fresh lease, and only on the exact predecessor it was calculated from. */
    @Synchronized fun flush(): Boolean {
        val row = read() ?: return false
        val cp = cursor(row)
        val batch = row.optJSONObject("outbox") ?: return false
        val prior = batch.number("expected_version")
        if (row.optBoolean("suspended") || !live(cp, beforeCommit = prior)) return false
        if (clock() >= row.number("lease_until") && !live(cp)) {
            val previous = cp.stamp.copy(version = prior)
            val fresh = runCatching { core.claim(run, previous.epoch) }.getOrNull() ?: return false
            val renewed = Lease.renew(fresh, program, previous, binding, clock(),
                row.getJSONObject("leased_checkpoint")) ?: return false
            if (!live(cp, beforeCommit = prior)) return false
            batch.put("lease_id", renewed.id)
            row.put("lease_until", renewed.until)
            if (!journal.replace(row.number("serial"), row) || !live(cp, beforeCommit = prior)) return false
        }
        val ack = runCatching { core.advance(batch.copyObject()) }.getOrNull() ?: return false
        if (!live(cp) || ack.value("run_id") != run || ack.number("epoch") != cp.stamp.epoch ||
            ack.number("version") != cp.stamp.version || ack.value("event_id") != batch.text("event_id")) return false
        val ids = ack.getJSONArray("deliveries")
        val requests = batch.rows("requests")
        if (requests.size != ids.length()) return false
        val deliveries = row.getJSONObject("deliveries")
        for ((i, request) in requests.withIndex()) {
            val ticket = cp.pending.single { it.number("ordinal") == request.number("ordinal") }
            val id = ids.getString(i)
            if (UUID.fromString(id).toString() != id || deliveries.keys().asSequence().any { deliveries.value(it) == id })
                return false
            val key = ticket.text("key")
            if (deliveries.has(key)) row.getJSONObject("issued").remove(deliveries.text(key))
            deliveries.put(key, id)
        }
        row.remove("outbox")
        row.remove("leased_checkpoint")
        row.remove("lease_until")
        lease = null
        return !stopped && journal.replace(row.number("serial"), row)
    }

    /** A claim returns queued work once. Persist the handoff before calling any native or external code. */
    @Synchronized fun dispatch(): Int {
        val row = read() ?: return 0
        val cp = cursor(row)
        if (stopped || row.has("outbox") || row.optBoolean("suspended") ||
            cp.status !in setOf("pending", "needs_owner")) return 0
        val op = program.ops[checkNotNull(cp.pc)]
        if (!live(cp, op)) return 0
        val held = claim(cp) ?: return 0
        var count = 0
        for (ticket in cp.pending) {
            val key = ticket.text("key")
            val delivery = row.getJSONObject("deliveries").value(key) as? String ?: continue
            val pending = held.pending.singleOrNull { it.value("delivery_id") == delivery } ?: continue
            if (pending.value("node_id") != ticket.text("node_id") || pending.value("operation") != action(op) ||
                pending.number("ordinal") != ticket.number("ordinal") || pending.number("attempt") != ticket.number("attempt") ||
                pending.value("input_ref") != inputRef(ticket) ||
                pending.getJSONArray("loop_path").toString() != ticket.getJSONArray("loop_path").toString()) continue
            val expiry = minOf(held.until, ticket.number("deadline_ms"),
                Instant.parse(pending.text("expires_at")).toEpochMilli())
            val current = read() ?: break
            if (current.has("outbox") || current.optBoolean("suspended") || cursor(current).stamp != cp.stamp ||
                current.getJSONObject("issued").has(delivery) || !live(cp, op) || clock() >= expiry ||
                !matchingReview(current, ticket)) continue
            current.getJSONObject("issued").put(delivery, JSONObject().put("instance", instance)
                .put("fence", current.optLong("fence")).put("expires", expiry))
            if (!journal.replace(current.number("serial"), current)) continue
            val serial = current.number("serial")
            val fence = current.optLong("fence")
            val call = DriveDispatch(delivery, key, ticket.number("attempt"), op.copyObject(),
                ticket.getJSONObject("inputs").copyObject(), ticket.text("result_id")) {
                val latest = read()
                latest != null && latest.number("serial") >= serial && latest.optLong("fence") == fence &&
                    !latest.optBoolean("suspended") &&
                    cursor(latest).stamp == cp.stamp && latest.getJSONObject("issued").has(delivery) &&
                    clock() < expiry && live(cp, op) && matchingReview(latest, ticket)
            }
            if (!call.current()) continue
            try {
                when (op.text("kind")) {
                    "observe" -> drive.observe(call)
                    "transform" -> drive.transform(call)
                    "consult", "parallel" -> drive.consult(call)
                    "stage" -> drive.stage(call, op.text("alias"), op.number("expected_version"))
                    "request_approval" -> drive.review(call)
                    "write" -> drive.write(call, op.text("alias"), op.number("expected_version"))
                    "notify" -> drive.notifyOwner(call)
                    else -> error("Invalid native operation")
                }
                count++
            } catch (_: Exception) {
                uncertain(delivery)
                break
            }
        }
        return count
    }

    /** Reconnect only to a previously claimed delivery, with no dispatch capability. An authenticated
     * result is still required even if the app died between claim and marking the delivery issued. */
    @Synchronized fun recoverable(): DriveDispatch? {
        val row = read() ?: return null
        val cp = cursor(row)
        if (row.has("outbox") || row.optBoolean("suspended") ||
            cp.status !in setOf("pending", "needs_owner", "needs_reconciliation")) return null
        val ticket = cp.pending.singleOrNull() ?: return null
        val op = program.ops[checkNotNull(cp.pc)]
        if (op.text("kind") !in setOf("stage", "request_approval", "write")) return null
        val key = ticket.text("key")
        val delivery = row.getJSONObject("deliveries").value(key) as? String ?: return null
        val held = claim(cp) ?: return null
        // A still queued delivery belongs to normal dispatch. It has no prior outcome to recover.
        if (held.pending.any { it.text("delivery_id") == delivery } &&
            !row.getJSONObject("issued").has(delivery)) return null
        val fence = row.optLong("fence")
        return DriveDispatch(delivery, key, ticket.number("attempt"), op.copyObject(),
            ticket.getJSONObject("inputs").copyObject(), ticket.text("result_id")) {
                val latest = read()
                latest != null && latest.optLong("fence") == fence && cursor(latest).stamp == cp.stamp &&
                    !latest.optBoolean("suspended") && !latest.has("outbox") && live(cp) &&
                    latest.getJSONObject("deliveries").value(key) == delivery && clock() < held.until
            }
    }

    /** Stop is independent of the feature gate, connectivity, an in-flight RPC and the writer monitor. */
    fun stop(): Boolean {
        stopped = true
        lease = null
        // Written first, so that a lost reply or process cannot lose the Stop.
        runCatching { stops?.add(PendingStop(binding.task, binding.device, run)) }
        while (true) {
            val row = read() ?: return false
            val cp = cursor(row)
            if (cp.status in terminal) return false
            val end = interpreter.transition(cp, cp.stamp.event("stop"), clock()).cursor
            row.put("cursor", end.wire).put("stop_pending", true)
            row.remove("outbox")
            row.remove("leased_checkpoint")
            row.remove("lease_until")
            if (journal.replace(row.number("serial"), row)) {
                drive.cancel()
                return true
            }
        }
    }

    @Synchronized fun syncStop(): Boolean {
        // A tap can retire a freshly selected device after its initial claim but before start()
        // wins the journal lock. Do not leave that authenticated service lease running.
        val row = read() ?: return stopped && runCatching { core.withdrawInitial(run) }.getOrDefault(false)
            .also { if (it) confirmStop() }
        val cp = cursor(row)
        if (!row.optBoolean("stop_pending") || cp.status != "stopped") return false
        if (!runCatching { core.stop(run, cp.stamp.epoch - 1) }.getOrDefault(false)) return false
        row.remove("stop_pending")
        return journal.replace(row.number("serial"), row).also { if (it) confirmStop() }
    }

    private fun confirmStop() { runCatching { stops?.confirm(PendingStop(binding.task, binding.device, run)) } }
}
