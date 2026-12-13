package io.github.mymayankyadav.lemma.browser.features

import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * A34 · Ask never ends in "Could not send your question." The Companion's Hand-off normally records the question with
 * Core (a device-signed turn) and opens Claude with a short code. When this device cannot do that (SDK under 30, no
 * signed-in Core identity, no device enrollment, no `request.authority`, the page not observed), this class takes the
 * same upload requests the Companion builds and keeps them on the device instead: the Companion believes the turn was
 * recorded, opens Claude with the code, and [promptFor] turns the code back into the real question with the page's
 * title and address and the text of every attachment (frame v9-c02-companion-handoff). Nothing leaves the device
 * except what the owner sends to Claude through the chat link. Plain Java and org.json, so it is a JVM unit test.
 */
class LocalHandOffs @JvmOverloads constructor(
    private val now: () -> Instant = Instant::now,
    private val newCode: () -> String = ::randomCode,
) {
    data class Capture(val kind: String, val title: String, val url: String, val text: String?, val hasImage: Boolean)

    private val captures = LinkedHashMap<String, Capture>()
    private val prompts = LinkedHashMap<String, Pair<String, Instant>>()

    /** Remembers one `capture` upload (the Companion sends these before its turn); true for a request that was one. */
    @Synchronized
    fun noteCapture(requestJson: String): Boolean {
        val envelope = JSONObject(requestJson)
        if (envelope.optString("kind") != "capture") return false
        val wire = envelope.getJSONObject("capture")
        val text = wire.optString("text", "").ifEmpty { wire.optString("outline", "") }.ifEmpty { null }
        captures[wire.getString("capture_id")] = Capture(
            kind = wire.optString("kind", "page"), title = wire.optString("title", ""), url = wire.optString("url", ""),
            text = text, hasImage = wire.has("image") || envelope.has("image_base64"),
        )
        while (captures.size > MAX_CAPTURES) captures.remove(captures.keys.first())
        return true
    }

    /**
     * Answers a `handoff_turn` upload with the turn the Companion expects back (the fields of Core's reply), and keeps
     * the full prompt under the new code.
     */
    @Synchronized
    fun turn(requestJson: String): String {
        val turn = JSONObject(requestJson).getJSONObject("turn")
        val ids = turn.getJSONArray("capture_ids")
        val attached = (0 until ids.length()).mapNotNull { captures.remove(ids.getString(it)) }
        val prompt = HandOffPrompt.compose(turn.getString("question"), turn.optString("title", ""), turn.optString("url", ""), attached)
        val code = freshCode()
        val expires = now().plus(LIFETIME).truncatedTo(ChronoUnit.SECONDS)
        prompts.keys.removeAll { prompts.getValue(it).second.isBefore(now()) }
        prompts[code] = prompt to expires
        while (prompts.size > MAX_TURNS) prompts.remove(prompts.keys.first())
        return JSONObject().put("code", code).put("question", turn.getString("question")).put("capture_ids", JSONArray(turn.getJSONArray("capture_ids").toString()))
            .put("url", turn.optString("url", "")).put("title", turn.optString("title", "")).put("state", "open")
            .put("expires_at", expires.toString()).toString()
    }

    /** The prompt kept for a code found in [text] (the Companion's own sentence around the code), or null. */
    @Synchronized
    fun promptFor(text: String): String? {
        for (match in CODE.findAll(text)) {
            val entry = prompts[match.value] ?: continue
            if (!entry.second.isBefore(now())) return entry.first
        }
        return null
    }

    private fun freshCode(): String {
        repeat(20) { newCode().takeIf { it !in prompts }?.let { return it } }
        throw IllegalStateException("No free hand-off code")
    }

    companion object {
        private val CODE = Regex("[A-Z0-9]{3}-[A-Z0-9]{3}")
        private const val MAX_CAPTURES = 24
        private const val MAX_TURNS = 8
        private val LIFETIME: Duration = Duration.ofMinutes(10)
        private val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        private val random = SecureRandom()

        @JvmStatic
        fun randomCode(): String {
            val part = { String(CharArray(3) { ALPHABET[random.nextInt(ALPHABET.length)] }) }
            return "${part()}-${part()}"
        }
    }
}

/** The text Claude receives: the question, then the page, then what the owner attached. */
object HandOffPrompt {
    /** The chat link carries the whole prompt in its address; keep the shared context well inside what it can hold. */
    const val CONTEXT_LIMIT = 3_500

    @JvmStatic
    fun compose(question: String, title: String, url: String, attachments: List<LocalHandOffs.Capture>): String {
        val out = StringBuilder(question.trim())
        val page = listOf(title.trim(), url.trim()).filter { it.isNotEmpty() }
        if (page.isNotEmpty()) out.append("\n\nAbout this page: ").append(page.joinToString(" - "))
        if (attachments.isEmpty()) return out.toString()
        out.append("\n\nShared from the page:")
        var room = CONTEXT_LIMIT
        attachments.forEachIndexed { index, item ->
            val head = "\n${index + 1}. ${label(item.kind)}" + (if (item.url.isNotEmpty() && item.url != url) " from ${item.url}" else "")
            out.append(head)
            val body = item.text?.trim().orEmpty()
            if (body.isNotEmpty()) {
                val share = body.take(maxOf(0, minOf(room, SELECTION)))
                out.append(": \"").append(share).append(if (share.length < body.length) " [cut]" else "").append('"')
                room -= share.length
            } else if (item.hasImage) {
                out.append(" (a picture; open the page in Lemma to see it)")
            }
        }
        return out.toString()
    }

    private const val SELECTION = 3_000

    private fun label(kind: String): String = when (kind) {
        "selection" -> "Selection"
        "element" -> "Element"
        "image" -> "Image"
        "video_moment" -> "Video moment"
        "area" -> "Area"
        "page" -> "Whole page"
        "file" -> "File"
        else -> kind.replace('_', ' ').replaceFirstChar(Char::uppercase)
    }
}
