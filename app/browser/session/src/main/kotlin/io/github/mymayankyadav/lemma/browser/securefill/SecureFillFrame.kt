package io.github.mymayankyadav.lemma.browser.securefill

import org.json.JSONObject
import org.lemma.browser.agent.ElementRef
import org.lemma.browser.rules.Origin
import org.lemma.browser.securefill.FillKind
import java.net.URI
import java.util.UUID

/** The signer authenticates B23's exact flat wire frame, including its renderer ticket. */
internal class SecureFillFrame private constructor(
    val bytes: ByteArray,
    val origin: Origin,
    val kind: FillKind,
    val session: UUID,
    val field: ElementRef,
    val tabId: String,
    val issuedAtMillis: Long,
    val expiresAtMillis: Long,
) {
    val site: String = checkNotNull(URI(origin.value).rawAuthority)
    val title: String = when (kind) {
        FillKind.CODE -> "Approve filling a one-time code"
        FillKind.PASSWORD -> "Approve filling a saved password"
    }

    companion object {
        private const val APPROVAL_LIFETIME = 60_000L
        private const val CODE_LIFETIME = 600_000L
        private val tab = Regex("[a-zA-Z0-9_-]{1,64}")
        private val target = Regex("[0-9]{1,19}/[0-9]{1,19}/[0-9]{1,10}")

        fun parse(bytes: ByteArray, session: UUID, now: Long): SecureFillFrame? {
            if (bytes.size !in 1..4096) return null
            return runCatching {
                val copy = bytes.copyOf()
                val json = JSONObject(copy.toString(Charsets.UTF_8))
                val wireName = json.get("kind") as String
                val kind = FillKind.entries.first { it.wireName == wireName }
                require(json.get("action") == "secret.fill.${kind.wireName}")
                val expiration = number(json.get("expiresAtMillis"))
                require(expiration in (now + 1)..(now + APPROVAL_LIFETIME))
                val origin = checkNotNull(Origin.parse(json.get("origin") as String))
                require(json.get("session") == session.toString())
                val step = json.get("step") as String
                require(UUID.fromString(step).toString() == step)
                val field = ElementRef(json.get("snapshot") as String, json.get("field") as String)
                val tabId = json.get("tab") as String
                require(tab.matches(tabId) && target.matches(json.get("target") as String))
                require(number(json.get("version")) == 1L)

                var deadline = expiration
                if (kind == FillKind.CODE) {
                    val sender = json.get("sender") as String
                    require(sender.length in 1..80 && sender.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() })
                    val arrival = number(json.get("arrivalMillis"))
                    require(arrival in 0..now && now - arrival < CODE_LIFETIME)
                    deadline = minOf(deadline, arrival + CODE_LIFETIME)
                } else {
                    require(json.get("sender") === JSONObject.NULL && json.get("arrivalMillis") === JSONObject.NULL)
                }
                val keys = listOf("action", "arrivalMillis", "expiresAtMillis", "field", "kind", "origin", "sender",
                    "session", "snapshot", "step", "tab", "target", "version")
                require(json.length() == keys.size)
                val canonical = keys.joinToString(",", "{", "}") { key ->
                    val value = json.get(key)
                    "\"$key\":" + if (value is String) quote(value) else value.toString()
                }
                require(copy.contentEquals(canonical.toByteArray(Charsets.UTF_8)))
                SecureFillFrame(copy, origin, kind, session, field, tabId, expiration - APPROVAL_LIFETIME, deadline)
            }.getOrNull()
        }

        private fun number(value: Any): Long = when (value) {
            is Int -> value.toLong()
            is Long -> value
            else -> throw IllegalArgumentException("Expected an integer")
        }

        private fun quote(value: String): String = buildString {
            append('"')
            for (char in value) {
                when (char) {
                    '"', '\\' -> append('\\').append(char)
                    in '\u0000'..'\u001f' -> append("\\u").append(char.code.toString(16).padStart(4, '0'))
                    else -> append(char)
                }
            }
            append('"')
        }
    }
}
