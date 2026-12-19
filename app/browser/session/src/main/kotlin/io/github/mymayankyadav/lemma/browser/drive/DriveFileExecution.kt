package io.github.mymayankyadav.lemma.browser.drive

import io.github.mymayankyadav.lemma.browser.session.SessionPage
import io.github.mymayankyadav.lemma.gateway.CoreAccess
import java.net.URI
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import javax.net.ssl.HttpsURLConnection
import org.json.JSONArray
import org.json.JSONObject
import org.lemma.browser.shell.companion.drive.DriveLiveTab
import org.lemma.browser.shell.companion.drive.StagedFile

/** The caller holds no page content. It can request one guarded classification or one file assignment. */
internal data class DriveFileTarget(
    val task: String, val session: UUID, val generation: Int, val ref: String, val revision: Int, val digest: String,
    val tab: DriveLiveTab, val frame: String, val field: String, val recipient: String, val file: StagedFile,
    val artifact: DriveArtifact, val expiresAt: Instant,
) {
    init {
        require(recipient == ref && ref.matches(Regex("[a-zA-Z0-9_-]{8,96}")) &&
            digest.matches(Regex("[0-9a-f]{64}")) && generation > 0 && revision > 0)
        require(frame == "top" || frame.length <= 128 && SessionPage.selected(frame)?.let(SessionPage::origin)?.value == frame)
        require(field.codePointCount(0, field.length) in 1..128 && field.isNotBlank() && field.none { it.isISOControl() })
        require(artifact.name == file.name && artifact.size == file.size && artifact.size in 1..20L * 1024 * 1024)
        require(artifact.sha256.matches(Regex("[0-9a-f]{64}")) &&
            artifact.mime in setOf("application/pdf", "image/png", "image/jpeg", "image/webp", "text/plain"))
        require(tab.field == field && tab.fileVersions[file.ref] == file.version)
    }

    fun revisionJson() = JSONObject().put("ref", ref).put("revision", revision).put("digest", digest)
    fun claimJson() = revisionJson().put("generation", generation)
}

internal data class DriveArtifact(val name: String, val size: Long, val sha256: String, val mime: String)
internal data class DriveFileRead(val facts: List<String>)
internal enum class DriveFileStatus { CONFIRMED, FAILED, UNCERTAIN }
internal data class DriveFileResult(
    val status: DriveFileStatus, val facts: List<String>?, val acknowledgement: String? = null,
)

internal interface DriveFilePort {
    /** True only while the Kit is driving and no other command or native file operation is active. */
    val ready: Boolean
    fun read(target: DriveFileTarget): DriveFileRead?
    fun assign(target: DriveFileTarget, artifact: DriveArtifact, bytes: ByteArray, claim: UUID): DriveFileResult
    /** Only the kit can verify its ephemeral node, file, document and route proof. Loss is terminal. */
    fun reconcile(target: DriveFileTarget, claim: UUID): DriveFileResult? = null
}

