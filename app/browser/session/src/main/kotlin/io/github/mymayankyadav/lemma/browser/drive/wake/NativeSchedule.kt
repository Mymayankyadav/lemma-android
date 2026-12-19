package io.github.mymayankyadav.lemma.browser.drive.wake

import io.github.mymayankyadav.lemma.browser.drive.workflow.*

internal interface ScheduleSource : WakeAuthority {
    val owner: String
    fun enabled(): Boolean
    fun online(): Boolean
    fun quietUntil(): Long?
    fun alertsAllowed(): Boolean
    fun personalGrantAgeMs(ticket: WakeTicket): Long? = null
}

internal data class ScheduleView(
    val tickets: List<WakeTicket>,
    val needsInput: Int,
    val unsupported: Int,
    val notifications: Boolean,
)

/** Only a current, signed-in Personal seat can register a schedule. The service computes calendar slots
 * and checks the original owner approval. The phone has no plan inputs and cannot change a due time. */
internal class NativeSchedule(
    val seat: WorkflowSeat,
    private val port: WorkflowDevicePort,
    private val current: (participant: String?) -> Boolean,
    private val elapsed: () -> Long,
    private val wall: () -> Long = System::currentTimeMillis,
) : ScheduleSource, AutoCloseable {
    private data class Slot(val approval: ScheduledStart, val active: Boolean)
    private data class Reply(val slots: List<Slot>, val view: ScheduleView)
    private data class Alerts(val until: Long, val quietUntil: Long?)
    private val policies = setOf("skip", "keep_one")
    @Volatile private var consent = false
    @Volatile private var alerts: Alerts? = null
    @Volatile private var retired = false
    @Volatile private var verifiedUntil = -1L

    override val owner = seat.owner
    override fun enabled() = !retired && current(null)
    override fun online() = enabled() && (verifiedUntil > elapsed() || fetch() != null)
    override fun quietUntil() = alerts?.quietUntil
    override fun alertsAllowed() = consent && (alerts?.until ?: -1) > elapsed() && enabled()
    fun optedIn() = consent
    fun optIn(allow: Boolean) { consent = allow && enabled() && (alerts?.until ?: -1) > elapsed() }

    private fun decode(row: org.json.JSONObject): Slot {
        val participant = row.text("participant_ref")
        val binding = row.text("binding_id")
        val input = row.text("input_ref")
        require(binding == seat.session && input.matches(Regex("[0-9a-f]{64}")) && current(participant))
        val active = row.text("active")
        require(active in policies && active == row.text("policy") && row.text("missed") in policies)
        val identity = listOf(seat.owner, seat.device, seat.task, seat.session, seat.generation, seat.tab,
            seat.tabVersion, seat.profile, participant, binding, input).joinToString("\n")
        val ticket = WakeTicket(seat.task, row.text("plan_id"), row.number("revision"), seat.generation, 0, 0,
            Need.START, row.number("due_ms"), row.number("deadline_ms"), row.number("grant_expires_ms"),
            fingerprint(identity.toByteArray()), slot = row.text("slot"), latest = row.number("latest_ms"),
            policy = if (active == "skip") ActivePolicy.SKIP else ActivePolicy.KEEP_ONE)
        return Slot(ScheduledStart(ticket, participant, binding, input), row.get("has_active_run") as Boolean)
    }

    private fun fetch(): Reply? = runCatching {
        if (!enabled()) return null
        val started = elapsed()
        alerts = null
        verifiedUntil = -1L
        val data = port.signed("workflow_due", seat.arguments(), ::enabled) ?: return null
        val rows = data.rows("slots")
        val blocked = data.rows("unavailable")
        require(rows.size + blocked.size <= 100)
        val slots = rows.map(::decode)
        val tickets = slots.map { it.approval.ticket }
        require(tickets.distinctBy { it.key }.size == tickets.size)
        val input = blocked.count { row ->
            require(row.number("revision") > 0 && row.text("plan_id").matches(opaqueId))
            when (row.text("reason")) {
                "needs_input" -> true
                "unsupported_trigger", "unsupported_resource" -> false
                else -> error("Unknown schedule status")
            }
        }
        if (!enabled() || elapsed() - started !in 0 until 60_000L) return null
        val notify = data.opt("notifications") == true && data.has("quiet_until_ms")
        val quiet = if (data.value("quiet_until_ms") == null) null else data.number("quiet_until_ms")
        verifiedUntil = started + 60_000L
        alerts = if (notify) Alerts(started + 60_000L, quiet) else null
        Reply(slots, ScheduleView(tickets.sortedBy { it.due }, input, blocked.size - input, notify))
    }.getOrNull()

    fun discover() = fetch()?.view

    override fun access(ticket: WakeTicket): Authorization {
        if (!enabled() || ticket.task != seat.task || ticket.generation != seat.generation) return Authorization.REVOKED
        if (ticket.need == Need.START) {
            val fresh = fetch() ?: return Authorization.OFFLINE
            val slot = fresh.slots.singleOrNull { it.approval.ticket == ticket } ?: return Authorization.REVOKED
            return if (slot.active) Authorization.ACTIVE_RUN else Authorization.CURRENT
        }
        if (ticket.need != Need.WATCH) return Authorization.REVOKED
        val reply = port.signed("workflow_list", seat.arguments(), ::enabled) ?: return Authorization.OFFLINE
        val choice = reply.rows("runs").map(WorkflowChoice::read).singleOrNull { it.run == ticket.run }
            ?: return Authorization.RECONCILE
        return when {
            !enabled() || choice.epoch != ticket.epoch || choice.plan != ticket.plan ||
                choice.revision != ticket.revision -> Authorization.REVOKED
            choice.ownerPaused -> Authorization.PAUSED
            choice.version != ticket.version || choice.state == "needs_reconciliation" -> Authorization.RECONCILE
            else -> Authorization.CURRENT
        }
    }

    override fun start(ticket: WakeTicket): Boolean {
        if (ticket.need != Need.START || !enabled() || ticket.expired(wall()) != null || wall() < ticket.due)
            return false
        val slot = fetch()?.slots?.singleOrNull { it.approval.ticket == ticket && !it.active } ?: return false
        fun live() = !retired && current(slot.approval.participant) &&
            wall() >= ticket.due && ticket.expired(wall()) == null
        return slot.approval.submit(ticket, wall()) { approved ->
            if (!live()) return@submit null
            val args = seat.arguments().put("plan_id", approved.text("p_plan"))
                .put("revision", approved.number("p_revision")).put("slot", approved.text("p_slot"))
            val receipt = port.signed("workflow_schedule_start", args, ::live) ?: return@submit null
            if (live() && receipt.length() == 1) receipt.text("run_id") else null
        }
    }

    // The schedule receipt carries no public Lookup grant or Personal tab grant age.
    override fun publicLookup(ticket: WakeTicket) = false

    override fun close() {
        retired = true
        consent = false
        alerts = null
    }
}
