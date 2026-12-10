package io.github.mymayankyadav.lemma.browser.features

import io.github.mymayankyadav.lemma.gateway.WireValues
import org.json.JSONArray
import org.json.JSONObject
import org.lemma.browser.shell.companion.CompanionSendAuthority
import java.util.UUID

internal object CompanionUploadWire {
    data class Upload(val id: UUID, val kind: String)

    /** Inspect the frozen request for its binding. The signer and edge always receive the original string. */
    fun identify(authority: CompanionSendAuthority, exact: String): Upload {
        require(exact.length <= 2 * 1024 * 1024)
        val wire = JSONObject(exact)
        require(WireValues.integer(wire, "protocol_version") == 2L && WireValues.bool(wire, "sent") &&
            !WireValues.bool(wire, "private") && WireValues.uuid(wire, "session_id") == authority.sessionId &&
            WireValues.uuid(wire, "device_id") == authority.deviceId &&
            WireValues.integer(wire, "generation") == authority.generation)
        val version = if (wire.get("attachment_version") === JSONObject.NULL) null
            else WireValues.integer(wire, "attachment_version")
        require(version == authority.attachmentVersion)
        val kind = WireValues.text(wire, "kind")
        val id = when (kind) {
            "capture" -> {
                val capture = wire.getJSONObject("capture")
                require(WireValues.uuid(capture, "session_id") == authority.sessionId && !WireValues.bool(capture, "private"))
                WireValues.uuid(capture, "capture_id")
            }
            "handoff_turn" -> {
                require(version == null)
                WireValues.uuid(wire.getJSONObject("turn"), "turn_id")
            }
            "owner_message" -> {
                require(version != null && version > 0 && wire.length() == 10)
                message(wire.getJSONObject("message"))
                WireValues.uuid(wire, "id")
            }
            else -> throw IllegalArgumentException("Unknown Companion upload")
        }
        return Upload(id, kind)
    }

    fun ownerMessage(authority: CompanionSendAuthority, id: UUID, eventJson: String): String {
        require(authority.attachmentVersion?.let { it > 0 } == true)
        val event = JSONObject(eventJson)
        require(event.length() == 2 && WireValues.text(event, "kind") == "owner_message")
        val payload = message(event.getJSONObject("payload"))
        return JSONObject().put("protocol_version", 2).put("sent", true).put("private", false)
            .put("session_id", authority.sessionId.toString()).put("device_id", authority.deviceId.toString())
            .put("generation", authority.generation).put("attachment_version", authority.attachmentVersion)
            .put("kind", "owner_message").put("id", id.toString()).put("message", payload).toString()
    }

    private fun message(source: JSONObject): JSONObject {
        require(source.length() == 2)
        val text = WireValues.text(source, "text")
        require(text.codePointCount(0, text.length) in 1..2000)
        val captures = source.getJSONArray("capture_ids")
        require(captures.length() <= 4)
        val ids = JSONArray()
        for (index in 0 until captures.length()) {
            val value = captures.get(index) as? String ?: throw IllegalArgumentException("Expected capture UUID")
            require(UUID.fromString(value).toString() == value)
            ids.put(value)
        }
        // Keep the byte order stable on retry, independent of how the incoming object was constructed.
        return JSONObject().put("text", text).put("capture_ids", ids)
    }
}