/** Serial signed channel. Once claimed, a second observation can only reconcile by reading the field. */
internal class DriveFileExecution(
    private val channel: DriveTaskChannel,
    private val port: DriveFilePort,
    private val live: (DriveFileTarget) -> Boolean,
    private val authorized: (DriveFileTarget, UUID) -> Boolean,
    private val fetch: (URI, ByteArray, () -> Boolean) -> Unit = ::download,
) {
    fun classify(target: DriveFileTarget): Boolean {
        if (!live(target) || Instant.now() >= target.expiresAt || !port.ready) return false
        val evidence = port.read(target) ?: return false
        val tab = target.tab
        val snapshot = JSONObject().put("profile", tab.profile.wire).put("tab_version", tab.version)
            .put("site", tab.site).put("frame", target.frame).put("field", target.field).put("recipient", target.recipient)
            .put("policy_request", target.revisionJson()).put("policy_facts", JSONArray(evidence.facts))
        if (!live(target) || Instant.now() >= target.expiresAt || !port.ready) return false
        return channel.invoke("tab", target.task, JSONObject().put("generation", target.generation)
            .put("tab_ref", tab.ref).put("snapshot", snapshot)) == true
    }

    fun execute(target: DriveFileTarget, approval: JSONObject): Boolean {
        if (!live(target) || approval.getString("ref") != target.ref || approval.getInt("revision") != target.revision ||
            approval.getString("digest") != target.digest || approval.getString("effect") != "send" ||
            approval.getString("tier") != "screen_lock" || approval.getString("review") !in setOf("unneeded", "satisfied"))
            return false
        val artifact = DriveArtifact(approval.getString("file"), approval.getLong("size"),
            approval.getString("sha256"), approval.getString("mime"))
        if (artifact != target.artifact || Instant.parse(approval.getString("expires_at")) != target.expiresAt) return false
        fun current() = live(target) && Instant.now() < target.expiresAt && port.ready
        if (!current()) return false
        val state = approval.getString("state")
        if (state == "claimed" || state == "uncertain") {
            // Core withholds this field when approval, generation, session or a grant no longer holds.
            val claim = (approval.opt("claim") as? String)?.let(UUID::fromString) ?: return false
            if (!authorized(target, claim) || !current()) return false
            if (state == "claimed") {
                val result = if (approval.opt("released") == false) "failed" else "uncertain"
                return receipt(target, claim, "receipt", result, null)
            }
            val proof = port.reconcile(target, claim) ?: return false
            if (!current() || proof.status != DriveFileStatus.CONFIRMED || proof.facts?.isEmpty() != true) return false
            return receipt(target, claim, "reconcile", "confirmed", proof)
        }
        // A status poll can run during takeover or another command. Leave the
        // approval unclaimed until a later poll can recheck the original deadline.
        if (state != "approved" || !current()) return false
        val claim = UUID.fromString((channel.invoke("claim", target.task, target.claimJson()) as JSONObject).getString("claim"))
        var result = "failed"
        var proof: DriveFileResult? = null
        try {
            check(current())
            val read = port.read(target)
            check(read != null && read.facts.isEmpty() && current())
            val requested = Instant.now()
            val offered = channel.invoke("read_by_claim", target.task,
                target.claimJson().put("claim", claim.toString())) as JSONObject
            val url = url(target, artifact, offered)
            val until = requested.plusSeconds(offered.getLong("expires_in"))
            fun allowed() = current() && Instant.now() < until
            check(allowed())
            val bytes = ByteArray(artifact.size.toInt())
            try {
                fetch(url, bytes, ::allowed)
                val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                check(sha == artifact.sha256 && allowed() && authorized(target, claim) && allowed())
                result = "uncertain"
                proof = port.assign(target, artifact, bytes, claim)
                result = when (proof.status) {
                    DriveFileStatus.FAILED -> "failed"
                    DriveFileStatus.UNCERTAIN -> "uncertain"
                    DriveFileStatus.CONFIRMED -> if (current() && proof.facts?.isEmpty() == true) "confirmed" else "uncertain"
                }
            } finally { bytes.fill(0) }
        } catch (_: Exception) {
            // Before entering the assignment, failure is safe. A lost callback never authorizes a resend.
        }
        return receipt(target, claim, "receipt", result, proof)
    }

    private fun receipt(target: DriveFileTarget, claim: UUID, op: String, outcome: String, read: DriveFileResult?): Boolean {
        val args = target.claimJson().put("claim", claim.toString()).put("outcome", outcome)
        read?.facts?.let { args.put("policy_facts", JSONArray(it)) }
        if (outcome == "confirmed") {
            requireNotNull(read)
            val evidence = JSONObject().put("name", target.artifact.name).put("size", target.artifact.size)
            read.acknowledgement?.trim()?.takeIf { it.isNotBlank() }?.let {
                // Core bounds JavaScript String.length. Do not split a supplementary character.
                val end = minOf(it.length, 500)
                evidence.put("acknowledgement", it.substring(0, if (it[end - 1].isHighSurrogate()) end - 1 else end))
            }
            args.put("evidence", evidence)
        }
        val reply = channel.invoke(op, target.task, args) as JSONObject
        return reply.opt("claim") == claim.toString() && reply.opt("outcome") == outcome
    }

    companion object {
        private fun url(target: DriveFileTarget, artifact: DriveArtifact, offered: JSONObject): URI {
            require(offered.getString("file_ref") == target.file.ref && offered.getInt("file_version") == target.file.version &&
                offered.getString("sha256") == artifact.sha256 && offered.getString("name") == artifact.name &&
                offered.getLong("size") == artifact.size && offered.getString("mime") == artifact.mime &&
                offered.getLong("expires_in") in 1..60)
            val uri = URI(offered.getString("url"))
            val prefix = "/storage/v1/object/sign/drive-workspace/admitted/" + target.task + "/" + target.file.ref + "/"
            require(uri.scheme == "https" && uri.rawAuthority == CoreAccess.ORIGIN.rawAuthority &&
                uri.rawFragment == null && uri.rawPath.startsWith(prefix) &&
                uri.rawPath.removePrefix(prefix).matches(Regex("[A-Za-z0-9_-]{8,96}")) &&
                uri.rawQuery.orEmpty().matches(Regex("token=[A-Za-z0-9_.%=-]+")))
            return uri
        }

        private fun download(url: URI, bytes: ByteArray, allowed: () -> Boolean) {
            val http = url.toURL().openConnection() as HttpsURLConnection
            try {
                http.instanceFollowRedirects = false
                http.useCaches = false
                http.connectTimeout = 3500
                http.readTimeout = 10000
                check(allowed() && http.responseCode == 200)
                http.inputStream.use { input ->
                    var offset = 0
                    while (offset < bytes.size) {
                        check(allowed())
                        val count = input.read(bytes, offset, bytes.size - offset)
                        check(count > 0)
                        offset += count
                    }
                    check(input.read() == -1)
                }
            } finally { http.disconnect() }
        }
    }
}
