package io.github.mymayankyadav.lemma.browser.drive

import io.github.mymayankyadav.lemma.gateway.CoreAccess
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import org.json.JSONObject
import org.lemma.browser.shell.companion.drive.*
import org.lemma.browser.shell.profiles.TabProfileKind

/** Exercises the serial claim channel independently from the hardware mapper and network. */
object A38FileExecutionTest {
    @JvmStatic fun main(args: Array<String>) {
        val payload = "synthetic application".toByteArray()
        val sha = MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }
        val file = StagedFile("course_pdf", "Course.pdf", 2, payload.size.toLong(), FileAccess.UPLOAD_ONLY,
            "You", Instant.now().plusSeconds(240))
        val artifact = DriveArtifact(file.name, file.size, sha, "application/pdf")
        val site = "https://example.org"
        val frame = "https://child.example.org"
        val tab = DriveLiveTab("t1", TabProfileKind.PRIVATE, 9, site, "courseDocument", mapOf(file.ref to 2))
        val target = DriveFileTarget("task_1234", UUID.randomUUID(), 3, "request_008", 4, "d".repeat(64),
            tab, frame, "courseDocument", "request_008", file, artifact, file.expiresAt)
        for (bad in listOf("http://example.org", "https://example.org/path", "https://User@example.org")) {
            check(runCatching { target.copy(frame = bad) }.isFailure)
        }
        check(runCatching { target.copy(recipient = "https://example.org") }.isFailure)
        check(runCatching { target.copy(file = file.copy(version = 3)) }.isFailure)
        for (scenario in listOf("confirmed", "refused", "wrong_bytes", "wrong_origin", "changed_field",
            "timeout", "unverified", "different_size", "expired", "forbidden", "revoked")) {
            val operations = mutableListOf<String>()
            val claim = UUID.randomUUID()
            val approval = target.revisionJson().put("state", "approved").put("review", "unneeded")
                .put("tier", "screen_lock").put("effect", "send").put("sha256", sha).put("size", file.size)
                .put("mime", artifact.mime).put("file", file.name).put("expires_at", file.expiresAt.toString())
            var disposition: String? = null
            var evidence: JSONObject? = null
            var assigned = 0
            var released: ByteArray? = null
            var recovering = false
            val channel = DriveTaskChannel { op, task, args ->
                operations += op
                check(task == target.task && args.getInt("generation") == 3)
                if (op != "tab") {
                    check(args.getString("ref") == target.ref && args.getString("digest") == target.digest &&
                        args.getInt("revision") == 4)
                    if (op != "claim") check(args.getString("claim") == claim.toString())
                }
                when (op) {
                    "tab" -> {
                        val row = args.getJSONObject("snapshot")
                        val request = row.getJSONObject("policy_request")
                        check(request.length() == 3 && request.getInt("revision") == 4 && request.getString("ref") == target.ref)
                        check(row.getString("recipient") == target.ref && row.getString("frame") == frame &&
                            row.getString("field") == tab.field && row.has("policy_facts"))
                        true
                    }
                    "claim" -> JSONObject().put("claim", claim.toString())
                    "read_by_claim" -> {
                        val origin = if (scenario == "wrong_origin") "https://wrong.example.org" else CoreAccess.ORIGIN.toString()
                        JSONObject().put("url", origin + "/storage/v1/object/sign/drive-workspace/admitted/" +
                            task + "/" + file.ref + "/version_04?token=fake").put("expires_in", 45)
                            .put("file_ref", file.ref).put("file_version", 2).put("sha256", sha)
                            .put("name", file.name).put("size", file.size).put("mime", artifact.mime)
                    }
                    "receipt", "reconcile" -> {
                        disposition = args.getString("outcome")
                        evidence = args.optJSONObject("evidence")
                        args
                    }
                    else -> error("Unexpected operation")
                }
            }
            var driving = true
            var commandIdle = true
            var reads = 0
            val port = object : DriveFilePort {
                override val ready get() = driving && commandIdle
                override fun read(target: DriveFileTarget): DriveFileRead? {
                    reads++
                    if (scenario == "changed_field") return null
                    if (scenario == "forbidden") return DriveFileRead(listOf("payment"))
                    return DriveFileRead(emptyList())
                }
                override fun assign(target: DriveFileTarget, artifact: DriveArtifact, bytes: ByteArray, claim: UUID): DriveFileResult {
                    assigned++
                    check(bytes.contentEquals(payload))
                    return when (scenario) {
                        "timeout" -> error("Lost callback")
                        "refused" -> DriveFileResult(DriveFileStatus.FAILED, null)
                        "different_size" -> DriveFileResult(DriveFileStatus.UNCERTAIN, emptyList())
                        "unverified" -> DriveFileResult(DriveFileStatus.CONFIRMED, null)
                        else -> DriveFileResult(DriveFileStatus.CONFIRMED, emptyList(), "A" + "😀".repeat(300))
                    }
                }
                override fun reconcile(target: DriveFileTarget, claim: UUID): DriveFileResult =
                    if (recovering) DriveFileResult(DriveFileStatus.CONFIRMED, emptyList(), "Document selected")
                    else DriveFileResult(DriveFileStatus.UNCERTAIN, emptyList())
            }
            val runner = DriveFileExecution(channel, port, { scenario != "expired" },
                { bound, id -> bound == target && id == claim && scenario != "revoked" }) { _, bytes, authorized ->
                check(authorized())
                payload.copyInto(bytes)
                if (scenario == "wrong_bytes") bytes[0] = 42
                released = bytes
            }
            check(runner.classify(target) == (scenario !in listOf("changed_field", "expired")))
            if (scenario == "expired") {
                check(!runner.execute(target, approval) && operations.isEmpty())
                continue
            }
            check(!runner.execute(target, JSONObject(approval.toString()).put("revision", 5)))
            if (scenario == "confirmed") {
                val observed = operations.toList()
                val priorReads = reads
                for ((active, idle) in listOf(false to true, true to false)) {
                    driving = active
                    commandIdle = idle
                    check(!runner.execute(target, approval) && operations == observed) {
                        "A paused or busy seat must not consume an approved claim"
                    }
                    check(!runner.classify(target) && reads == priorReads && operations == observed)
                    check(released == null && assigned == 0)
                }
                driving = true
                commandIdle = true
                val expired = target.copy(expiresAt = Instant.now().minusSeconds(1))
                check(!runner.execute(expired, JSONObject(approval.toString())
                    .put("expires_at", expired.expiresAt.toString())) && operations == observed)
            }
            check(runner.execute(target, approval))
            check(released?.all { it == 0.toByte() } != false)
            val uncertain = scenario in listOf("timeout", "unverified", "different_size")
            check(disposition == if (uncertain) "uncertain" else if (scenario == "confirmed") "confirmed" else "failed")
            check((evidence != null) == (scenario == "confirmed"))
            if (scenario == "confirmed") {
                check(operations.count { it == "claim" } == 1 && operations.count { it == "read_by_claim" } == 1)
                val text = JSONObject(evidence!!.toString()).getString("acknowledgement")
                check(text == "A" + "😀".repeat(249) && text.length == 499)
                System.getenv("A38_WIRE_OUT")?.let { java.io.File(it, "evidence.json").writeText(evidence.toString()) }
            }
            check(assigned == if (scenario in listOf("confirmed", "refused") || uncertain) 1 else 0)
            if (uncertain) {
                val held = approval.put("state", "uncertain")
                check(!runner.execute(target, held)) // missing live claim
                held.put("claim", claim.toString())
                check(!runner.execute(target, held)) // successful classification cannot reconstruct a lost proof
                check(disposition == "uncertain" && assigned == 1 && operations.none { it == "reconcile" })
                recovering = true
                check(runner.execute(target, held) && operations.last() == "reconcile")
                check(disposition == "confirmed" && evidence!!.getString("name") == file.name)
                check(evidence!!.getString("acknowledgement") == "Document selected")
                check(assigned == 1 && operations.count { it == "claim" } == 1 && operations.count { it == "read_by_claim" } == 1)
                check(runner.execute(target, held.put("state", "claimed").put("released", true)))
                check(disposition == "uncertain" && assigned == 1)
            }
        }
        println("A38_FILE_EXECUTION_PASS")
    }
}
