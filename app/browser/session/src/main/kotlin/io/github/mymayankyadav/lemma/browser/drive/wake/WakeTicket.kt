package io.github.mymayankyadav.lemma.browser.drive.wake

import io.github.mymayankyadav.lemma.browser.drive.workflow.*
import java.util.UUID
import org.json.JSONObject

internal enum class Need { START, WATCH, PUBLIC_LOOKUP, OWNER, WORKSPACE }
internal enum class Reason(val label: String, val alert: Boolean = false, val finished: Boolean = false) {
    SCHEDULED("Waiting for the earliest eligible time"),
    OFF("Workflows are disabled"),
    UNAVAILABLE("Waiting for an authenticated phone connection"),
    CLOCK("Recheck the phone clock"),
    DOZE("Delayed while the phone is idle"),
    RESTRICTED("Delayed by battery restrictions"),
    OFFLINE("Waiting for a connection"),
    LOCKED("Unlock your phone to continue", true),
    WATCH("Return to the approved tab and revalidate", true),
    LOOKUP("Approved public Lookup is unavailable", true),
    OWNER("Review in Inbox", true),
    WORKSPACE("Waiting for an attached workspace"),
    PAUSED("Paused by owner"),
    RECONCILE("Check the previous result before continuing", true),
    SKIPPED("Skipped while another run was active", finished = true),
    REPLACED("A newer pending start replaced this slot", finished = true),
    MISSED("Missed the latest start", true, true),
    EXPIRED("The deadline passed", true, true),
    WITHDRAWN("Permission expired or was withdrawn", true, true),
    CANCELLED("Stopped", finished = true),
    COMPLETE("Reconciled", finished = true),
}

internal enum class ActivePolicy { SKIP, KEEP_ONE }

/** Slot identity matches workflow_occurrences. Waits refer to exactly one run cursor, never a new start. */
internal data class WakeTicket(
    val task: String, val plan: String, val revision: Long, val generation: Long, val epoch: Long,
    val version: Long, val need: Need, val due: Long, val deadline: Long, val grantUntil: Long,
    val binding: String, val run: String? = null, val slot: String? = null, val latest: Long = deadline,
    val policy: ActivePolicy = ActivePolicy.SKIP, val grant: String? = null, val recipe: String? = null,
) {
    init {
        require(task.matches(Regex("[A-Za-z0-9_-]{8,96}")) && plan.matches(Regex("[A-Za-z][A-Za-z0-9_.-]{0,63}")))
        require(revision in 1..Int.MAX_VALUE && generation > 0 && epoch >= 0 && version >= 0)
        require(due in 0..latest && latest in 1..deadline && deadline <= 9_007_199_254_740_991L && grantUntil > 0)
        require(binding.matches(Regex("[a-f0-9]{64}")))
        if (need == Need.START) {
            require(slot != null && slot.matches(opaqueId) && run == null && version == 0L && epoch == 0L)
        } else {
            require(run != null && UUID.fromString(run).toString() == run && slot == null && latest == deadline)
        }
        if (need == Need.PUBLIC_LOOKUP) {
            require(grant != null && UUID.fromString(grant).toString() == grant)
            require(recipe != null && recipe.matches(opaqueId))
        } else require(grant == null && recipe == null)
    }

    val key: String get() {
        val identity = if (run == null) listOf(task, plan, revision, slot) else listOf(task, run)
        return fingerprint(identity.joinToString("\n").toByteArray())
    }
    val route: String get() = if (run == null) "/life?section=workflows" else
        "/life?section=workflows&task=$task&run=$run"
    val cutoff: Long get() = minOf(latest, deadline, grantUntil)
    fun expired(now: Long): Reason? = when {
        now >= deadline -> Reason.EXPIRED
        now >= latest -> Reason.MISSED
        now >= grantUntil -> Reason.WITHDRAWN
        else -> null
    }

    fun encode() = JSONObject().put("task", task).put("plan", plan).put("revision", revision)
        .put("generation", generation).put("epoch", epoch).put("version", version).put("need", need.name)
        .put("due", due).put("deadline", deadline).put("grantUntil", grantUntil).put("binding", binding)
        .put("run", run).put("slot", slot).put("latest", latest).put("policy", policy.name)
        .put("grant", grant).put("recipe", recipe)

    companion object {
        fun decode(row: JSONObject) = with(row) {
            WakeTicket(text("task"), text("plan"), number("revision"), number("generation"), number("epoch"),
                number("version"), Need.valueOf(text("need")), number("due"), number("deadline"),
                number("grantUntil"), text("binding"), value("run") as String?, value("slot") as String?,
                number("latest"), ActivePolicy.valueOf(text("policy")), value("grant") as String?, value("recipe") as String?)
        }

        /** This is a timer hint only. A42 still owns the lease and all state transitions. */
        fun fromCheckpoint(row: JSONObject, binding: WorkflowBinding, program: WorkflowProgram): WakeTicket? {
            if (row.text("binding") != binding.pin() || row.text("program") != program.digest) return null
            val cp = Cursor(row.getJSONObject("cursor"))
            if (cp.status in terminal || cp.stamp.revision != program.revision) return null
            val next = listOfNotNull(
                cp.wire.optJSONObject("wait")?.number("until_ms"),
                cp.frames.minOfOrNull { it.number("deadline_ms") },
                cp.pending.minOfOrNull { it.number("deadline_ms") },
                cp.deadline,
            ).min()
            val need = when {
                cp.status == "needs_reconciliation" || cp.status == "paused" -> Need.OWNER
                else -> Need.WATCH
            }
            return WakeTicket(binding.task, program.id, program.revision, binding.generation, cp.stamp.epoch,
                cp.stamp.version, need, if (need == Need.OWNER) cp.now.coerceAtMost(cp.deadline) else next,
                cp.deadline, binding.expiresAt, binding.pin(), run = cp.stamp.run)
        }
    }
}

