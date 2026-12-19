package io.github.mymayankyadav.lemma.browser.features

import android.content.Context
import io.github.mymayankyadav.lemma.browser.drive.DriveCapabilities
import io.github.mymayankyadav.lemma.browser.drive.DriveTaskChannel
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway
import io.github.mymayankyadav.lemma.gateway.CoreAccess
import io.github.mymayankyadav.lemma.gateway.keys.DriveDeviceSigner
import io.github.mymayankyadav.lemma.gateway.keys.DriveDeviceSigner.Channel
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject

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
        val body = JSONObject().put("device_id", connection.keys().device().toString()).put("statement_id", id.toString())
            .put("expires_at", Instant.ofEpochMilli(System.currentTimeMillis()).plusSeconds(60).toString()).put("op", op).put("args", args)
        if (task != null) body.put("task", task)
        return send(Channel.TASK, id, body).get("value")
    }

    private fun send(channel: Channel, id: UUID, body: JSONObject): JSONObject {
        val exact = body.toString()
        val der = DriveDeviceSigner.sign(context, gateway, connection, channel, id, exact, ::current)
        val key = if (channel == Channel.REPORT) "capabilities_json" else "drive_json"
        return post(JSONObject().put(key, exact).put("signature_der_base64", der)) { current() }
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
