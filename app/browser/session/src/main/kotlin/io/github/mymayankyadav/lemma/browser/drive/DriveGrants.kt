package io.github.mymayankyadav.lemma.browser.drive

import java.time.Instant
import java.util.UUID
import org.json.JSONObject
import org.lemma.browser.shell.companion.drive.*

internal fun interface GrantOperation {
    fun grant(card: OwnerOperationCard, done: (DecisionOutcome) -> Unit)
}

/** A resource is always a concrete file version or one session's exact HTTPS origin. */
internal object DriveGrants {
    fun file(file: StagedFile): String = JSONObject().put("resource", "file").put("resource_ref", file.ref)
        .put("file_version", file.version).put("access", file.access.wire).toString()

    fun site(session: UUID, tab: DriveLiveTab): String = JSONObject().put("resource", "site")
        .put("resource_ref", session.toString()).put("site", tab.site).put("access", "read_page").toString()

    fun live(scope: String, session: UUID?, files: List<StagedFile>, selected: DriveLiveTab?, now: Instant): Boolean {
        if (session == null) return false
        return when (JSONObject(scope).opt("resource")) {
            "file" -> files.singleOrNull { now < it.expiresAt && file(it) == scope } != null
            "site" -> selected != null && site(session, selected) == scope
            else -> false
        }
    }
}
