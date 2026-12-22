package io.github.mymayankyadav.lemma.browser.drive

import java.time.Instant
import java.util.Locale
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.lemma.browser.shell.companion.DriveTaskHeaderState
import org.lemma.browser.shell.companion.drive.*
import org.lemma.browser.shell.profiles.TabProfileKind

internal fun JSONArray.objects() = List(length()) { getJSONObject(it) }
private fun JSONArray?.strings() = this?.let { array -> List(array.length()) { array.getString(it) } }.orEmpty()
private fun JSONObject.text(name: String) = opt(name) as? String
private fun JSONObject.ends() = Instant.parse(getString("expires_at"))
private fun String.profile() = TabProfileKind.entries.single { it.wire == this }
private inline fun <reified T : Enum<T>> String.wire(): T = enumValueOf(uppercase(Locale.ROOT))

/** A signed-in device status is the only source of actionable cards. Event text never becomes authority. */
internal class DriveThreadProjection(
    private val base: DriveTaskSnapshot,
    private val status: JSONObject,
    private val now: Instant,
    private val classified: DriveFileTarget? = null,
    private val previous: CaseProgress? = null,
    private val decisionSequences: MutableMap<Pair<String, Int>, Long> = mutableMapOf(),
) {
    private val task = base.task
    private val generation = status.getInt("generation")
    private val cards = mutableListOf<OwnerOperationCard>()
    private val events = mutableListOf<DriveTaskEvent>()
    private val participants = mutableListOf<DriveParticipant>()
    private val documents = mutableMapOf<Long, QuestionDocument>()
    private val live = base.liveTabs
    private val session = base.sessionRef
    private var securityParticipant: Pair<ParticipantRef, NominationRef>? = null

    init {
        check(status.getString("task") == task.value && generation >= 0)
        if (session != null) check(generation > 0 && status.text("browser_session_ref") == session)
    }

    data class State(val snapshot: DriveTaskSnapshot, val generation: Int, val cards: List<OwnerOperationCard>,
                     val securityParticipant: Pair<ParticipantRef, NominationRef>?, val progress: CaseProgress?,
                     val documents: Map<Long, QuestionDocument>)

    /** The signed Owner read supplies both numbers. A live tab can confirm them, never supply them. */
    data class QuestionDocument(val generation: Int, val tabVersion: Int)

    private fun original(row: JSONObject, tab: DriveLiveTab): QuestionDocument? {
        fun number(key: String): Int? = when (val n = row.opt(key)) {
            is Int -> n.takeIf { it > 0 }
            is Long -> n.takeIf { it in 1L..Int.MAX_VALUE.toLong() }?.toInt()
            else -> null
        }
        val source = number("generation") ?: return null
        val version = number("tab_version") ?: return null
        if (session == null || source != generation || version != tab.version) return null
        return QuestionDocument(source, version)
    }

    /** Only one appointment is live. Keep its high-water mark even while a refresh fails.
     * Core advances to revision 2 for the question. Its answer creates the first
     * actionable preview of revision 2, with a digest distinct from the question. */
    data class CaseProgress(
        val task: DriveTaskRef, val generation: Int, val epoch: Int, val appointment: String,
        val ref: String?, val revision: Int, val digest: String?, val phase: Phase, val handle: CaseRef?,
    ) {
        enum class Phase { INVITED, RESERVED, CONFIRMED, QUESTION, PREVIEW, RELEASED, RETIRED }
    }

    val progress: CaseProgress? = observeCase()

    private fun observeCase(): CaseProgress? {
        val old = previous
        if (old != null) check(old.task == task && old.generation == generation)
        val row = status.optJSONObject("security") ?: return old?.copy(phase = CaseProgress.Phase.RETIRED, handle = null)
        val epoch = row.getInt("revision")
        val appointment = row.getString("ref")
        check(epoch > 0 && (old == null || epoch >= old.epoch))
        if (row.has("epoch")) check(row.getInt("epoch") == epoch)
        val prior = old?.takeIf { it.epoch == epoch }
        if (prior != null) check(prior.appointment == appointment)
        val detail = row.optJSONObject("case")
        if (detail == null) {
            // The phone can learn of the next nomination before it has a case.
            // Record that epoch now, without creating any actionable handle.
            val phase = when (row.getString("state")) {
                "invited" -> CaseProgress.Phase.INVITED
                "reserved" -> CaseProgress.Phase.RESERVED
                "confirmed" -> CaseProgress.Phase.CONFIRMED
                else -> CaseProgress.Phase.RETIRED
            }
            if (prior != null) {
                if (phase == CaseProgress.Phase.RETIRED || phase == CaseProgress.Phase.CONFIRMED && prior.ref != null)
                    return prior.copy(phase = CaseProgress.Phase.RETIRED, handle = null)
                check(phase >= prior.phase)
            }
            return CaseProgress(task, generation, epoch, appointment, null, 0, null, phase, null)
        }
        check(row.getString("state") == "confirmed" && session != null)
        val ref = detail.getString("ref")
        val revision = detail.getInt("revision")
        val digest = detail.getString("digest")
        check(revision in 1..2 && digest.matches(Regex("[0-9a-f]{64}")))
        val phase = when (detail.getString("state")) {
            "clarification" -> CaseProgress.Phase.QUESTION.also { check(revision == 2) }
            "preview" -> CaseProgress.Phase.PREVIEW
            "released" -> CaseProgress.Phase.RELEASED
            else -> CaseProgress.Phase.RETIRED
        }
        if (prior != null) {
            check((prior.ref == null || prior.ref == ref) && revision >= prior.revision && prior.phase != CaseProgress.Phase.RETIRED)
            if (revision == prior.revision) {
                check(phase >= prior.phase)
                if (phase == prior.phase || prior.phase != CaseProgress.Phase.QUESTION) check(digest == prior.digest)
                if (phase == prior.phase) return prior
            }
        }
        val handle = if (phase == CaseProgress.Phase.PREVIEW) CaseRef(UUID.randomUUID().toString()) else null
        return CaseProgress(task, generation, epoch, appointment, ref, revision, digest, phase, handle)
    }

    private fun card(row: JSONObject, domain: String, parent: String? = null): OwnerOperationCard =
        OwnerOperationCard(task.value, domain, row.getString("ref"), row.getInt("revision"),
            row.getString("digest"), generation, row.ends(), parent)

    private fun bound(tab: String?, profile: TabProfileKind?): Boolean =
        if (profile == null) tab == null else session != null && live.singleOrNull { it.ref == tab }?.profile == profile

    private fun scope(id: Long, tab: String? = null, profile: TabProfileKind? = null, ends: Instant? = null) =
        DriveEventScope(task, id, profile == TabProfileKind.PRIVATE, tab, profile, session, ends)

    /** The thread shows a question only with the document it was asked on, never the tab's latest one. */
    private fun DriveEventScope.on(document: QuestionDocument?) =
        copy(generation = document?.generation?.toLong(), tabVersion = document?.tabVersion)

    private fun fromEvent(row: JSONObject) {
        if (row.getString("task") != task.value) return
        val profile = row.text("profile")?.profile()
        val tab = row.text("tab_ref")
        if (!bound(tab, profile) || row.getBoolean("transient") != (profile == TabProfileKind.PRIVATE)) return
        val ends = Instant.parse(row.getString("expires"))
        if (ends <= now) return
        val scope = scope(row.getLong("sequence"), tab, profile, ends)
        val body = row.getJSONObject("body")
        val sender = row.getString("from")
        val from = if (sender == "owner") null else ParticipantRef(sender)
        when (body.getString("kind")) {
            "message", "answer" -> events += DriveTaskEvent.Message(scope, from, body.getString("text"))
            "question" -> {
                if (tab == null) {
                    // A signed link can precede local adoption. Neither kind of active session is planning.
                    if (session != null || status.opt("state") == "active" || !status.isNull("browser_session_ref") ||
                        !row.isNull("generation") || !row.isNull("tab_version")) return
                } else {
                    val target = live.singleOrNull { it.ref == tab } ?: return
                    documents[scope.sequence] = original(row, target) ?: return
                }
                events += DriveTaskEvent.Question(scope.on(documents[scope.sequence]), body.getString("id"), from ?: return,
                    body.getString("question"), body.getJSONArray("choices").objects().map { it.getString("label") },
                    body.getBoolean("allow_text"), false, ends)
            }
            "report" -> events += DriveTaskEvent.Report(scope, ResearchReport(body.getString("provider"),
                body.getString("claim") + "\n" + body.getString("source"), 1, 1))
            "handover" -> events += DriveTaskEvent.HandOver(scope, body.optJSONArray("checklist").strings(),
                body.getString("detail"))
            "assessment" -> events += DriveTaskEvent.Assessment(scope, body.getString("assessment").wire(),
                verified = false, endsAt = ends)
        }
    }

    private fun mapped(row: JSONObject): Boolean {
        val binding = row.getJSONObject("binding")
        if (row.opt("effect") != "send") return binding.opt("frame") == "top" && binding.opt("recipient") == binding.opt("site")
        val target = classified ?: return false
        return target.ref == row.opt("ref") && target.revision == row.getInt("revision") &&
            target.digest == row.opt("digest") && target.generation == generation &&
            target.session.toString() == session && target.field == binding.opt("field") &&
            target.frame == binding.opt("frame") && target.recipient == binding.opt("recipient") &&
            target.file.ref == binding.opt("file_ref") && target.file.version == binding.getInt("file_version") &&
            target.file.name == row.opt("file") && target.file.size == row.getLong("size") &&
            target.artifact.sha256 == row.opt("sha256") && target.artifact.mime == row.opt("mime") &&
            target.expiresAt == row.ends() && target.tab == live.lastOrNull()
    }

    private fun decision(row: JSONObject) {
        val binding = row.getJSONObject("binding")
        val profile = binding.getString("profile").profile()
        val tab = binding.getString("tab_ref")
        if (row.getString("task") != task.value || binding.getInt("generation") != generation ||
            row.getBoolean("transient") != (profile == TabProfileKind.PRIVATE) || !bound(tab, profile)) return
        val candidate = if (row.has("candidate")) {
            if (row.opt("tier") != "screen_lock") return
            runCatching { WorkflowSave.read(row) }.getOrNull() ?: return
        } else null
        val card = card(row, "drive-decision-v1").copy(candidate = candidate)
        val consequence = candidate?.summary ?: row.getString("consequence")
        val review = row.getString("review")
        // Kit permanently retires the sequence of any non-waiting decision. A held
        // proposal has no decision yet. Its sole controls belong to the Security card.
        if (review == "held" && row.opt("state") == "waiting") return
        val id = decisionSequences.getOrPut(card.ref to card.revision) {
            2_000_000_000_000L + decisionSequences.size * 2L
        }
        val state = if (review == "blocked" || row.opt("state") == "waiting" && !mapped(row)) DecisionState.CHANGED else when (val state = row.getString("state")) {
            "stale" -> DecisionState.CHANGED
            "executed", "confirmed", "failed" -> DecisionState.DONE
            else -> state.wire<DecisionState>()
        }
        val site = binding.getString("site")
        val field = binding.getString("field")
        val request = DecisionRequest(task, DecisionRef(card.ref), card.revision, card.digest,
            row.getString("tier").wire(), consequence, tab, profile, binding.getInt("tab_version"),
            site, field, row.text("file"), binding.opt("file_version")?.let { binding.getInt("file_version") },
            null, card.expiresAt, consequence, row.getBoolean("transient"),
            row.getString("effect").wire(), state, binding.text("file_ref"), session)
        val scope = scope(id, tab, profile)
        events += DriveTaskEvent.Decision(scope, request)
        val receipt = row.optJSONObject("receipt")
        if (receipt != null) {
            // A phone acknowledgement is never a site receipt.
            events += DriveTaskEvent.Receipt(scope.copy(sequence = id + 1), request.ref, card.revision,
                card.digest, receipt.getString("outcome").wire(), request.file, request.fileVersion, site,
                receipt.getString("claim"))
        } else if (state == DecisionState.WAITING && card.expiresAt > now && mapped(row) &&
            DecisionBinding.matches(request, base, now)) cards += card
    }

    private fun participant(row: JSONObject, id: Long) {
        val role = row.getString("role").wire<ParticipantRole>()
        val ref = ParticipantRef(row.getString("ref"))
        val inputs = row.optJSONArray("inputs").strings()
        val output = listOfNotNull(row.text("output"))
        val ends = row.ends()
        val active = row.getString("state") == "active"
        if (ends <= now) return
        participants += DriveParticipant(ref, row.getString("display_name"), role, inputs + output, ends, active)
        if (role == ParticipantRole.SECURITY) return
        if (row.getString("state") == "requested") events += DriveTaskEvent.Participant(scope(id, ends = ends),
            join = ParticipantJoin(JoinRef(ref.value), role.label, "Main", inputs, output, ends, true))
        if (row.text("digest") != null) cards += card(row, "drive-participant-v1")
    }

    private fun security(row: JSONObject, id: Long, progress: CaseProgress?) {
        val authority = status.optJSONObject("security_request") ?: return
        val rows = status.getJSONArray("requests").objects().filter { it.opt("ref") == authority.opt("ref") }
        val latest = rows.maxOfOrNull { it.getInt("revision") } ?: return
        val held = rows.singleOrNull { it.getInt("revision") == latest } ?: return
        if (held.opt("task") != task.value || held.opt("state") != "waiting" || held.opt("review") != "held" ||
            held.ends() <= now || row.ends() <= now || held.has("receipt") ||
            listOf("revision", "digest").any { held.get(it) != authority.get(it) }) return
        val binding = held.getJSONObject("binding")
        val current = live.lastOrNull()?.takeIf { tab ->
            tab.ref == binding.getString("tab_ref") && tab.profile.wire == binding.getString("profile") &&
                tab.site == binding.getString("site") && tab.field == binding.getString("field") && mapped(held) &&
                (!binding.has("file_ref") || tab.fileVersions[binding.getString("file_ref")] == binding.getInt("file_version"))
        } ?: return
        val document = original(binding, current) ?: return
        val scope = scope(id, current.ref, current.profile, row.ends()).on(document)
        val candidate = row.text("candidate")?.let(::ParticipantRef) ?: return
        val appointment = card(row, APPOINTMENT)
        val nomination = NominationRef(appointment.ref)
        securityParticipant = candidate to nomination
        val member = participants.singleOrNull { it.ref == candidate && it.role == ParticipantRole.SECURITY }
        val candidateName = member?.name ?: candidate.value
        events += DriveTaskEvent.SecurityStatus(scope, participant = member, appointment = SecurityAppointment(nomination,
            row.getString("provider"), candidateName, row.getString("purpose"), listOf("This task"),
            row.optJSONArray("evidence_classes").strings(), row.ends(), row.getString("state") == "reserved"))
        cards += appointment
        val detail = row.optJSONObject("case") ?: return
        if (member?.live(now) != true || detail.ends() <= now || progress == null) return
        val case = card(detail, CASE_RELEASE, appointment.ref).copy(caseHandle = progress.handle)
        val preview = detail.optJSONObject("preview") ?: return
        if (detail.getString("state") == "clarification") {
            documents[id + 1] = document
            events += DriveTaskEvent.Question(scope.copy(sequence = id + 1), detail.getString("answer_to"),
                candidate, detail.getString("question"), listOf("Yes", "No"), false, true, case.expiresAt,
                securityNomination = nomination)
            return
        }
        if (detail.getString("state") != "preview") return
        val observations = preview.getJSONArray("observations").strings().map {
            if (it == "owner_request") SecurityObservation.SCOPE_UNCLEAR else it.wire<SecurityObservation>()
        }
        events += DriveTaskEvent.SecurityCase(scope.copy(sequence = id + 1), SecurityCasePreview(checkNotNull(case.caseHandle),
            preview.getString("goal").wire(), preview.getString("operation").wire(), observations,
            preview.getString("target_relation").wire(), case.expiresAt, true))
        cards += case
    }

    fun project(feed: List<JSONObject>): State {
        feed.forEach(::fromEvent)
        status.getJSONArray("participants").objects().forEachIndexed { index, row ->
            participant(row, 1_000_000_000_000L + index)
        }
        status.getJSONArray("requests").objects().forEach(::decision)
        status.optJSONObject("security")?.let { security(it, 3_000_000_000_000L, progress) }
        val decisions = cards.count { it.domain == "drive-decision-v1" }
        val header = when {
            decisions > 0 -> DriveTaskHeaderState.PausedDecisions(decisions)
            session != null -> DriveTaskHeaderState.PausedTabs(live.size, live.count { it.profile == TabProfileKind.PRIVATE })
            else -> DriveTaskHeaderState.Planning
        }
        val result = base.copy(state = header, participants = participants, events = events,
            reports = events.filterIsInstance<DriveTaskEvent.Report>().filterNot { it.transient }.map { it.report })
        return State(result, generation, cards, securityParticipant, progress, documents)
    }
}
