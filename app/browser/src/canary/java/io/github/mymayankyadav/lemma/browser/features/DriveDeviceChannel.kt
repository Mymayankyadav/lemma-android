package io.github.mymayankyadav.lemma.browser.features

import android.content.Context
import io.github.mymayankyadav.lemma.browser.drive.DriveCapabilities
import io.github.mymayankyadav.lemma.browser.drive.DriveTaskChannel
import io.github.mymayankyadav.lemma.browser.drive.workflow.WorkflowDevicePort
import io.github.mymayankyadav.lemma.browser.drive.workflow.WorkflowSeat
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway
import io.github.mymayankyadav.lemma.gateway.CoreAccess
import io.github.mymayankyadav.lemma.gateway.keys.DriveDeviceSigner
import io.github.mymayankyadav.lemma.gateway.keys.DriveDeviceSigner.Channel
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject

private fun taskStatement(device: UUID, id: UUID, op: String, task: String?, args: JSONObject): JSONObject {
    val body = JSONObject().put("device_id", device.toString()).put("statement_id", id.toString())
        .put("expires_at", Instant.ofEpochMilli(System.currentTimeMillis()).plusSeconds(60).toString()).put("op", op).put("args", args)
    if (task != null) body.put("task", task)
    return body
}

/** The owner's Stop for a whole task. A Stop also withdraws the owner intent on this phone, so this needs only the
 * same signed-in account and its enrolled device key. Core accepts it after a capability change too. */
object DriveTaskStop {
    @JvmStatic fun send(context: Context, gateway: AndroidLifeGateway, owner: String, task: String): Boolean {
        val core = CompanionCore.access ?: return false
        val session = core.current()?.takeIf { it.owner().toString() == owner } ?: return false
        fun current() = core.current(session.owner(), session.sessionId()) != null
        return runCatching {
            check(gateway.hasNotificationEnrollment())
            val connection = gateway.connect()
            check(connection.phone().owner() == session.owner() && connection.phone().authSession() == session.sessionId())
            val id = UUID.randomUUID()
            val exact = taskStatement(connection.keys().device(), id, "stop", task, JSONObject()).toString()
            val der = DriveDeviceSigner.sign(context, gateway, connection, Channel.TASK, id, exact, ::current)
            CompanionRequest().drive(core, session.owner(), session.sessionId(),
                JSONObject().put("drive_json", exact).put("signature_der_base64", der), ::current).opt("value") == true
        }.getOrDefault(false)
    }
}

/** One account, enrollment, authorization fence and serial worker for the entire native task. */
internal class DriveDeviceChannel(
    private val context: Context,
    val gateway: AndroidLifeGateway,
    val core: CoreAccess,
) : DriveTaskChannel, AutoCloseable {
    private val identity = checkNotNull(core.current()).let { it.owner() to it.sessionId() }
    private val authorized = gateway.beginOwnerIntent()
    private val active = AtomicReference<CompanionRequest?>()
    @Volatile private var closed = false
    lateinit var connection: AndroidLifeGateway.Connection
        private set

    private val capabilities = DriveCapabilities { body ->
        send(Channel.REPORT, UUID.fromString(body.getString("request_id")), body)
    }

    fun start(): Boolean {
        check(!closed && authorized.asBoolean)
        connection = gateway.connect()
        check(connection.phone().owner() == identity.first &&
            connection.phone().authSession() == identity.second && current())
        return capabilities.refresh(connection.keys().device(), force = true)
    }

    fun current() = !closed && authorized.asBoolean && ::connection.isInitialized &&
        gateway.current(connection) && core.current(identity.first, identity.second) != null

    fun enabled(): Boolean = capabilities.allowsTask() && current()
    fun tabProfilesAvailable(): Boolean = capabilities.allowsTabProfiles() && current()

    override fun invoke(op: String, task: String?, args: JSONObject): Any? {
        check(enabled() && (op == "create") == (task == null))
        val id = UUID.randomUUID()
        return send(Channel.TASK, id, taskStatement(connection.keys().device(), id, op, task, args)).get("value")
    }

    val owner get() = identity.first.toString()

    override fun classifySave(task: String, args: JSONObject, current: () -> Boolean): Boolean {
        if (!enabled() || !current()) return false
        val id = UUID.randomUUID()
        val body = JSONObject().put("device_id", connection.keys().device().toString()).put("statement_id", id.toString())
            .put("expires_at", Instant.ofEpochMilli(System.currentTimeMillis()).plusSeconds(60).toString())
            .put("task", task).put("op", "tab").put("args", args)
        return send(Channel.TASK, id, body) { enabled() && current() }.opt("value") == true
    }

    fun workflowPort(seat: WorkflowSeat, stopping: (run: String) -> Boolean): WorkflowDevicePort {
        check(identity.first.toString() == seat.owner && connection.keys().device().toString() == seat.device)
        return object : WorkflowDevicePort {
            override fun signed(operation: String, args: JSONObject, current: () -> Boolean): JSONObject? {
                require(operation in setOf("workflow_list", "workflow_due", "workflow_schedule_start",
                    "workflow_context", "workflow_claim", "workflow_advance",
                    "workflow_stop", "workflow_control_receipt", "workflow_effect", "workflow_reconcile") && seat.matches(args))
                fun permitted() = enabled() && connection.keys().device().toString() == seat.device && current()
                if (!permitted()) return null
                val id = UUID.randomUUID()
                val body = JSONObject().put("device_id", seat.device).put("statement_id", id.toString())
                    .put("expires_at", Instant.ofEpochMilli(System.currentTimeMillis()).plusSeconds(60).toString())
                    .put("task", seat.task).put("op", operation).put("args", args)
                return send(Channel.TASK, id, body, ::permitted).optJSONObject("value")?.takeIf { permitted() }
            }

            override fun ownerPause(run: String, epoch: Long, version: Long, paused: Boolean,
                                    current: () -> Boolean) =
                CompanionRequest().pauseWorkflow(core, identity.first, identity.second, seat.task,
                    UUID.fromString(run), epoch, version, paused) { enabled() && current() }

            // Withdrawal needs the original first-party owner, even after device authority has gone.
            override fun ownerStop(run: String, epoch: Long) =
                CompanionRequest().stopWorkflow(core, identity.first, identity.second, seat.task,
                    UUID.fromString(run), epoch)

            override fun stopping(run: String) = stopping.invoke(run)
        }
    }

    private fun send(channel: Channel, id: UUID, body: JSONObject, permitted: () -> Boolean = ::current): JSONObject {
        val exact = body.toString()
        val der = DriveDeviceSigner.sign(context, gateway, connection, channel, id, exact) { current() && permitted() }
        val key = if (channel == Channel.REPORT) "capabilities_json" else "drive_json"
        return post(JSONObject().put(key, exact).put("signature_der_base64", der)) { current() && permitted() }
    }

    fun post(envelope: JSONObject, allowed: () -> Boolean): JSONObject {
        val request = CompanionRequest()
        check(active.compareAndSet(null, request))
        return try {
            request.drive(core, identity.first, identity.second, envelope) { current() && allowed() }
        } finally { active.compareAndSet(request, null) }
    }

    override fun close() {
        closed = true
        active.getAndSet(null)?.cancel()
    }
}