internal data class WakeClock(val wall: Long, val elapsed: Long, val boot: Long) {
    init { require(wall >= 0 && elapsed >= 0 && boot >= 0) }

    // Never let a wall clock rollback or a decrease in elapsed time extend a previously observed grant.
    fun advance(previous: WakeClock?): WakeClock {
        if (previous == null) return this
        val delta = if (boot == previous.boot) (elapsed - previous.elapsed).coerceAtLeast(0) else 0L
        return copy(wall = maxOf(wall, Math.addExact(previous.wall, delta)))
    }
}

internal data class DeviceState(
    val clock: WakeClock, val workflows: Boolean = false, val installed: Boolean = false,
    val online: Boolean = false, val awake: Boolean = false, val idle: Boolean = false,
    val restricted: Boolean = false, val notifications: Boolean = false, val quietUntil: Long? = null,
    val foreground: Boolean = false,
)

internal data class WakeItem(
    val ticket: WakeTicket, val reason: Reason = Reason.SCHEDULED,
    val announced: Boolean = false, val acknowledged: Boolean = false,
) {
    // Losing focus, locking, then missing the deadline is one outstanding request for the phone.
    fun reason(next: Reason) = when {
        reason == next -> this
        reason.alert && next.alert -> copy(reason = next)
        else -> WakeItem(ticket, next)
    }
    fun encode() = ticket.encode().put("reason", reason.name).put("announced", announced).put("seen", acknowledged)
    companion object {
        fun decode(row: JSONObject) = WakeItem(WakeTicket.decode(row), Reason.valueOf(row.text("reason")),
            row.getBoolean("announced"), row.getBoolean("seen"))
    }
}

/** Only fixed strings and a validated first-party route cross the notification boundary. */
internal data class WakeNotice(val key: String, val route: String) {
    val title = "Lemma"
    val text = "Open Inbox to check a workflow."
}

internal data class WakeView(val key: String, val task: String, val route: String, val reason: Reason, val earliest: Long?, val cutoff: Long)
