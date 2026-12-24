package io.github.mymayankyadav.lemma.browser.features

import io.github.mymayankyadav.lemma.gateway.CoreAccess
import io.github.mymayankyadav.lemma.gateway.WireValues
import org.json.JSONObject
import org.lemma.browser.approvals.look.Assistant
import org.lemma.browser.shell.companion.CompanionSendAuthority
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.Clock
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Supplier
import javax.net.ssl.HttpsURLConnection

/** Canary installs the same first-party session provider as AndroidLifeGateway. Never retain an access token. */
object CompanionCore {
    @Volatile internal var access: CoreAccess? = null
        private set

    @JvmStatic fun install(sessions: Supplier<CoreAccess.AppSession>) {
        access = CoreAccess(sessions, Clock.systemUTC())
    }

    /** Sends the owner's Stop with the current session of the same account, on the caller's worker. */
    @JvmStatic fun stopWorkflow(owner: String, task: String, run: String): Boolean {
        val core = access ?: return false
        val session = core.current()?.takeIf { it.owner().toString() == owner } ?: return false
        return runCatching {
            CompanionRequest().endWorkflow(core, session.owner(), session.sessionId(), task, UUID.fromString(run)) != null
        }.getOrDefault(false)
    }
}

/** Each owner gesture has its own revocable request. Redirects and alternate origins are never followed. */
internal class CompanionRequest {
    private val active = AtomicBoolean(true)
    private val socket = AtomicReference<HttpsURLConnection?>()

    val current: Boolean get() = active.get()

    fun cancel() {
        active.set(false)
        // Abort local authority synchronously. A platform socket may block while disconnecting.
        socket.getAndSet(null)?.let { connection -> CompletableFuture.runAsync { connection.disconnect() } }
    }

    fun authority(core: CoreAccess, owner: UUID, auth: UUID, session: UUID, device: UUID,
                  allowed: () -> Boolean): CompanionSendAuthority {
        val input = JSONObject().put("p_session", session.toString()).put("p_device", device.toString())
        val (status, body) = post(core, owner, auth, "/rest/v1/rpc/life_cobrowse_send_context", input, allowed)
        check(status == 200 && body.trim() != "null") { "Core has no active Send authority" }
        val context = JSONObject(body)
        val generation = WireValues.integer(context, "generation")
        val version = if (context.get("attachment_version") === JSONObject.NULL) null
            else WireValues.integer(context, "attachment_version")
        require(context.length() == 2 && generation in 0..MAX_SAFE_INTEGER &&
            (version == null || version in 1..MAX_SAFE_INTEGER))
        return CompanionSendAuthority(owner, session, device, generation, version)
    }

    /** Appearance only. The owner, app login, device and live browser session remain the authority. */
    fun assistant(core: CoreAccess, owner: UUID, auth: UUID, session: UUID, device: UUID,
                  allowed: () -> Boolean): Assistant = assistantAnswer {
        val input = JSONObject().put("p_session", session.toString()).put("p_device", device.toString())
        post(core, owner, auth, "/rest/v1/rpc/life_browser_assistant", input, allowed, 128)
    }

    fun upload(core: CoreAccess, owner: UUID, auth: UUID, exact: String, signature: String,
               kind: String, allowed: () -> Boolean): String? {
        val envelope = JSONObject().put("upload_json", exact).put("signature_der_base64", signature)
        val (status, body) = post(core, owner, auth, "/functions/v1/mcp/life/device-result", envelope, allowed)
        return response(kind, status, body)
    }

    fun drive(core: CoreAccess, owner: UUID, auth: UUID, envelope: JSONObject,
              allowed: () -> Boolean): JSONObject {
        val (status, body) = post(core, owner, auth, "/functions/v1/mcp/life/device-result", envelope, allowed, 512 * 1024)
        check(status == 200)
        return JSONObject(body)
    }

    fun pauseWorkflow(core: CoreAccess, owner: UUID, auth: UUID, task: String, run: UUID,
                      epoch: Long, version: Long, paused: Boolean, allowed: () -> Boolean): Boolean {
        val input = JSONObject().put("p_task", task).put("p_run", run.toString())
            .put("p_epoch", epoch).put("p_version", version).put("p_paused", paused)
        val (status, body) = post(core, owner, auth, "/rest/v1/rpc/workflow_set_paused", input, allowed)
        return status == 200 && body.trim() == "true"
    }

    fun stopWorkflow(core: CoreAccess, owner: UUID, auth: UUID, task: String, run: UUID, epoch: Long): Boolean =
        endWorkflow(core, owner, auth, task, run) == epoch + 1

    /** Core answers with the run's epoch once the run has ended, also when it had ended before. */
    fun endWorkflow(core: CoreAccess, owner: UUID, auth: UUID, task: String, run: UUID): Long? {
        val input = JSONObject().put("p_task", task).put("p_run", run.toString())
        val (status, body) = post(core, owner, auth, "/rest/v1/rpc/workflow_stop", input,
            { core.current(owner, auth) != null })
        return if (status == 200) body.trim().toLongOrNull() else null
    }

    private fun post(core: CoreAccess, owner: UUID, auth: UUID, path: String, json: JSONObject,
                     allowed: () -> Boolean, maxReply: Int = 64 * 1024): Pair<Int, String> {
        check(current && allowed())
        val credentials = core.current(owner, auth) ?: throw IOException("The app session has changed")
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= 2 * 1024 * 1024)
        val connection = CoreAccess.ORIGIN.resolve(path).toURL().openConnection() as HttpsURLConnection
        check(socket.compareAndSet(null, connection))
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 3_500
            connection.readTimeout = 3_500
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Authorization", "Bearer " + credentials.token())
            connection.setRequestProperty("apikey", credentials.key())
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setFixedLengthStreamingMode(bytes.size)
            check(current && allowed())
            connection.outputStream.use { output ->
                var start = 0
                while (start < bytes.size) {
                    check(current && allowed())
                    val count = minOf(16384, bytes.size - start)
                    output.write(bytes, start, count)
                    start += count
                }
            }
            val status = connection.responseCode
            if (status != 200 && status != 204) throw IOException("Companion request failed (HTTP " + status + ")")
            val body = if (status == 204) "" else connection.inputStream.use { input ->
                val buffer = ByteArray(4096)
                val result = ByteArrayOutputStream()
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    check(current && result.size() + count <= maxReply)
                    result.write(buffer, 0, count)
                }
                result.toString("UTF-8")
            }
            check(current && allowed() && core.current(owner, auth) != null)
            return status to body
        } finally {
            socket.compareAndSet(connection, null)
            connection.disconnect()
        }
    }

    internal companion object {
        private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L

        fun assistantAnswer(fetch: () -> Pair<Int, String>): Assistant {
            val (status, body) = try { fetch() } catch (_: Exception) { return Assistant.OTHER }
            if (status != 200) return Assistant.OTHER
            return when (body.trim()) {
                "\"claude\"" -> Assistant.CLAUDE
                "\"chatgpt\"" -> Assistant.CHATGPT
                else -> Assistant.OTHER
            }
        }

        fun response(kind: String, status: Int, body: String): String? {
            if (kind in setOf("capture", "owner_message") && status == 204) return null
            if (kind == "handoff_turn" && status == 200) {
                val reply = JSONObject(body)
                require(reply.length() == 1)
                return reply.getJSONObject("turn").toString()
            }
            throw IOException("Unexpected Companion response (HTTP " + status + ")")
        }
    }
}
