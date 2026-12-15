package io.github.mymayankyadav.lemma.browser.drive

import android.net.Uri
import io.github.mymayankyadav.lemma.browser.session.SessionPage
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject
import org.lemma.browser.agent.tabs.DriveTabBinding
import org.lemma.browser.shell.companion.DriveTaskHeaderState
import org.lemma.browser.shell.companion.drive.*
import org.lemma.browser.shell.profiles.TabProfileKind

/** The Companion receives a local, immutable view. Only the serial worker talks to Core. */
internal class AndroidDriveTaskHost(
    private val channel: DriveTaskChannel,
    private val worker: Executor,
    private val main: Executor,
    private val upload: (DriveTaskRef, Uri, FileAccess) -> StagedFile?,
    private val decisions: OwnerOperation,
    private val inbox: (DecisionRef) -> Unit,
    private val changed: (DriveTaskSnapshot?) -> Unit,
) : DriveTaskHost, AutoCloseable {
    private val security = SecurityOperations(decisions)
    private val participants = ParticipantOperations(decisions) { candidate ->
        state?.securityParticipant?.takeIf { it.first == candidate }?.second
    }
    private val creating = AtomicBoolean()
    private val refreshing = AtomicBoolean()
    @Volatile private var closed = false
    @Volatile private var state: DriveThreadProjection.State? = null
    @Volatile private var selected: DriveTaskRef? = null
    @Volatile private var active: UUID? = null
    @Volatile private var tabs: List<DriveLiveTab> = emptyList()
    @Volatile private var files: List<StagedFile> = emptyList()
    private var title = ""
    @Volatile private var workerRequests = emptyList<WorkerRequest>()
    data class WorkerRequest(val role: String, val inputs: List<String>, val output: String, val reportsTo: ParticipantRef)
    fun workers() = workerRequests
    @Volatile private var feed = emptyList<JSONObject>()
    @Volatile private var linked: UUID? = null
    @Volatile private var activeGeneration: Int? = null
    @Volatile private var policy: Pair<DriveTabBinding, List<String>>? = null
    var showThread: () -> Unit = {}
    var nativeCurrent: (UUID, DriveLiveTab) -> Boolean = { _, _ -> false }

    fun snapshot(): DriveTaskSnapshot? = state?.snapshot?.takeIf {
        live(it.task) && it.sessionRef == active?.toString()
    }
    fun live(task: DriveTaskRef) = !closed && task == selected

    override fun createTask(draft: DriveTaskDraft, done: (DriveTaskRef?) -> Unit) {
        if (closed || selected != null || !creating.compareAndSet(false, true)) return done(null)
        worker.execute {
            val ref = runCatching {
                check(!closed)
                val args = JSONObject().put("title", draft.title).put("goal", draft.goal)
                if (draft.publicBrief != null) args.put("brief", draft.publicBrief)
                val reply = channel.invoke("create", null, args) as JSONObject
                val task = DriveTaskRef(reply.getString("ref"))
                check(!closed && task.value.matches(Regex("[A-Za-z0-9_-]{8,96}")))
                title = draft.title
                selected = task
                task
            }.getOrNull()
            if (ref != null) refresh()
            main.execute { creating.set(false); done(ref?.takeIf(::live)) }
        }
    }

    override fun stageFile(task: DriveTaskRef, uri: Uri, access: FileAccess, done: (StagedFile?) -> Unit) {
        if (!live(task)) return done(null)
        worker.execute {
            val staged = runCatching {
                check(live(task))
                val result = checkNotNull(upload(task, uri, access))
                check(live(task))
                files = files.filterNot { it.ref == result.ref } + result
                result
            }.getOrNull()
            if (staged != null) refresh()
            main.execute { done(if (live(task)) staged else null) }
        }
    }

    override fun send(task: DriveTaskRef, text: String, to: List<ParticipantRef>, answerTo: String?) {
        val view = snapshot()?.takeIf { it.task == task } ?: return
        val question = answerTo?.let { ref ->
            view.events.filterIsInstance<DriveTaskEvent.Question>().singleOrNull {
                it.ref == ref && it.state == QuestionState.WAITING && Instant.now() < it.endsAt
            } ?: return
        }
        val clarification = question?.clarification == true
        if (clarification && text !in listOf("Yes", "No")) return
        val recipients = if (clarification) emptyList() else to.distinct()
        if (recipients.any { target -> view.participants.none {
            it.ref == target && it.role != ParticipantRole.SECURITY && it.live(Instant.now())
        } }) return
        val args = JSONObject().put("text", text).put("to", JSONArray(recipients.map { it.value }))
        if (answerTo != null) args.put("answer_to", answerTo)
        if (!clarification && question?.scope?.tabRef != null) {
            args.put("tab_ref", question.scope.tabRef).put("profile", question.scope.profile?.wire)
                .put("generation", state?.generation)
        }
        worker.execute {
            if (!live(task) || view.sessionRef != active?.toString()) return@execute
            runCatching { channel.invoke("say", task.value, args) }
            refresh()
        }
    }

    fun invite(role: String, inputs: List<String>, output: String, reportsTo: ParticipantRef, done: (String?) -> Unit) {
        val requested = WorkerRequest(role, inputs.toList(), output, reportsTo)
        val task = selected ?: return done(null)
        if (requested !in workers() || !live(task)) return done(null)
        worker.execute {
            val invitation = runCatching {
                check(live(task) && requested in workers())
                val body = JSONObject().put("role", role).put("inputs", JSONArray(requested.inputs))
                    .put("output", output).put("reports_to", reportsTo.value)
                (channel.invoke("invite", task.value, body) as JSONObject).getString("invitation")
            }.getOrNull()
            main.execute { done(invitation?.takeIf { live(task) }) }
            refresh()
        }
    }

    fun grantFile(participant: ParticipantRef, file: StagedFile, done: (DecisionOutcome) -> Unit) {
        if (file !in files) return done(DecisionOutcome.CHANGED)
        grant(participant, DriveGrants.file(file), done)
    }

    fun grantSite(participant: ParticipantRef, tab: DriveLiveTab, done: (DecisionOutcome) -> Unit) {
        val session = active ?: return done(DecisionOutcome.CHANGED)
        if (tab != currentTabs().lastOrNull()) return done(DecisionOutcome.CHANGED)
        grant(participant, DriveGrants.site(session, tab), done)
    }

    private fun grant(participant: ParticipantRef, scope: String, done: (DecisionOutcome) -> Unit) {
        val grant = decisions as? GrantOperation ?: return done(DecisionOutcome.UNAVAILABLE)
        val card = presented("drive-participant-v1", participant.value)?.copy(scope = scope)
            ?: return done(DecisionOutcome.CHANGED)
        if (!scopeLive(card)) return done(DecisionOutcome.CHANGED)
        grant.grant(card, done)
    }

    private fun scopeLive(card: OwnerOperationCard): Boolean {
        val scope = card.scope ?: return true
        val participant = snapshot()?.participants?.singleOrNull { it.ref.value == card.ref } ?: return false
        return participant.role != ParticipantRole.SECURITY && participant.live(Instant.now()) &&
            DriveGrants.live(scope, active, files, currentTabs().lastOrNull(), Instant.now())
    }

    override fun decide(request: DecisionRef, revision: Int, allow: Boolean, done: (DecisionOutcome) -> Unit) =
        decisions.submit("drive-decision-v1", request.value, if (allow) "approve" else "deny", revision, done)
    override fun confirmParticipant(join: JoinRef, allow: Boolean, done: (DecisionOutcome) -> Unit) =
        participants.confirmParticipant(join, allow, done)
    override fun revokeParticipant(participant: ParticipantRef) = participants.revokeParticipant(participant)
    override fun confirmAppointment(nomination: NominationRef, allow: Boolean, done: (DecisionOutcome) -> Unit) =
        security.confirmAppointment(nomination, allow, done)
    override fun releaseCase(case: CaseRef, done: (DecisionOutcome) -> Unit) = security.releaseCase(case, done)
    override fun handleCaseMyself(case: CaseRef) = security.handleCaseMyself(case)
    override fun openInInbox(request: DecisionRef) {
        if (presented("drive-decision-v1", request.value) != null) inbox(request)
    }

    fun presented(domain: String, ref: String): OwnerOperationCard? {
        val current = state ?: return null
        val view = snapshot() ?: return null
        if (view !== current.snapshot) return null
        val card = current.cards.singleOrNull { it.domain == domain && it.ref == ref } ?: return null
        if (card.expiresAt <= Instant.now()) return null
        if (domain == "drive-decision-v1") {
            val request = view.events.filterIsInstance<DriveTaskEvent.Decision>().singleOrNull {
                it.request.ref.value == ref && it.request.revision == card.revision
            }?.request ?: return null
            if (!DecisionBinding.matches(request, view.copy(liveTabs = currentTabs()), Instant.now()) ||
                !DecisionBinding.current(request, view)) return null
        }
        return card
    }

    /** Fetch a fresh signed-channel status both before authentication and before accepting the signature. */
    fun recheck(card: OwnerOperationCard): Boolean {
        val task = selected ?: return false
        val base = card.copy(scope = null)
        fun native() = active?.let { session -> currentTabs().lastOrNull()?.let { nativeCurrent(session, it) } == true }
            ?: (card.domain == "drive-participant-v1" && card.scope == null)
        if (!native() || base != presented(card.domain, card.ref) || !scopeLive(card)) return false
        val status = channel.invoke("status", task.value, JSONObject()) as JSONObject
        val fresh = project(task, status, emptyList())
        return fresh.cards.singleOrNull { it.ref == card.ref && it.domain == card.domain } == base &&
            base == presented(card.domain, card.ref) && scopeLive(card) && native()
    }

    private fun currentTabs(): List<DriveLiveTab> {
        val versions = files.filter { it.expiresAt > Instant.now() }.associate { it.ref to it.version }
        return tabs.map { it.copy(fileVersions = versions) }
    }

    private fun project(task: DriveTaskRef, status: JSONObject, records: List<JSONObject>): DriveThreadProjection.State {
        check(live(task))
        val base = DriveTaskSnapshot(task, title, DriveTaskHeaderState.Planning, files,
            sessionRef = active?.toString(), liveTabs = currentTabs())
        return DriveThreadProjection(base, status, Instant.now()).project(records)
    }

    fun refresh() {
        val task = selected ?: return
        if (!live(task) || !refreshing.compareAndSet(false, true)) return
        worker.execute {
            try {
                val status = channel.invoke("status", task.value, JSONObject()) as JSONObject
                val session = active
                val linkedId = (status.opt("browser_session_ref") as? String)?.let(UUID::fromString)
                if (session != null && linkedId != session) return@execute
                linked = linkedId
                val after = feed.lastOrNull()?.getLong("sequence") ?: 0L
                val rows = channel.invoke("events", task.value, JSONObject().put("after", after)) as JSONArray
                val records = (feed + rows.objects()).filter { row ->
                    row.getString("task") == task.value && Instant.parse(row.getString("expires")) > Instant.now() &&
                        (!row.getBoolean("transient") || session != null && tabs.any { it.ref == row.opt("tab_ref") })
                }.takeLast(500)
                val result = project(task, status, records)
                if (live(task) && session == active) {
                    workerRequests = status.optJSONArray("pending_workers")?.objects().orEmpty().map {
                        val inputs = it.getJSONArray("inputs")
                        WorkerRequest(it.getString("role"), List(inputs.length()) { index -> inputs.getString(index) },
                            it.getString("output"), ParticipantRef(it.getString("reports_to")))
                    }
                    feed = records
                    state = result
                }
            } catch (_: Exception) {
                // A failed refresh must never keep an old approval actionable.
                state = null
            } finally {
                refreshing.set(false)
                main.execute { changed(snapshot()) }
            }
        }
    }

    fun session(session: UUID): DriveTaskBinding? {
        val task = selected ?: return null
        val current = state ?: return null
        if (!live(task) || active != null) return null
        if (linked != null && linked != session) return null
        val generation = if (linked == session) current.generation else Math.addExact(current.generation, 1)
        active = session
        if (linked == session) activeGeneration = generation
        val started = AtomicBoolean(linked == session)
        fun activate() {
            if (!started.compareAndSet(false, true)) return
            worker.execute {
                if (!live(task) || active != session) return@execute
                val result = runCatching {
                    lifecycle(task, "session_start", session, current.generation, "active")
                }.getOrNull()
                if (result == generation) {
                    if (!live(task) || active != session) {
                        runCatching { lifecycle(task, "session_end", session, generation, "paused") }
                        return@execute
                    }
                    linked = session
                    activeGeneration = generation
                    refresh()
                } else state = null
            }
        }
        return DriveTaskBinding(task.value, generation, session,
            { live(task) && active == session && state?.generation == generation &&
                state?.snapshot?.sessionRef == session.toString() },
            { binding, url, identities -> observe(task, session, generation, binding, url, identities) },
            { if (active == session) endSession() }, ::activate,
            { files.map { it.name to it.expiresAt.toEpochMilli() } }, { showThread() },
            { binding, facts -> policy = facts?.let { binding to it } })
            .also { if (linked == session) refresh() }
    }

    private fun lifecycle(task: DriveTaskRef, operation: String, session: UUID, generation: Int, state: String): Int {
        val result = channel.invoke(operation, task.value, JSONObject().put("generation", generation)
            .put("browser_session_ref", session.toString())) as JSONObject
        require(result.getString("state") == state)
        return result.getInt("generation").also { require(it == Math.addExact(generation, 1)) }
    }

    private fun observe(task: DriveTaskRef, session: UUID, generation: Int, binding: DriveTabBinding, url: String,
                        liveTabs: List<DriveTabBinding>) {
        if (!live(task) || active != session) return
        val site = checkNotNull(SessionPage.selected(url)?.let(SessionPage::origin)).value
        val facts = policy?.takeIf { it.first == binding }?.second
        require(site.length <= 128 && binding.tabVersion in 1..Int.MAX_VALUE.toLong())
        val verified = DriveLiveTab(binding.tabRef, TabProfileKind.entries.single { it.wire == binding.profile.wireName },
            binding.tabVersion.toInt(), site, "page")
        val previous = tabs
        val retained = previous.filter { tab -> tab.ref != binding.tabRef && liveTabs.any {
            it.tabRef == tab.ref && it.tabVersion == tab.version.toLong() && it.profile.wireName == tab.profile.wire
        } }
        tabs = retained + verified
        val stale = previous.map { it.ref } - liveTabs.map { it.tabRef }.toSet()
        worker.execute {
            if (!live(task) || active != session) return@execute
            runCatching {
                fun report(ref: String, snapshot: Any) {
                    check(live(task) && active == session)
                    channel.invoke("tab", task.value, JSONObject().put("generation", generation)
                        .put("tab_ref", ref).put("snapshot", snapshot))
                }
                stale.forEach { report(it, JSONObject.NULL) }
                report(verified.ref, JSONObject().put("profile", verified.profile.wire)
                    .put("tab_version", verified.version).put("site", site).put("frame", "top")
                    .put("field", verified.field).put("recipient", site).also { observation ->
                        if (facts != null) observation.put("policy_facts", JSONArray(facts))
                    })
            }.onFailure { tabs = emptyList(); state = null }
            refresh()
        }
    }

    private fun endSession() {
        val session = active
        val task = selected
        val generation = activeGeneration
        active = null
        linked = null
        activeGeneration = null
        policy = null
        tabs = emptyList()
        state = null
        workerRequests = emptyList()
        feed = emptyList()
        if (session != null && task != null && generation != null) worker.execute {
            runCatching { lifecycle(task, "session_end", session, generation, "paused") }
            refresh()
        }
    }

    fun stop(task: DriveTaskRef) {
        if (!live(task)) return
        selected = null
        endSession()
        files = emptyList()
        title = ""
        changed(null)
        worker.execute { runCatching { channel.invoke("stop", task.value, JSONObject()) } }
    }

    override fun close() {
        closed = true
        selected = null
        endSession()
        files = emptyList()
        title = ""
    }
}
