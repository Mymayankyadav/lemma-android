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
    private val inviting = AtomicBoolean()
    private val refreshing = AtomicBoolean()
    @Volatile private var closed = false
    @Volatile private var state: DriveThreadProjection.State? = null
    private var caseProgress: DriveThreadProjection.CaseProgress? = null
    private val decisionSequences = mutableMapOf<Pair<String, Int>, Long>()
    @Volatile private var selected: DriveTaskRef? = null
    @Volatile private var active: UUID? = null
    @Volatile private var tabs: List<DriveLiveTab> = emptyList()
    @Volatile private var files: List<StagedFile> = emptyList()
    private var title = ""
    @Volatile private var observationEpoch = 0L
    @Volatile private var after = 0L
    @Volatile private var workerRequests = emptyList<WorkerRequest>()
    data class WorkerRequest(val role: String, val inputs: List<String>, val output: String, val reportsTo: ParticipantRef)
    fun workers() = workerRequests
    @Volatile private var feed = emptyList<JSONObject>()
    @Volatile private var linked: UUID? = null
    @Volatile private var activeGeneration: Int? = null
    @Volatile internal var filePort: DriveFilePort? = null
    internal var fileFetch: ((java.net.URI, ByteArray, () -> Boolean) -> Unit)? = null
    @Volatile private var classified: DriveFileTarget? = null
    var showThread: () -> Unit = {}
    var eligible: () -> Boolean = { true }
    var workflowSaveAllowed: (UUID, DriveLiveTab, String, Int, String, String) -> Boolean =
        { _, _, _, _, _, _ -> false }
    var nativeCurrent: (UUID, DriveLiveTab) -> Boolean = { _, _ -> false }
    /** The installed host keeps the Stop on the phone until Core confirms it. */
    var stopTask: (DriveTaskRef) -> Unit = { task ->
        worker.execute { runCatching { channel.invoke("stop", task.value, JSONObject()) } }
    }
    var revoked: (DecisionOutcome) -> Unit = {}

    fun snapshot(): DriveTaskSnapshot? = state?.snapshot?.takeIf {
        live(it.task) && it.sessionRef == active?.toString()
    }
    fun live(task: DriveTaskRef) = !closed && task == selected && eligible()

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
        val displayed = state ?: return
        val view = snapshot()?.takeIf { it === displayed.snapshot && it.task == task } ?: return
        val question = answerTo?.let { ref ->
            view.events.filterIsInstance<DriveTaskEvent.Question>().singleOrNull {
                it.ref == ref && it.state == QuestionState.WAITING && Instant.now() < it.endsAt
            } ?: return
        }
        val document = question?.let { displayed.documents[it.scope.sequence] }
        if (question != null && !currentQuestion(question, document)) return
        val clarification = question?.clarification == true
        if (clarification && text !in listOf("Yes", "No")) return
        if (question != null && !question.allowText && text !in question.choices) return
        val recipients = if (clarification) emptyList() else to.distinct()
        if (question != null && !clarification && recipients != listOf(question.from)) return
        if (recipients.any { target -> view.participants.none {
            it.ref == target && it.role != ParticipantRole.SECURITY && it.live(Instant.now())
        } }) return
        val args = JSONObject().put("text", text).put("to", JSONArray(recipients.map { it.value }))
        if (answerTo != null) args.put("answer_to", answerTo)
        if (!clarification && question?.scope?.tabRef != null) {
            args.put("tab_ref", question.scope.tabRef).put("profile", question.scope.profile?.wire)
                .put("generation", document?.generation ?: return)
        }
        worker.execute {
            if (!live(task) || view.sessionRef != active?.toString()) return@execute
            if (question != null) {
                if (document != null) {
                    // The selected seat vouches for its entire reported set, including background tabs.
                    val session = active ?: return@execute
                    val selectedTab = currentTabs().lastOrNull() ?: return@execute
                    if (!nativeCurrent(session, selectedTab)) return@execute
                }
                if (!currentQuestion(question, document)) return@execute
            }
            runCatching { channel.invoke("say", task.value, args) }
            refresh()
        }
    }

    private fun currentQuestion(question: DriveTaskEvent.Question, document: DriveThreadProjection.QuestionDocument?): Boolean {
        val current = state ?: return false
        val view = snapshot() ?: return false
        val scope = question.scope
        if (view !== current.snapshot || view.sessionRef != scope.sessionRef || question.endsAt <= Instant.now() ||
            view.events.filterIsInstance<DriveTaskEvent.Question>().singleOrNull { it.ref == question.ref } != question ||
            current.documents[scope.sequence] != document) return false
        if (scope.tabRef == null) return document == null && active == null && linked == null
        if (document == null || document.generation != activeGeneration || document.generation != current.generation) return false
        val tab = tabs.singleOrNull { it.ref == scope.tabRef } ?: return false
        return tab.profile == scope.profile && tab.version == document.tabVersion
    }

    fun invite(role: String, inputs: List<String>, output: String, reportsTo: ParticipantRef, done: (String?) -> Unit) {
        val requested = WorkerRequest(role, inputs.toList(), output, reportsTo)
        requestInvitation(requested) { done(it?.prompt) }
    }

    fun needsMain() = snapshot()?.participants?.none { it.role == ParticipantRole.MAIN } == true

    fun inviteMain(done: (WorkerInvitation?) -> Unit) = requestInvitation(null, done)

    fun requestInvitation(request: WorkerRequest?, done: (WorkerInvitation?) -> Unit) {
        val task = selected ?: return done(null)
        fun valid() = live(task) && (if (request == null) needsMain() else request in workers())
        if (!valid() || !inviting.compareAndSet(false, true)) return done(null)
        worker.execute {
            val invitation = runCatching {
                check(valid())
                val body = JSONObject().put("role", request?.role ?: "main")
                    .put("inputs", JSONArray(request?.inputs.orEmpty()))
                    .put("output", request?.output ?: JSONObject.NULL)
                    .put("reports_to", request?.reportsTo?.value ?: JSONObject.NULL)
                val result = channel.invoke("invite", task.value, body) as JSONObject
                val expires = Instant.parse(result.getString("expires_at"))
                check(expires > Instant.now())
                WorkerInvitation(request?.role ?: "Main", request?.inputs?.joinToString() ?: "None",
                    request?.output ?: "None", expires, result.getString("invitation"))
            }.getOrNull()
            main.execute {
                inviting.set(false)
                done(invitation?.takeIf { live(task) && (request != null || needsMain()) })
            }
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
    override fun revokeParticipant(participant: ParticipantRef) =
        participants.revokeParticipant(participant) { revoked(it) }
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
        val card = current.cards.singleOrNull { it.domain == domain && it.displayedRef == ref } ?: return null
        if (card.expiresAt <= Instant.now()) return null
        if (domain == "drive-decision-v1") {
            val request = view.events.filterIsInstance<DriveTaskEvent.Decision>().singleOrNull {
                it.request.ref.value == ref && it.request.revision == card.revision
            }?.request ?: return null
            if (request.tabRef != currentTabs().lastOrNull()?.ref ||
                !DecisionBinding.matches(request, view.copy(liveTabs = currentTabs()), Instant.now()) ||
                !DecisionBinding.current(request, view)) return null
        }
        return card
    }

    /** Fetch a fresh signed-channel status both before authentication and before accepting the signature. */
    fun recheck(card: OwnerOperationCard): Boolean = recheck(card, ending = false)

    /** Revoke only removes access, so it does not depend on the page in the selected tab. */
    fun recheckRevoke(card: OwnerOperationCard): Boolean = recheck(card, ending = true)

    private fun recheck(card: OwnerOperationCard, ending: Boolean): Boolean {
        val task = selected ?: return false
        val base = card.copy(scope = null)
        fun native() = ending || active?.let { session -> currentTabs().lastOrNull()?.let { nativeCurrent(session, it) } == true }
            ?: (card.domain == "drive-participant-v1" && card.scope == null)
        if (!native() || base != presented(card.domain, card.displayedRef) || !scopeLive(card)) return false
        val displayed = state ?: return false
        val status = channel.invoke("status", task.value, JSONObject()) as JSONObject
        val fresh = synchronized(this) {
            try {
                val projection = observeStatus(task, status)
                if (state !== displayed) return false
                projection.project(emptyList())
            } catch (_: Exception) {
                state = null
                return false
            }
        }
        if (card.domain == "drive-decision-v1" || card.domain == APPOINTMENT || card.domain == CASE_RELEASE) {
            val target = classified
            if (target != null && !targetLive(target)) return false
            if (target != null && filePort?.read(target)?.facts?.isEmpty() != true) return false
        }
        return fresh.cards.singleOrNull { it.ref == card.ref && it.domain == card.domain } == base &&
            base == presented(card.domain, card.displayedRef) && scopeLive(card) && native()
    }

    private fun currentTabs(): List<DriveLiveTab> {
        val versions = files.filter { it.expiresAt > Instant.now() }.associate { it.ref to it.version }
        val live = tabs
        return live.mapIndexed { index, tab ->
            if (index == live.lastIndex) tab.copy(fileVersions = versions) else tab
        }
    }

    private fun securityAction(event: DriveTaskEvent) =
        event is DriveTaskEvent.SecurityCase || event is DriveTaskEvent.SecurityStatus ||
            event is DriveTaskEvent.Question && event.clarification

    /** Consume a verified status before any later RPC or projection can fail.
     * Keep the live task and tab identities, but retire stale actions now. Only
     * a full refresh publishes the new preview alongside its matching feed. */
    @Synchronized private fun observeStatus(task: DriveTaskRef, status: JSONObject): DriveThreadProjection {
        check(live(task))
        val base = DriveTaskSnapshot(task, title, DriveTaskHeaderState.Planning, files,
            sessionRef = active?.toString(), liveTabs = currentTabs(), generation = activeGeneration?.toLong())
        if (active != null) check(activeGeneration == status.getInt("generation"))
        val projection = DriveThreadProjection(base, status, Instant.now(), classified, caseProgress, decisionSequences)
        if (projection.progress != caseProgress) {
            caseProgress = projection.progress
            state = state?.let { old ->
                val events = old.snapshot.events.filterNot(::securityAction)
                old.copy(snapshot = old.snapshot.copy(events = events), cards = emptyList(),
                    securityParticipant = null, progress = caseProgress)
            }
        }
        return projection
    }

    private fun target(task: DriveTaskRef, session: UUID, status: JSONObject, row: JSONObject): DriveFileTarget? {
        if (row.opt("effect") != "send" || active != session || status.opt("task") != task.value ||
            status.opt("browser_session_ref") != session.toString()) return null
        val generation = status.getInt("generation")
        val binding = row.getJSONObject("binding")
        val live = currentTabs().lastOrNull() ?: return null
        if (generation != activeGeneration || binding.getInt("generation") != generation ||
            binding.getString("tab_ref") != live.ref || binding.getString("profile") != live.profile.wire ||
            binding.getInt("tab_version") != live.version || binding.getString("site") != live.site) return null
        val field = binding.getString("field")
        val file = files.singleOrNull { it.ref == binding.getString("file_ref") &&
            it.version == binding.getInt("file_version") && it.expiresAt > Instant.now() } ?: return null
        if (!row.has("sha256") || !row.has("expires_at")) return null
        val artifact = DriveArtifact(row.getString("file"), row.getLong("size"),
            row.getString("sha256"), row.getString("mime"))
        return DriveFileTarget(task.value, session, generation, row.getString("ref"), row.getInt("revision"),
            row.getString("digest"), live.copy(field = field), binding.getString("frame"), field,
            binding.getString("recipient"), file, artifact, Instant.parse(row.getString("expires_at")))
    }

    private fun targetLive(target: DriveFileTarget): Boolean {
        val actual = currentTabs().lastOrNull() ?: return false
        return !closed && selected?.value == target.task && active == target.session &&
            activeGeneration == target.generation && actual.copy(field = target.field) == target.tab &&
            target.expiresAt > Instant.now() && target.file in files && target.file.expiresAt > Instant.now() && nativeCurrent(target.session, actual)
    }

    /** One inert proposal at a time. No page-level observation can authorize a concrete operation. */
    private fun processFiles(task: DriveTaskRef, session: UUID, status: JSONObject): Boolean {
        val selected = currentTabs().lastOrNull()
        val generation = status.getInt("generation")
        if (selected != null && active == session && activeGeneration == generation) {
            for (row in status.optJSONArray("pending_classifications")?.objects().orEmpty()) {
                if (row.opt("effect") != "save" || !row.has("candidate")) continue
                val proof = runCatching {
                    WorkflowSave.classification(row, generation, selected, files, Instant.now()) { ref, rev, digest, document ->
                        workflowSaveAllowed(session, selected, ref, rev, digest, document)
                    }
                }.getOrNull() ?: continue
                val request = proof.getJSONObject("policy_request")
                fun current() = active == session && activeGeneration == generation && currentTabs().lastOrNull() == selected &&
                    workflowSaveAllowed(session, selected, request.getString("ref"),
                        request.getInt("revision"), request.getString("digest"), row.getJSONObject("candidate").getString("version_ref"))
                if (!current()) return false
                return channel.classifySave(task.value, JSONObject().put("generation", generation)
                    .put("tab_ref", selected.ref).put("snapshot", proof), ::current)
            }
        }
        val port = filePort ?: return false
        fun authorized(previous: DriveFileTarget, claim: UUID): Boolean {
            if (!targetLive(previous)) return false
            val fresh = channel.invoke("status", task.value, JSONObject()) as JSONObject
            val row = fresh.getJSONArray("requests").objects().singleOrNull {
                it.opt("claim") == claim.toString() && it.opt("state") in setOf("claimed", "uncertain") &&
                    it.opt("review") in setOf("unneeded", "satisfied") && it.opt("tier") == "screen_lock"
            } ?: return false
            return target(task, session, fresh, row) == previous && targetLive(previous)
        }
        val execution = fileFetch?.let { DriveFileExecution(channel, port, ::targetLive, ::authorized, it) }
            ?: DriveFileExecution(channel, port, ::targetLive, ::authorized)
        for (row in status.getJSONArray("requests").objects()) {
            if (row.opt("state") !in setOf("approved", "claimed", "uncertain")) continue
            val target = target(task, session, status, row) ?: continue
            val prior = classified ?: continue
            if (target != prior) continue
            if (execution.execute(target, row)) return true
        }
        for (row in status.optJSONArray("pending_classifications")?.objects().orEmpty()) {
            val target = target(task, session, status, row) ?: continue
            if (!execution.classify(target) || !targetLive(target)) continue
            synchronized(this) {
                if (active != session || currentTabs().lastOrNull()?.copy(field = target.field) != target.tab) return false
                tabs = tabs.dropLast(1) + target.tab.copy(fileVersions = emptyMap())
                classified = target
            }
            return true
        }
        return false
    }

    private fun retain(row: JSONObject) = !row.getBoolean("transient") || active != null &&
        row.opt("profile") == TabProfileKind.PRIVATE.wire &&
        tabs.any { it.ref == row.opt("tab_ref") && it.profile == TabProfileKind.PRIVATE }

    // The channel is incremental. An answer withdraws its question even when
    // the two records arrive on different polls or the thread is remounted.
    private fun unresolved(rows: List<JSONObject>): List<JSONObject> {
        val answered = rows.mapNotNull { row ->
            val body = row.getJSONObject("body")
            if (row.opt("from") == "owner" && body.opt("kind") == "answer") body.opt("answer_to") as? String else null
        }.toSet()
        return rows.filterNot { row ->
            val body = row.getJSONObject("body")
            body.opt("kind") == "question" && body.optString("id") in answered
        }
    }

    // Questions and replies on a tab belong to its exact document version.
    // Ordinary history has the longer lifetime of the tab itself.
    private fun withdrawCarriers(stale: Set<String>): Set<Long> {
        val removed = feed.filter { row ->
            row.optString("tab_ref") in stale && row.getJSONObject("body").optString("kind") in setOf("question", "answer")
        }.map { it.getLong("sequence") }.toSet()
        feed = feed.filter { retain(it) && it.getLong("sequence") !in removed }
        return removed
    }

    fun refresh() {
        val task = selected ?: return
        if (!live(task) || !refreshing.compareAndSet(false, true)) return
        worker.execute {
            try {
                val epoch = observationEpoch
                var status = channel.invoke("status", task.value, JSONObject()) as JSONObject
                val session = active
                observeStatus(task, status)
                val linkedId = (status.opt("browser_session_ref") as? String)?.let(UUID::fromString)
                if (session != null && linkedId != session) { state = null; return@execute }
                linked = linkedId
                if (session != null && processFiles(task, session, status)) {
                    status = channel.invoke("status", task.value, JSONObject()) as JSONObject
                    observeStatus(task, status)
                }
                val rows = channel.invoke("events", task.value, JSONObject().put("after", after)) as JSONArray
                val records = unresolved((feed + rows.objects()).filter { row ->
                    row.getString("task") == task.value && Instant.parse(row.getString("expires")) > Instant.now() &&
                        retain(row)
                }).takeLast(500)
                synchronized(this) {
                    if (!live(task) || session != active || epoch != observationEpoch) return@execute
                    val result = observeStatus(task, status).project(records)
                    after = rows.objects().maxOfOrNull { it.getLong("sequence") }?.coerceAtLeast(after) ?: after
                    workerRequests = status.optJSONArray("pending_workers")?.objects().orEmpty().map {
                        val inputs = it.getJSONArray("inputs")
                        WorkerRequest(it.getString("role"), List(inputs.length()) { index -> inputs.getString(index) },
                            it.getString("output"), ParticipantRef(it.getString("reports_to")))
                    }
                    feed = records
                    // The volatile state publishes only this preview and its matching operation card.
                    // Old snapshots, including historical feed rows, cannot resolve the retired handle.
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
            { unavailable(task, session, generation) })
            .also { binding ->
                binding.installFiles = { port -> if (selected == task && active == session) filePort = port }
                binding.fileCurrent = ::targetLive
                if (linked == session) refresh()
            }
    }

    private fun lifecycle(task: DriveTaskRef, operation: String, session: UUID, generation: Int, state: String): Int {
        val result = channel.invoke(operation, task.value, JSONObject().put("generation", generation)
            .put("browser_session_ref", session.toString())) as JSONObject
        require(result.getString("state") == state)
        return result.getInt("generation").also { require(it == Math.addExact(generation, 1)) }
    }

    /** The kit cannot vouch for even one currently selected HTTPS document. Revoke all old bindings. */
    @Synchronized private fun unavailable(task: DriveTaskRef, session: UUID, generation: Int) {
        if (closed || selected != task || active != session) return
        val prior = tabs
        if (prior.isEmpty()) return
        observationEpoch++
        classified = null
        tabs = emptyList()
        val withdrawn = withdrawCarriers(prior.map { it.ref }.toSet())
        state = state?.let { old ->
            val snapshot = old.snapshot.copy(liveTabs = emptyList(), events = old.snapshot.events.filterNot {
                it.transient || it.scope.sequence in withdrawn || securityAction(it) || it is DriveTaskEvent.Decision
            })
            old.copy(snapshot = snapshot, cards = emptyList(), securityParticipant = null)
        }
        main.execute { changed(snapshot()) }
        worker.execute {
            for (tab in prior) {
                if (!live(task) || active != session) return@execute
                runCatching {
                    channel.invoke("tab", task.value, JSONObject().put("generation", generation)
                        .put("tab_ref", tab.ref).put("snapshot", JSONObject.NULL))
                }
            }
            refresh()
        }
    }

    @Synchronized private fun observe(task: DriveTaskRef, session: UUID, generation: Int, binding: DriveTabBinding, url: String,
                        liveTabs: List<DriveTabBinding>) {
        if (!live(task) || active != session) return
        val site = SessionPage.selected(url)?.let(SessionPage::origin)?.value ?: return unavailable(task, session, generation)
        if (site.length > 128 || binding !in liveTabs || liveTabs.any { it.tabVersion !in 1..999_999_999L } ||
            liveTabs.distinctBy { it.tabRef }.size != liveTabs.size) return unavailable(task, session, generation)
        val verified = DriveLiveTab(binding.tabRef, TabProfileKind.entries.single { it.wire == binding.profile.wireName },
            binding.tabVersion.toInt(), site, "page")
        val previous = tabs
        // The Kit advances both versions on selection. It vouches for every live
        // identity, but only supplies the selected origin. Keep that tab last.
        val background = liveTabs.filterNot { it == binding }.map { tab ->
            DriveLiveTab(tab.tabRef, TabProfileKind.entries.single { it.wire == tab.profile.wireName },
                tab.tabVersion.toInt(), site = "")
        }
        tabs = background + verified
        if (previous != tabs) {
            observationEpoch++
            classified = null
            val staleDocuments = previous.filterNot { before ->
                tabs.any { it.ref == before.ref && it.profile == before.profile &&
                    it.version == before.version && it.site == before.site }
            }.map { it.ref }.toSet()
            val withdrawn = withdrawCarriers(staleDocuments)
            // Invalidate the published cards synchronously, before a poll can complete on the worker.
            state = state?.let { old ->
                val snapshot = old.snapshot.copy(liveTabs = currentTabs(), events = old.snapshot.events.filter { event ->
                    event.scope.sequence !in withdrawn && !securityAction(event) && event !is DriveTaskEvent.Decision &&
                        (!event.transient || tabs.any { it.ref == event.scope.tabRef && it.profile == event.scope.profile })
                })
                old.copy(snapshot = snapshot, cards = emptyList(), securityParticipant = null)
            }
            main.execute { changed(snapshot()) }
        }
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
                    .put("field", verified.field).put("recipient", site))
            }.onFailure { tabs = emptyList(); state = null }
            refresh()
        }
    }

    @Synchronized private fun endSession() {
        observationEpoch++
        after = 0L
        val session = active
        val task = selected
        val generation = activeGeneration
        active = null
        linked = null
        activeGeneration = null
        caseProgress = null
        decisionSequences.clear()
        filePort = null
        classified = null
        tabs = emptyList()
        state = null
        workerRequests = emptyList()
        feed = emptyList()
        if (session != null && task != null && generation != null) worker.execute {
            runCatching { lifecycle(task, "session_end", session, generation, "paused") }
            refresh()
        }
    }

    /** Works without the channel. Core ends the session together with its task. */
    fun stop(task: DriveTaskRef) {
        if (closed || task != selected) return
        selected = null
        endSession()
        files = emptyList()
        title = ""
        stopTask(task)
        changed(null)
    }

    override fun close() {
        closed = true
        endSession()
        selected = null
        files = emptyList()
        title = ""
    }
}
