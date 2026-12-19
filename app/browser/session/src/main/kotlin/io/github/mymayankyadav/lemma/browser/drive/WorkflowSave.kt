package io.github.mymayankyadav.lemma.browser.drive

import io.github.mymayankyadav.lemma.browser.drive.workflow.number
import io.github.mymayankyadav.lemma.browser.drive.workflow.text
import java.time.Instant
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.lemma.browser.shell.companion.drive.DriveLiveTab
import org.lemma.browser.shell.companion.drive.StagedFile

/** An offered version is not a committed file. Keep the displayed candidate and current destination
 * together throughout the existing approval gate, including its post-unlock status refresh. */
internal data class WorkflowSave(
    val destination: String, val current: Long, val versionRef: String, val version: Long,
    val sha256: String, val size: Long, val mime: String, val digest: String,
) {
    val summary get() = "Save " + destination + " v" + current + " → v" + version + " · " + size +
        " bytes · " + mime + "\nSHA-256 " + sha256 + "\nReview " + digest

    companion object {
        private val ref = Regex("[A-Za-z0-9_-]{8,96}")
        private val hash = Regex("[0-9a-f]{64}")
        private val types = setOf("application/pdf", "image/png", "image/jpeg", "image/webp", "text/plain")

        fun read(row: JSONObject): WorkflowSave {
            val value = row.getJSONObject("candidate")
            val binding = row.getJSONObject("binding")
            require(value.length() == 6 && row.text("effect") == "save" && binding.text("profile") == "personal" &&
                binding.text("frame") == "top" && binding.text("field") == "page" &&
                binding.text("site") == binding.text("recipient"))
            return WorkflowSave(binding.text("file_ref"), binding.number("file_version"), value.text("version_ref"),
                value.number("version"), value.text("sha256"), value.number("size"), value.text("mime"),
                value.text("digest")).also {
                require(it.destination.matches(ref) && it.versionRef.matches(ref) && it.current > 0 &&
                    it.version == it.current + 1 && it.version <= Int.MAX_VALUE &&
                    it.sha256.matches(hash) && it.digest.matches(hash) && it.mime in types && it.size in 1..20L * 1024 * 1024)
            }
        }

        /** Only a workspace save can use this classification. The app must independently check the
         * installed read policy and the exact active stage. No DOM operation is being delegated. */
        fun classification(row: JSONObject, generation: Int, tab: DriveLiveTab, files: List<StagedFile>,
                           now: Instant, allowed: (String, Int, String, String) -> Boolean): JSONObject? {
            val save = read(row)
            val binding = row.getJSONObject("binding")
            val file = files.singleOrNull { it.ref == save.destination && it.version.toLong() == save.current } ?: return null
            if (file.expiresAt <= now || Instant.parse(row.text("expires_at")) <= now ||
                row.text("file") != file.name || row.number("size") != file.size ||
                !row.text("sha256").matches(hash) || binding.number("generation") != generation.toLong() ||
                binding.text("tab_ref") != tab.ref || binding.number("tab_version") != tab.version.toLong() ||
                binding.text("profile") != tab.profile.wire || binding.text("site") != tab.site ||
                binding.text("field") != tab.field || tab.fileVersions[save.destination] != file.version) return null
            val request = row.text("ref")
            val revision = row.number("revision")
            val digest = row.text("digest")
            if (!request.matches(ref) || !digest.matches(hash) || revision !in 1..Int.MAX_VALUE.toLong() ||
                !allowed(request, revision.toInt(), digest, save.versionRef)) return null
            val proof = JSONObject().put("ref", request).put("revision", revision).put("digest", digest)
            return JSONObject().put("profile", tab.profile.wire).put("tab_version", tab.version)
                .put("site", tab.site).put("field", tab.field).put("frame", "top").put("recipient", tab.site)
                .put("policy_request", proof).put("policy_facts", JSONArray())
        }
    }
}

/** Bytes passed to the existing enrolled approval key. No candidate information comes from page text. */
internal fun OwnerOperationCard.statement(action: String, device: UUID, enrollment: UUID, key: String,
                                           id: UUID, expires: Long): String {
    require(expires <= expiresAt.toEpochMilli() && (action == "grant_scope") == (scope != null))
    val value = JSONObject().put("domain", domain).put("device_id", device.toString())
        .put("enrollment_id", enrollment.toString()).put("key_id", key).put("statement_id", id.toString())
        .put("task", task).put("ref", ref).put("revision", revision)
        .put("digest", digest).put("generation", generation)
        .put("expires_at", Instant.ofEpochMilli(expires).toString()).put("action", action)
    if (scope != null) value.put("scope", JSONObject(scope))
    if (candidate == null) return value.toString()
    require(domain == "drive-decision-v1" && action in setOf("approve", "deny") && scope == null)
    value.put("candidate_digest", candidate.digest)
    // The Android and desktop JSONObject implementations differ in their iteration order.
    val order = listOf("domain", "device_id", "enrollment_id", "key_id", "statement_id", "task", "ref",
        "revision", "digest", "generation", "expires_at", "action", "candidate_digest")
    return order.joinToString(",", "{", "}") { field ->
        val item = value.get(field)
        JSONObject.quote(field) + ":" + if (item is Number) item.toString() else JSONObject.quote(item as String)
    }
}
