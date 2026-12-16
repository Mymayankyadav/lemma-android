package io.github.mymayankyadav.lemma.browser

import io.github.mymayankyadav.lemma.browser.drive.DriveTaskChannel
import io.github.mymayankyadav.lemma.gateway.CoreAccess
import io.github.mymayankyadav.lemma.gateway.keys.A38JourneyKeys
import io.github.mymayankyadav.lemma.gateway.keys.DriveDeviceSigner
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.lemma.browser.shell.companion.drive.*

/** An enrolled, synthetic Core peer inside the test APK. Nothing reaches a live service.
 * Authentication precedes every mutation. All application data is process-local. */
internal class A38JourneyPeer(
    val keys: A38JourneyKeys, val session: UUID, private val examples: JSONObject,
) : DriveTaskChannel {
    val task = DriveTaskRef(examples.getString("task"))
    val main = ParticipantRef("synthetic-main")
    val worker = ParticipantRef("synthetic-worker")
    val bytes get() = "North Quay synthetic transcript".toByteArray()
    private val expires = Instant.now().plusSeconds(900)
    val file = StagedFile("synthetic-transcript", "transcript.txt", 1, bytes.size.toLong(),
        FileAccess.UPLOAD_ONLY, "You", expires)
    private val enrollment = keys.approval
    private val seen = mutableSetOf<String>()
    private val people = JSONArray()
    private val status = JSONObject().put("task", task.value).put("generation", 0).put("state", "planning")
        .put("requests", JSONArray()).put("participants", people)
    private val claim = UUID.randomUUID().toString()
    private val question = UUID.randomUUID().toString()
    private val caseRef = "synthetic-case"
    private val nomination = "synthetic-nomination"
    private val request = "synthetic-upload"
    private val security = "synthetic-security"
    private val tabs = mutableMapOf<String, JSONObject>()
    private val grants = mutableSetOf<String>()
    private val invitations = mutableMapOf<String, String>()
    private lateinit var proposal: JSONObject
    private var created = false
    private var report: JSONObject? = null
    @Volatile var ended = false
    @Volatile var releases = 0
    @Volatile var claims = 0
    @Volatile var downloads = 0
    @Volatile var reconciliations = 0
    @Volatile var approvals = 0

    private fun sha(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data)
        .joinToString("") { "%02x".format(it) }

    private fun row(ref: String, revision: Int = 1) = JSONObject().put("ref", ref).put("revision", revision)
        .put("digest", sha("$ref-$revision".toByteArray())).put("expires_at", expires.toString())

    private fun member(ref: String) = (0 until people.length()).map { people.getJSONObject(it) }
        .single { it.getString("ref") == ref }

    @Synchronized fun join(invitation: WorkerInvitation, role: String) {
        check(invitations.remove(invitation.prompt) == role && invitation.endsAt > Instant.now())
        val id = if (role == "main") main.value else worker.value
        people.put(row(id).put("role", role).put("state", "requested").put("display_name", role)
            .put("inputs", JSONArray()).put("output", if (role == "main") JSONObject.NULL else "derived"))
        status.remove("pending_workers")
    }

    @Synchronized fun privateMessage(tab: DriveLiveTab, token: String) {
        check(tab.profile.wire == "private" && tabs.containsKey(tab.ref))
        report = JSONObject().put("task", task.value).put("from", "owner").put("sequence", 1)
            .put("expires", expires.toString()).put("transient", true)
            .put("profile", tab.profile.wire).put("tab_ref", tab.ref)
            .put("body", JSONObject().put("kind", "message").put("text", token))
    }

    @Synchronized fun research() {
        check(member(main.value).getString("state") == "active")
        val body = examples.getJSONArray("events").getJSONObject(2)
        check(body.getString("kind") == "report" && body.getString("trust") == "reported_by_chat")
        report = JSONObject().put("task", task.value).put("from", main.value).put("sequence", 1)
            .put("expires", expires.toString()).put("transient", false).put("body", body)
        status.put("pending_workers", JSONArray().put(JSONObject().put("role", "worker")
            .put("inputs", JSONArray()).put("output", "derived").put("reports_to", main.value)))
    }

    @Synchronized fun propose(tab: DriveLiveTab) {
        check(tabs.size == 3 && tab.profile.wire == "private" && grants.containsAll(listOf("site", "file")))
        check(member(worker.value).getString("state") == "active")
        val binding = JSONObject(tabs.getValue(tab.ref).toString()).put("generation", 1).put("tab_ref", tab.ref)
            .put("field", "transcript").put("recipient", request).put("file_ref", file.ref).put("file_version", 1)
        proposal = row(request).put("task", task.value).put("binding", binding).put("effect", "send")
            .put("transient", true).put("file", file.name).put("size", file.size).put("mime", "text/plain")
            .put("sha256", sha(bytes)).put("consequence", "Attach transcript").put("tier", "screen_lock")
        status.put("pending_classifications", JSONArray().put(proposal))
    }

    private fun classify(snapshot: JSONObject) {
        val exact = snapshot.getJSONObject("policy_request")
        check(listOf("ref", "revision", "digest").all { exact.get(it) == proposal.get(it) })
        check(snapshot.getJSONArray("policy_facts").length() == 0)
        check(listOf("tab_version", "site", "profile", "frame", "field", "recipient").all {
            snapshot.get(it) == proposal.getJSONObject("binding").get(it)
        })
        status.remove("pending_classifications")
        status.put("requests", JSONArray().put(proposal.put("state", "waiting").put("review", "held")))
            .put("security_request", exact)
            .put("security", row(nomination).put("kind", "appointment_status").put("epoch", 1)
                .put("candidate", security).put("provider", "Synthetic")
                .put("purpose", "Check disclosure").put("state", "reserved"))
    }

    private fun preview(revision: Int): JSONObject {
        val events = examples.getJSONArray("events")
        val example = List(events.length()) { events.getJSONObject(it) }.single { it.getString("kind") == "security_case" }
        val description = JSONObject()
        for (key in listOf("goal", "operation", "sources", "target_relation", "data_class",
                "scope_match", "observations", "unknowns")) description.put(key, example.get(key))
        check(description.getJSONArray("unknowns").getString(0) == "scope")
        if (revision == 2) description.put("scope_match", "matches_scope")
            .put("observations", JSONArray().put("matches_scope")).put("unknowns", JSONArray().put("destination"))
        return row(caseRef, revision).put("state", "preview").put("preview", description)
            .put("digest", sha(description.toString().toByteArray()))
    }

    @Synchronized fun owner(envelope: JSONObject): Boolean {
        val exact = envelope.getString("statement_json")
        val body = JSONObject(exact)
        val id = body.getString("statement_id")
        val domain = body.getString("domain")
        val frame = DriveDeviceSigner.approvalFrame(domain, enrollment.accountId(), enrollment.deviceId(), UUID.fromString(id), exact)
        check(enrollment.verifies(frame, Base64.getDecoder().decode(envelope.getString("signature_der_base64"))))
        check(body.getString("device_id") == enrollment.deviceId().toString() && body.getString("key_id") == enrollment.keyId())
        check(body.getString("enrollment_id") == enrollment.approvalRegistrationId().toString() && seen.add(id))
        check(body.getString("task") == task.value && body.getInt("generation") == status.getInt("generation"))
        check(Instant.parse(body.getString("expires_at")) > Instant.now() && !ended)
        val ref = body.getString("ref")
        val card = when (domain) {
            "drive-participant-v1" -> member(ref)
            "security-appointment-v1" -> status.getJSONObject("security")
            "security-case-release-v1" -> status.getJSONObject("security").getJSONObject("case")
            "drive-decision-v1" -> proposal
            else -> error("Unexpected domain")
        }
        check(listOf("ref", "revision", "digest").all { body.get(it) == card.get(it) })
        when (domain to body.getString("action")) {
            "drive-participant-v1" to "confirm" -> {
                check(card.getString("state") == "requested")
                card.put("state", "active")
            }
            "drive-participant-v1" to "grant_scope" -> {
                check(card.getString("state") == "active" && ref == main.value && status.getInt("generation") == 1)
                val scope = body.getJSONObject("scope")
                when (scope.getString("resource")) {
                    "site" -> check(scope.getString("resource_ref") == session.toString() &&
                        scope.getString("access") == "read_page" && tabs.values.any { it.opt("site") == scope.opt("site") })
                    "file" -> check(scope.getString("resource_ref") == file.ref && scope.getInt("file_version") == 1 &&
                        scope.getString("access") == "upload")
                    else -> error("Unexpected scope")
                }
                check(grants.add(scope.getString("resource")))
            }
            "security-appointment-v1" to "confirm" -> {
                check(card.getString("state") == "reserved")
                people.put(row(security).put("role", "security").put("state", "active").put("display_name", "Security"))
                card.put("state", "confirmed").put("case", preview(1))
            }
            "security-case-release-v1" to "release" -> {
                check(card.getString("state") == "preview" && card.getInt("revision") == releases + 1)
                if (releases == 0) {
                    card.put("state", "clarification").put("answer_to", question).put("revision", 2)
                        .put("question", "Is this within the scope of your task?").put("digest", sha(question.toByteArray()))
                } else {
                    status.remove("security")
                    status.remove("security_request")
                    proposal.put("review", "satisfied")
                }
                releases++
            }
            "drive-decision-v1" to "approve" -> {
                check(releases == 2 && proposal.getString("review") == "satisfied" && approvals == 0)
                proposal.put("state", "approved")
                approvals++
            }
            else -> error("Unexpected operation")
        }
        return true
    }

    @Synchronized override fun invoke(op: String, task: String?, args: JSONObject): Any {
        val id = UUID.randomUUID()
        val phone = enrollment.deviceId()
        val exact = JSONObject().put("device_id", phone.toString()).put("statement_id", id.toString())
            .put("op", op).put("args", args).put("task", task)
            .put("expires_at", Instant.now().plusSeconds(60).toString()).toString()
        check(keys.verifies(enrollment.accountId(), phone, id, exact, keys.sign(id, exact)) && seen.add(id.toString()))
        check(if (op == "create") task == null && !created else task == this.task.value && created)
        if (op in setOf("claim", "read_by_claim", "receipt", "reconcile")) {
            check(approvals == 1 && !ended && args.getInt("generation") == 1)
            check(listOf("ref", "revision", "digest").all { args.get(it) == proposal.get(it) })
            if (op != "claim") check(args.getString("claim") == claim)
        }
        return when (op) {
            "create" -> {
                check(args.getString("goal").contains("PhD"))
                created = true
                JSONObject().put("ref", this.task.value)
            }
            "status" -> JSONObject(status.toString())
            "events" -> JSONArray().also { if (args.getLong("after") == 0L) report?.let(it::put) }
            "invite" -> {
                val role = args.getString("role")
                check(args.getJSONArray("inputs").length() == 0)
                if (role == "main") check(people.length() == 0 && args.isNull("output") && args.isNull("reports_to"))
                else check(role == "worker" && args.getString("reports_to") == main.value && args.getString("output") == "derived")
                val invite = UUID.randomUUID().toString()
                invitations[invite] = role
                JSONObject().put("expires_at", expires.toString()).put("invitation", invite)
            }
            "session_start", "session_end" -> {
                val start = op == "session_start"
                check(args.getString("browser_session_ref") == session.toString() && args.getInt("generation") == status.getInt("generation"))
                check(if (start) status.getInt("generation") == 0 else status.getInt("generation") == 1)
                if (!start) { tabs.clear(); grants.clear(); status.put("requests", JSONArray()); ended = true }
                status.put("generation", if (start) 1 else 2).put("state", if (start) "active" else "paused")
                    .put("browser_session_ref", if (start) session.toString() else JSONObject.NULL)
            }
            "tab" -> {
                check(args.getInt("generation") == 1 && !ended)
                val ref = args.getString("tab_ref")
                val value = args.optJSONObject("snapshot")
                if (value == null) tabs.remove(ref) else if (value.has("policy_request")) classify(value)
                else { check(!value.has("policy_facts")); tabs[ref] = value }
                true
            }
            "say" -> {
                check(args.getString("answer_to") == question && args.getString("text") == "Yes" &&
                    args.getJSONArray("to").length() == 0 && releases == 1)
                status.getJSONObject("security").put("case", preview(2))
                true
            }
            "claim" -> {
                check(claims == 0 && proposal.getString("state") == "approved")
                claims++
                proposal.put("state", "claimed").put("claim", claim).put("released", false)
                JSONObject().put("claim", claim)
            }
            "read_by_claim" -> {
                check(downloads == 0 && claims == 1)
                downloads++
                proposal.put("released", true)
                JSONObject().put("file_ref", file.ref).put("file_version", 1).put("name", file.name)
                    .put("mime", "text/plain").put("size", file.size).put("sha256", sha(bytes)).put("expires_in", 45)
                    .put("url", CoreAccess.ORIGIN.toString() + "/storage/v1/object/sign/drive-workspace/admitted/" +
                        task + "/" + file.ref + "/version_01?token=fixture")
            }
            "receipt", "reconcile" -> {
                if (op == "receipt") {
                    check(args.getString("outcome") == "uncertain" && !args.has("evidence"))
                    proposal.put("state", "uncertain")
                } else {
                    check(proposal.getString("state") == "uncertain" && args.getString("outcome") == "confirmed")
                    val evidence = args.getJSONObject("evidence")
                    check(evidence.getString("name") == file.name && evidence.getLong("size") == file.size)
                    check(args.getJSONArray("policy_facts").length() == 0)
                    reconciliations++
                    proposal.put("state", "executed")
                }
                proposal.put("receipt", args)
                args
            }
            else -> error("Unexpected operation")
        }
    }
}
