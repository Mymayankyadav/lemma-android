package io.github.mymayankyadav.lemma.browser.features

import org.json.JSONArray
import org.json.JSONObject
import org.lemma.browser.shell.companion.CompanionSendAuthority
import java.util.UUID

/** Runs in the browser-host runner against Android's JSON implementation and the pinned Kit API. */
internal object CompanionWireChecks {
    fun run() {
        val session = UUID.randomUUID()
        val event = UUID.randomUUID()
        val capture = UUID.randomUUID()
        val authority = CompanionSendAuthority(UUID.randomUUID(), session, UUID.randomUUID(), 9, 3)
        fun eventJson(text: String, ids: List<String>) = JSONObject().put("kind", "owner_message")
            .put("payload", JSONObject().put("text", text).put("capture_ids", JSONArray(ids))).toString()
        val atLimit = "🌱".repeat(2000)
        val input = eventJson(atLimit, listOf(capture.toString()))
        val exact = CompanionUploadWire.ownerMessage(authority, event, input)
        val json = JSONObject(exact)
        check(json.length() == 10 && json.getString("id") == event.toString())
        val message = json.getJSONObject("message")
        check(message.length() == 2 && message.getString("text") == atLimit)
        check(message.getJSONArray("capture_ids").getString(0) == capture.toString())
        check(CompanionUploadWire.identify(authority, exact) == CompanionUploadWire.Upload(event, "owner_message"))
        check(CompanionUploadWire.ownerMessage(authority, event, input) == exact)
        for (invalid in listOf(eventJson("", emptyList()), eventJson(atLimit + "x", emptyList()),
            eventJson("text", List(5) { UUID.randomUUID().toString() }), eventJson("text", listOf("1-1-1-1-1")))) {
            check(runCatching { CompanionUploadWire.ownerMessage(authority, event, invalid) }.isFailure)
        }
        check(runCatching { CompanionUploadWire.ownerMessage(authority.copy(attachmentVersion = null), event, input) }.isFailure)
        for ((key, value) in listOf("generation" to 8, "attachment_version" to 4, "session_id" to UUID.randomUUID().toString(),
            "device_id" to UUID.randomUUID().toString(), "private" to true, "sent" to false)) {
            val changed = JSONObject(exact).put(key, value).toString()
            check(runCatching { CompanionUploadWire.identify(authority, changed) }.isFailure)
        }
        check(CompanionRequest.response("capture", 204, "") == null)
        check(CompanionRequest.response("owner_message", 204, "") == null)
        val turn = JSONObject().put("code", "ABC-123")
        val wrapped = JSONObject().put("turn", turn).toString()
        check(CompanionRequest.response("handoff_turn", 200, wrapped) == turn.toString())
        for (status in listOf(200, 201, 302, 400, 409, 500)) {
            check(runCatching { CompanionRequest.response("capture", status, wrapped) }.isFailure)
        }
        check(runCatching { CompanionRequest.response("handoff_turn", 204, "") }.isFailure)
        check(runCatching { CompanionRequest.response("handoff_turn", 200, turn.toString()) }.isFailure)
    }
}
