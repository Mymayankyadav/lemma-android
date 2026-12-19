package io.github.mymayankyadav.lemma.browser.drive

import io.github.mymayankyadav.lemma.browser.drive.workflow.copyObject
import io.github.mymayankyadav.lemma.browser.drive.workflow.fingerprint
import java.io.File
import java.time.Instant
import java.util.UUID
import org.json.JSONObject
import org.lemma.browser.shell.companion.drive.DriveLiveTab
import org.lemma.browser.shell.companion.drive.FileAccess
import org.lemma.browser.shell.companion.drive.StagedFile
import org.lemma.browser.shell.profiles.TabProfileKind

object A42CandidateTest {
    @JvmStatic fun main(args: Array<String>) {
        val fixture = JSONObject(File("app/browser/session/test/A42-candidate-fixture.json").readText())
        val row = fixture.getJSONObject("request")
        val save = WorkflowSave.read(row)
        val now = Instant.parse("2032-01-01T00:00:00Z")
        val card = OwnerOperationCard(row.getString("task"), "drive-decision-v1", row.getString("ref"),
            row.getInt("revision"), row.getString("digest"), 3, Instant.parse(row.getString("expires_at")), candidate = save)
        val statement = JSONObject(fixture.getString("statement_json"))
        fun signBytes(c: OwnerOperationCard, action: String) = c.statement(action,
            UUID.fromString(statement.getString("device_id")), UUID.fromString(statement.getString("enrollment_id")),
            statement.getString("key_id"), UUID.fromString(statement.getString("statement_id")), now.plusSeconds(57).toEpochMilli())
        val exact = signBytes(card, "approve")
        check(exact == fixture.getString("statement_json"))
        check(fingerprint(exact.toByteArray()) == fixture.getString("statement_sha256"))
        check(JSONObject(signBytes(card, "deny")).getString("candidate_digest") == save.digest)
        check(!JSONObject(signBytes(card.copy(candidate = null), "approve")).has("candidate_digest"))
        check(runCatching { signBytes(card.copy(domain = APPOINTMENT), "approve") }.isFailure)
        val gate = OwnerOperationGate { now }
        val altered = card.copy(candidate = save.copy(digest = "c".repeat(64)))
        check(!gate.consume(checkNotNull(gate.begin(card, "approve")), altered))
        check(gate.consume(checkNotNull(gate.begin(card, "approve")), card))
        check(gate.begin(card, "approve") == null)
        val tab = DriveLiveTab("tab_A420001", TabProfileKind.PERSONAL, 7, "https://fixture.invalid", "page",
            mapOf("file_A420001" to 4))
        val files = listOf(StagedFile("file_A420001", "Checklist.txt", 4, 24, FileAccess.UPLOAD_ONLY, "Owner", now.plusSeconds(60)))
        fun projection(target: DriveLiveTab = tab, allowed: Boolean = true) =
            WorkflowSave.classification(row, 3, target, files, now) { ref, rev, digest, document ->
                allowed && document == "snapshot_0000005" && ref == card.ref && rev == card.revision && digest == card.digest
            }
        val proof = checkNotNull(projection())
        check(proof.getJSONObject("policy_request").getString("digest") == card.digest)
        check(proof.getJSONArray("policy_facts").length() == 0)
        check(projection(allowed = false) == null && projection(tab.copy(version = 8)) == null)
        check(projection(tab.copy(profile = TabProfileKind.PRIVATE)) == null)
        check(projection(tab.copy(fileVersions = mapOf("file_A420001" to 5))) == null)
        val malformed = listOf("version" to 4, "size" to 0, "sha256" to "short",
            "digest" to "short", "mime" to "text/html", "version_ref" to "", "extra" to 1)
        for ((field, bad) in malformed) {
            val copy = row.copyObject()
            copy.getJSONObject("candidate").put(field, bad)
            check(runCatching { WorkflowSave.read(copy) }.isFailure)
        }
        check(runCatching { WorkflowSave.read(row.copyObject().put("effect", "send")) }.isFailure)
        println("A42 authenticated SAVE classification, changed candidate and exact approval bytes passed: " +
            exact.toByteArray().size + " B " + fingerprint(exact.toByteArray()))
    }
}
