package io.github.mymayankyadav.lemma.browser.features

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.github.mymayankyadav.lemma.browser.BrowserActivity
import io.github.mymayankyadav.lemma.browser.drive.*
import io.github.mymayankyadav.lemma.browser.drive.wake.NativeSchedule
import io.github.mymayankyadav.lemma.browser.drive.wake.ScheduleView
import io.github.mymayankyadav.lemma.browser.drive.workflow.RunBlock
import io.github.mymayankyadav.lemma.browser.drive.workflow.SearchRun
import io.github.mymayankyadav.lemma.browser.drive.workflow.SearchRunCheck
import io.github.mymayankyadav.lemma.browser.drive.workflow.StopAttempt
import io.github.mymayankyadav.lemma.browser.drive.workflow.WorkflowChoice
import io.github.mymayankyadav.lemma.browser.drive.workflow.WorkflowDeviceSession
import io.github.mymayankyadav.lemma.browser.drive.workflow.WorkflowDiscovery
import io.github.mymayankyadav.lemma.browser.drive.workflow.WorkflowSeat
import io.github.mymayankyadav.lemma.browser.journey.ActiveJourney
import io.github.mymayankyadav.lemma.browser.journey.InstalledJourneySources
import io.github.mymayankyadav.lemma.browser.journey.WorkflowGates
import io.github.mymayankyadav.lemma.browser.securefill.DriveOwnerApproval
import io.github.mymayankyadav.lemma.browser.securefill.PersonalReadCompletion
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.Setup
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionPane
import io.github.mymayankyadav.lemma.browser.session.GeckoKitSeat
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.lemma.browser.agent.tabs.DriveObservationBinding
import org.lemma.browser.agent.tabs.DriveTabBinding
import org.lemma.browser.agent.tabs.DriveTabProfile
import org.lemma.browser.shell.companion.CompanionBrowser
import org.lemma.browser.shell.companion.drive.*

/** One authenticated activity. No task, authority, private event or URI is saved across processes. */
internal class DriveTaskController private constructor(
    private val activity: BrowserActivity,
    private val pane: BrowserSessionPane,
    private val page: FrameLayout,
    private val seat: () -> GeckoKitSeat?,
    private val remount: () -> Unit,
    private val channel: DriveDeviceChannel,
) : AutoCloseable {
    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "lemma-drive-task") }
    private val main = Executor { handler.post(it) }
    @Volatile private var closed = false
    @Volatile private var present = false
    private var reported = false
    private val verifiedRead = PersonalReadCompletion(::available)
    private var reporting = false
    private var lastPoll = 0L
    private var chosen: Pair<Setup, DriveTaskRef>? = null
    private var notified: Set<Pair<DecisionRef, Int>> = emptySet()
    private val approval = DriveOwnerApproval(activity, channel.gateway, { channel.connection }, worker, main, ::summary)
    private val staging = DriveStaging(activity.contentResolver, channel) { channel.enabled() && host.live(it) }
    private lateinit var host: AndroidDriveTaskHost
    private val decisions = DriveDecisions(worker, main, { present && !closed && channel.enabled() },
        { domain, ref -> host.presented(domain, ref) }, { host.recheck(it) }, approval::sign,
        { exact, current ->
            val reply = channel.post(exact) { current() && channel.enabled() && onOwnerThread { true } }
            val value = reply.optJSONObject("value")
            when (JSONObject(exact.getString("statement_json")).getString("action")) {
                "approve" -> value?.opt("outcome") == "approved"
                "deny" -> value?.opt("outcome") == "denied"
                "release" -> value?.optJSONObject("case")?.opt("state") == "released"
                "confirm" -> value?.opt("accepted") == true || value?.opt("state") == "confirmed"
                "revoke", "decline", "replace", "handle_myself" ->
                    value?.opt("accepted") == true || value?.opt("state") == "ended"
                else -> value?.opt("accepted") == true
            }
        }, { host.refresh() }, recheckRevoke = { host.recheckRevoke(it) })
    private var panel: LinearLayout? = null
    private var session: NativeWorkflowSession? = null
    private var schedule: NativeSchedule? = null
    private var refreshControls: AutoCloseable? = null
    private var searchSeat: WorkflowSeat? = null
    private var pendingSearch: SearchRunCheck? = null
    private var reviewSearch: SearchRunCheck? = null
    private var returnSearch: SearchRunCheck? = null
    private var pausedSearch = false
    private var runKit: SelectedRunKit? = null
    private var leaseDeadline = 0L
    private val taskCompanion by lazy {
        createCompanion().also { binding ->
            runKit = SelectedRunKit.bind(binding, object : SelectedRunKit.Editor {
                override fun current() = selectedRun()
                override fun stop() { session?.let(::stopRun) }
                override fun pause(paused: Boolean) { session?.pause(paused) }
                override fun open() { returnToSearch() }
            })
        }
    }
    // Keep local cancellation reachable if the channel or projection disappears before Stop.
    private val localStop = Button(activity).apply {
        text = "Stop paused run"
        isAllCaps = false
        filterTouchesWhenObscured = true
        isSaveEnabled = false
        visibility = View.GONE
        setOnClickListener { if (canStopLocally()) session?.let(::stopRun) }
    }
    private var visibilityKey: List<DriveLiveTab> = emptyList()
    private var thread: NativeDriveThread? = null
    private var displayed: DriveTaskRef? = null
    private val presses = DecisionPresses()
    private val header = button("") { if (host.needsMain()) settings() else openThread() }.apply {
        isSaveEnabled = false
        visibility = View.GONE
    }

    init {
        host = AndroidDriveTaskHost(channel, worker, main, staging::upload, AfterSheet(decisions, ::afterSheet),
            ::openCard, ::changed)
        host.eligible = channel::enabled
        host.showThread = ::openThread
        // Independent of the channel, which the same tap may already have ended.
        host.stopTask = { task -> WorkflowAlarms.stopTask(channel.owner, task.value, ::stopAttempted) }
        host.revoked = { outcome ->
            Toast.makeText(activity, if (outcome == DecisionOutcome.ACCEPTED) "Access ended." else "Access not ended. Try again.",
                Toast.LENGTH_LONG).show()
        }
        host.nativeCurrent = { session, tab ->
            onOwnerThread {
                seat()?.currentTaskTab(session, tab.ref, tab.profile.wire, tab.version, tab.site) == true
            }
        }
        host.workflowSaveAllowed = { id, tab, ref, revision, digest, document ->
            onOwnerThread {
                val active = session
                present && activity.hasWindowFocus() && active != null &&
                    active.classifying(ref, revision, digest, document) && seat()?.permitsWorkspaceReview(id, tab) == true
            }
        }
        (page.parent as LinearLayout).addView(header, 1)
        (page.parent as LinearLayout).addView(localStop, 2)
        SearchRunHandoff.attach(this)
        pane.taskHost(::choice) { approval.promptShowing && !closed }
    }

    private fun onOwnerThread(test: () -> Boolean): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) return !closed && pane.visibleAndUnlocked() && test()
        val check = FutureTask { !closed && pane.visibleAndUnlocked() && test() }
        if (!handler.post(check)) return false
        return runCatching { check.get(1, TimeUnit.SECONDS) }.getOrDefault(false)
    }

    fun resume() {
        if (closed) return
        handler.removeCallbacks(poll)
        handler.post(poll)
        if (reporting) return
        reporting = true
        worker.execute {
            val enabled = runCatching { channel.start() }.getOrDefault(false)
            main.execute {
                reporting = false
                if (!closed && enabled != reported) {
                    reported = enabled
                    if (!enabled) {
                        dismiss()
                        approval.cancel()
                        if (seat()?.driveTask != null) pane.stopSession()
                    }
                    remount()
                }
            }
        }
    }

    fun pause() {
        if (returnSearch != null && session != null) pausedSearch = true
        localStop.visibility = View.GONE
        verifiedRead.cancel()
        handler.removeCallbacks(poll)
        present = false
        approval.cancel()
    }

    private val poll = object : Runnable {
        override fun run() {
            if (closed) return
            observePresence()
            if (reported && !reporting && !channel.enabled()) {
                reported = false
                verifiedRead.cancel()
                approval.cancel()
                changed(null)
                if (seat()?.driveTask != null) pane.stopSession()
                remount()
            }
            if (reported && present && !reporting && channel.enabled() && activity.hasWindowFocus()) {
                val view = snapshot()
                searchSeat = view?.let(::selected)
                val active = seat()
                val ref = view?.sessionRef
                if (active == null || ref == null || active.driveTask?.session?.toString() != ref) {
                    runKit?.close()
                } else {
                    companion()
                    runKit?.attach(active.view, view.task, ref)
                }
                if (pane.visibleAndUnlocked()) {
                    if (pausedSearch) {
                        pausedSearch = false
                        workflowStatus(RunBlock.LOCK.message)
                    }
                    deliverSearchRun()
                } else localStop.visibility = View.GONE
                verifiedRead.onFocus()
                seat()?.observeTaskTab()
                if (SystemClock.elapsedRealtime() - lastPoll >= 3_000L) {
                    lastPoll = SystemClock.elapsedRealtime()
                    host.refresh()
                }
            }
            localStop.visibility = if (canStopLocally()) View.VISIBLE else View.GONE
            handler.postDelayed(this, 250L)
        }
    }

    private fun observePresence() {
        present = pane.foregroundForPicker() && (activity.hasWindowFocus() || approval.promptShowing)
    }

    /** The poll alone would notice the returned focus up to 250 ms late. */
    private fun afterSheet(action: () -> Unit) {
        val deadline = SystemClock.elapsedRealtime() + 2_000L
        DriveOwnerApproval.awaitFocus({ !closed && SystemClock.elapsedRealtime() < deadline }, activity::hasWindowFocus,
            { handler.postDelayed(it, 20L) }) {
                observePresence()
                action()
            }
    }

    private fun stopAttempted(result: StopAttempt) {
        if (activity.isDestroyed) return
        val message = when (result) {
            StopAttempt.CONFIRMED -> return
            StopAttempt.WAITING -> "Stopped on this phone. Lemma keeps sending the Stop until it is confirmed."
            StopAttempt.LOST -> "Stopped only on this phone. The Stop could not be sent or saved."
        }
        Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
    }

    private fun enabled() = reported && !closed && channel.enabled()
    fun tabProfilesAvailable() = !closed && !reporting && channel.tabProfilesAvailable()
    private fun available() = enabled() && pane.visibleAndUnlocked()
    private fun snapshot(): DriveTaskSnapshot? {
        val view = if (enabled()) host.snapshot() else null
        if (view == null || view.sessionRef == null || Looper.myLooper() != Looper.getMainLooper()) return view
        val name = activity.taskAssistant(view.task.value, view.sessionRef, view.generation)
        return if (view.assistant == name) view else view.copy(assistant = name)
    }

    internal fun refreshAssistant() {
        if (closed || thread == null) return
        snapshot()?.takeIf { it.task == displayed }?.let { thread?.render(it) }
    }

    /** The Menu's Drive tasks row opens what the star's + menu opens. False while Drive cannot start here. */
    fun openTasks(star: Any?): Boolean = available() && star is CompanionBrowser && star.openDriveTasks()

    internal val controls = io.github.mymayankyadav.lemma.browser.journey.InstalledWorkflowKit()
    fun companion(): DriveTaskCompanionHost? = if (!enabled()) null
        else if (WorkflowGates.sharedCompanion(InstalledJourneySources.LEGACY_KIT)) companionBinding else taskCompanion

    // Companion, the native thread and the active seat must observe the same link.
    private val companionBinding by lazy(LazyThreadSafetyMode.NONE) { createCompanion().also(controls::prepare) }

    /** The Kit binds one link per Companion. The journey adapter's controls own it and mount the bar with the run;
     *  otherwise the search handoff needs its own bar on this seat. */
    private fun runBar(seat: WorkflowSeat) = if (WorkflowGates.sharedCompanion(InstalledJourneySources.LEGACY_KIT))
        companion() != null && ActiveJourney.workflows(seat.owner) != null
        else runKit?.mounted(seat.task, seat.session) == true

    private fun createCompanion() = DriveTaskCompanionHost(host, ::snapshot, { task ->
        val stopSeat = seat()?.driveTask?.task == task.value
        host.stop(task)
        if (stopSeat) pane.stopSession()
    }, { done ->
        activity.pickTaskFile { uri ->
            if (uri == null || !enabled()) done(null)
            else worker.execute {
                val file = runCatching { staging.describe(uri) }.getOrNull()
                main.execute { done(file?.takeIf { enabled() }) }
            }
        }
    }, ::settings, enabled = true)

    private fun choice(): BrowserSessionPane.TaskChoice? {
        val current = snapshot()?.takeIf { it.sessionRef == null } ?: return null
        return object : BrowserSessionPane.TaskChoice {
            override fun title() = current.title
            override fun select(selection: Setup): Boolean {
                if (!available() || current.task != snapshot()?.task) return false
                chosen = selection to current.task
                return true
            }
        }
    }

    fun binding(selection: Setup, session: UUID): DriveTaskBinding? {
        val option = chosen ?: return null
        chosen = null
        if (option.first !== selection) return null
        check(available() && snapshot()?.task == option.second)
        return checkNotNull(host.session(session)).also { binding ->
            binding.signedPrompt = {
                !closed && pane.foregroundForPicker() && seat()?.driveTask === binding &&
                    approval.authenticating(binding.task, binding.generation)
            }
        }
    }

    fun verifyPersonalRead(task: DriveTaskBinding, site: String, grant: () -> Unit) {
        if (!available() || !task.current()) return
        verifiedRead.cancel()
        val deadline = SystemClock.elapsedRealtime() + 60_000
        fun current() = !closed && channel.enabled() && task.current() && SystemClock.elapsedRealtime() < deadline
        approval.verifyPersonalRead(site, ::current) {
            // A credential dialog can finish before focus returns. Leave the Kit's one-shot
            // tab, version and origin checks in charge of final grant delivery.
            verifiedRead.verified(::current, grant)
        }
    }

    private fun summary(card: OwnerOperationCard): String? {
        val current = snapshot()?.takeIf { it.task.value == card.task } ?: return null
        val scope = card.scope?.let(::JSONObject)
        if (card.domain == "drive-participant-v1") {
            val participant = current.participants.singleOrNull { it.ref.value == card.ref } ?: return null
            if (scope == null) return participant.role.label + " · " + participant.name
            if (scope.getString("resource") == "site")
                return participant.name + " · Read " + scope.getString("site")
            val file = current.files.singleOrNull {
                it.ref == scope.getString("resource_ref") && it.version == scope.getInt("file_version")
            } ?: return null
            return participant.name + " · " + file.access.label + " · " + file.name + " v" + file.version
        }
        val decision = current.events.filterIsInstance<DriveTaskEvent.Decision>().singleOrNull {
            it.request.ref.value == card.ref && it.request.digest == card.digest
        }?.request
        if (decision != null) return listOfNotNull(card.candidate?.summary, decision.site, decision.field,
            decision.file?.let { it + " v" + decision.fileVersion }).joinToString(" · ")
        return if (card.domain == APPOINTMENT) "Security appointment · " + current.title
            else "Security case · " + current.title
    }

    private fun changed(state: DriveTaskSnapshot?) {
        if (closed) return
        val current = snapshot()
        if (current == null || schedule?.seat?.task?.let { it != current.task.value } == true) clearSchedule()
        header.visibility = if (current == null) View.GONE else View.VISIBLE
        header.text = if (current == null) "" else current.title + if (host.needsMain()) " · Add Main" else " · Open task"
        if (current == null || state == null || current.task != displayed) dismiss() else {
            thread?.render(current)
            if (panel != null && thread == null && visibilityKey != current.liveTabs) dismiss()
        }
        val requests = current?.events?.filterIsInstance<DriveTaskEvent.Decision>().orEmpty().map { it.request }
        presses.retain(requests)
        val privateRequests = requests.filter { it.transient && it.state == DecisionState.WAITING }
            .map { it.ref to it.revision }.toSet()
        if (privateRequests.any { it !in notified } && available()) CompanionRelay.notifyPrivate(activity)
        notified = privateRequests
    }

    fun deliverInbox() {
        if (!pane.visibleAndUnlocked()) return
        val link = DriveInboxActivity.take() ?: return
        val request = link.resolve(snapshot(), Instant.now())
        if (request == null) unavailable() else openCard(request.ref, request)
    }

    private fun unavailable() {
        Toast.makeText(activity, "This request is no longer open.", Toast.LENGTH_SHORT).show()
    }

    private fun openCard(ref: DecisionRef) = openCard(ref, null)

    private fun openCard(ref: DecisionRef, linked: DecisionRequest?) {
        val view = snapshot() ?: return unavailable()
        val request = view.events.filterIsInstance<DriveTaskEvent.Decision>().singleOrNull {
            it.request.ref == ref && (linked == null || linked == it.request) &&
                host.presented("drive-decision-v1", ref.value)?.digest == it.request.digest
        }?.request ?: return unavailable()
        val area = surface(view) ?: return
        area.addView(ScrollView(activity).apply {
            addView(DecisionCard.view(activity, request, host, ::snapshot, presses = presses))
        })
    }

    private fun openThread() {
        val view = snapshot() ?: return
        val binding = companion() ?: return
        val hasTaskBack = org.lemma.browser.shell.omnibox.BrowserChromePreferences(activity).lineLook
        val area = surface(view, hasTaskBack) ?: return
        area.addView(button("Access and invitations", ::settings))
        if (WorkflowAlarms.inbox(view.task.value).isNotEmpty()) {
            area.addView(button("Workflow Inbox", ::workflowInbox))
        }
        workflowControls(view, area)
        val group = NativeDriveThread(activity, binding, ::available) {
            if (panel === area && displayed == view.task && available()) dismiss()
        }
        thread = group
        area.addView(group, LinearLayout.LayoutParams(-1, 0, 1f))
        group.render(view)
    }

    private fun workflowInbox() {
        val view = snapshot() ?: return unavailable()
        val area = surface(view) ?: return
        val rows = WorkflowAlarms.inbox(view.task.value)
        val list = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val format = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
        if (rows.isEmpty()) list.addView(TextView(activity).apply { text = "Nothing is waiting." })
        rows.forEach { row ->
            val detail = buildString {
                append(row.reason.label)
                row.earliest?.let { append("\nEarliest possible wake · ").append(format.format(java.util.Date(it))) }
                append("\nWindow ends · ").append(format.format(java.util.Date(row.cutoff)))
                append("\nOpen in Lemma")
            }
            list.addView(button(detail) {
                if (snapshot()?.task == view.task) WorkflowAlarms.open(row)
            })
        }
        area.addView(ScrollView(activity).apply { addView(list) })
    }

    private fun selected(view: DriveTaskSnapshot): WorkflowSeat? {
        if (!available() || !activity.hasWindowFocus()) return null
        val active = seat() ?: return null
        val task = active.driveTask ?: return null
        if (active.ownerOpening || !task.current() || task.task != view.task.value ||
            view.sessionRef != task.session.toString() || view.generation != task.generation.toLong()) return null
        val tab = view.liveTabs.singleOrNull { it.ref == active.activeTab() } ?: return null
        if (tab.profile.wire != "personal" ||
            !active.currentTaskTab(task.session, tab.ref, tab.profile.wire, tab.version, tab.site)) return null
        val phone = channel.connection.phone()
        return runCatching {
            WorkflowSeat(phone.owner().toString(), phone.device().toString(), task.task, task.session.toString(),
                task.generation.toLong(), tab.ref, tab.profile.wire, tab.version.toLong())
        }.getOrNull()
    }

    internal fun searchAvailable(): Boolean {
        val anchor = searchSeat ?: return false
        return runBar(anchor) && enabled() &&
            channel.tabProfilesAvailable() && WorkflowAlarms.searchAvailable(anchor.owner) &&
            channel.connection.phone().owner().toString() == anchor.owner
    }

    internal fun offerSearchRun(owner: String, link: SearchRun, show: () -> Boolean): Boolean {
        val anchor = searchSeat ?: return false
        if (!searchAvailable()) return false
        if (owner != anchor.owner || link.task != anchor.task) {
            Toast.makeText(activity.applicationContext,
                if (owner != anchor.owner) RunBlock.OWNER.message else RunBlock.STALE.message, Toast.LENGTH_LONG).show()
            return false
        }
        // Repeat navigation can only redisplay an outstanding review, never attach another writer.
        val active = pendingSearch ?: reviewSearch
        if (active != null && active.link == link && active.seat == anchor &&
            active.refusal(owner, anchor, true, SystemClock.elapsedRealtime()) == null) return show()
        if (active != null) return false
        if (session?.current() == true && session?.device?.run != link.run) return false
        pendingSearch = SearchRunCheck(link, anchor, SystemClock.elapsedRealtime())
        val opened = runCatching(show).getOrDefault(false)
        if (!opened) pendingSearch = null
        return opened
    }

    private fun refusal(check: SearchRunCheck): RunBlock? {
        if (!enabled() || !runBar(check.seat)) return RunBlock.PHONE
        val fresh = snapshot()?.let(::selected)
        return check.refusal(channel.connection.phone().owner().toString(), fresh,
            activity.hasWindowFocus() && pane.visibleAndUnlocked(), SystemClock.elapsedRealtime())
    }

    /** A42's authenticated list is read-only. Only the owner's subsequent tap may select an existing run. */
    private fun deliverSearchRun() {
        val check = pendingSearch ?: return
        pendingSearch = null
        refusal(check)?.let { workflowStatus(it.message); return }
        val view = snapshot() ?: return
        val area = surface(view) ?: return
        reviewSearch = check
        val line = TextView(activity).apply {
            text = RunBlock.CHECK.message
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            isSaveEnabled = false
        }
        area.addView(line)
        val legacy = InstalledJourneySources.LEGACY_KIT
        val admission = ActiveJourney.workflows(check.seat.owner)
        fun valid(participant: String?) = onOwnerThread {
            if (!WorkflowGates.admissionCurrent(legacy, ActiveJourney.workflows(check.seat.owner) === admission))
                return@onOwnerThread false
            val fresh = snapshot() ?: return@onOwnerThread false
            selected(fresh) == check.seat && fresh.participants.singleOrNull {
                (participant == null || it.ref.value == participant) && it.role == ParticipantRole.MAIN &&
                    it.live(Instant.now())
            } != null
        }
        val discovery = WorkflowDiscovery(check.seat, workflowPort(check.seat), ::valid)
        worker.execute {
            val offered = runCatching { check.match(discovery.list()) }.getOrNull()
            main.execute response@{
                if (panel !== area || reviewSearch !== check) return@response
                val issue = refusal(check)
                if (issue != null || offered == null || !valid(null)) {
                    line.text = (issue ?: RunBlock.STALE).message
                    return@response
                }
                returnSearch = check
                val bound = session?.takeIf { it.current() }
                if (bound != null) {
                    if (bound.device.run == offered.run) openThread() else line.text = RunBlock.STALE.message
                    return@response
                }
                line.text = offered.plan + " · " + offered.state.replace('_', ' ')
                val webReview = !offered.canResume && offered.state in setOf("paused", "needs_owner")
                val label = when {
                    offered.canResume -> "Resume"
                    webReview -> "Review in Workflows"
                    offered.state == "needs_reconciliation" -> "Check receipt"
                    else -> "Open run"
                }
                area.addView(button(label) {
                    if (panel !== area || reviewSearch !== check) return@button
                    if (webReview) { returnToSearch(); return@button }
                    refusal(check)?.let { line.text = it.message; return@button }
                    reviewSearch = null
                    line.text = RunBlock.CHECK.message
                    worker.execute {
                        val fresh = runCatching { check.fresh(offered, discovery.list()) }.getOrNull()
                        main.execute tap@{
                            if (panel !== area || returnSearch !== check) return@tap
                            val block = refusal(check)
                            if (block != null || fresh == null || !valid(null)) {
                                line.text = (block ?: RunBlock.STALE).message
                            } else selectRun(area, check.seat, discovery, fresh)
                        }
                    }
                })
            }
        }
    }

    fun returnToSearch(): Boolean {
        val target = returnSearch ?: return false
        if (!pane.visibleAndUnlocked() || !activity.hasWindowFocus()) return false
        if (!WorkflowAlarms.returnToRun(target.seat.owner, target.link)) {
            workflowStatus(RunBlock.STALE.message)
            return false
        }
        returnSearch = null
        pendingSearch = null
        dismiss()
        return true
    }

    private fun selectedRun(): SelectedRunKit.State? {
        val search = returnSearch ?: return null
        val runtime = session ?: return null
        val device = runtime.device
        val binding = device.binding
        if (search.link.run != device.run || !searchAvailable() || !activity.hasWindowFocus() ||
            !pane.visibleAndUnlocked() || SystemClock.elapsedRealtime() >= leaseDeadline ||
            snapshot()?.let(::selected) != search.seat || !runtime.observationsAvailable()) return null
        val state = device.projection() ?: return null
        val tab = DriveTabBinding(binding.tab, binding.tabVersion, DriveTabProfile.PERSONAL)
        val observation = DriveObservationBinding(binding.task, state.node, state.resource, binding.generation,
            tab, leaseDeadline)
        val phase = when {
            state.ownerPaused || state.state == "paused" -> "PAUSED"
            state.state == "running" -> "RUNNING"
            state.state in setOf("waiting", "pending", "needs_owner", "needs_reconciliation") -> "WAITING"
            else -> return null
        }
        return SelectedRunKit.State(search.link.run, device.run, device.participant, binding.session,
            observation, device.program.id + " · " + state.node, phase, state.version, state.epoch, state.ownerPaused)
    }

    private fun canStopLocally(): Boolean {
        val search = returnSearch ?: return false
        val bound = session ?: return false
        return search.link.run == bound.device.run && activity.hasWindowFocus() && pane.visibleAndUnlocked() &&
            WorkflowAlarms.searchAvailable(bound.device.binding.owner) && selectedRun() == null
    }

    private fun workflowPort(seat: WorkflowSeat) =
        channel.workflowPort(seat) { run -> WorkflowAlarms.stopping(seat.owner, run) }

    private fun stopRun(bound: NativeWorkflowSession) {
        if (session !== bound) return
        session = null
        localStop.visibility = View.GONE
        activity.releaseWorkflow(bound.device.run, true)
        workflowStatus("Stopped locally. Check the run for remote confirmation.")
        dismiss()
    }

    private fun workflowStatus(message: String) {
        if (available()) Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
    }

    private fun workflowControls(view: DriveTaskSnapshot, area: LinearLayout) {
        val bound = session?.takeIf { it.current() }
        if (bound != null) {
            schedule?.takeIf { it.optedIn() }?.let { showAlerts(it, area) }
            val controls = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            area.addView(controls)
            fun render() {
                if (panel !== area || session !== bound) return
                controls.removeAllViews()
                val state = bound.device.projection() ?: return
                controls.addView(TextView(activity).apply {
                    text = "Run " + bound.device.run.take(8) + " · " + state.node + " · " + state.state.replace('_', ' ')
                })
                controls.addView(button(if (state.ownerPaused) "Resume run" else "Pause run") {
                    if (bound.device.projection() === state) bound.pause(!state.ownerPaused)
                })
                controls.addView(button("Stop run") { stopRun(bound) })
            }
            refreshControls = bound.invalidated(::render)
            render()
            return
        }
        val target = selected(view) ?: return
        val legacy = InstalledJourneySources.LEGACY_KIT
        val admission = ActiveJourney.workflows(target.owner)
        if (!WorkflowGates.discovery(legacy, admission != null)) return
        fun valid(participant: String?) = onOwnerThread {
            if (!WorkflowGates.admissionCurrent(legacy, ActiveJourney.workflows(target.owner) === admission))
                return@onOwnerThread false
            val fresh = snapshot() ?: return@onOwnerThread false
            selected(fresh) == target && (participant == null || fresh.participants.singleOrNull {
                it.ref.value == participant && it.role == ParticipantRole.MAIN && it.live(Instant.now())
            } != null)
        }
        val port = workflowPort(target)
        val discovery = WorkflowDiscovery(target, port, ::valid)
        // The legacy adapter never creates a schedule source, as before the journey controls.
        val source = if (!WorkflowGates.schedules(legacy)) null
            else schedule?.takeIf { it.seat == target && it.enabled() } ?: run {
                clearSchedule()
                NativeSchedule(target, port, ::valid, SystemClock::elapsedRealtime).also { schedule = it }
            }
        val scheduleRow = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        if (source != null) area.addView(scheduleRow)
        worker.execute {
            val status = source?.discover()
            if (source != null) main.execute {
                if (schedule === source && valid(null)) {
                    // Install the entire signed batch before reconciling any missed or overlapping slots.
                    WorkflowAlarms.schedules(source, status?.tickets.orEmpty())
                    if (panel === area) showSchedule(source, scheduleRow, status)
                }
            }
            val runs = runCatching { discovery.list() }.getOrDefault(emptyList())
            main.execute render@{
                if (runs.isEmpty() || panel !== area || !valid(null)) return@render
                val show = button("Workflow runs (" + runs.size + ")") {
                    val fresh = snapshot() ?: return@button unavailable()
                    if (!valid(null)) return@button unavailable()
                    val actions = surface(fresh) ?: return@button
                    val items = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                    actions.addView(ScrollView(activity).apply { addView(items) })
                    for (run in runs) {
                        val title = run.plan + " r" + run.revision + " · " + run.run.take(8) + " · " + run.state.replace('_', ' ')
                        val action = when {
                            run.canResume -> "Resume"
                            run.state == "paused" -> "Review in Workflows"
                            run.state == "needs_reconciliation" -> "Check receipt"
                            else -> "Run here"
                        }
                        items.addView(button(action + " · " + title) {
                            if (run.state == "paused" && !run.canResume) {
                                workflowStatus("Open Workflows to review the original checkpoint.")
                            } else selectRun(actions, target, discovery, run)
                        })
                    }
                }
                area.addView(show, 2)
            }
        }
    }

    private fun selectRun(area: LinearLayout, target: WorkflowSeat, discovery: WorkflowDiscovery, run: WorkflowChoice) {
        if (panel !== area || session?.current() == true) return
        val busy = TextView(activity).apply { text = "Checking current run and permissions…" }
        area.removeViews(1, area.childCount - 1)
        area.addView(busy)
        worker.execute {
            if (!onOwnerThread { panel === area }) return@execute
            if (run.canResume) {
                val resumed = runCatching { discovery.resume(run) }.getOrDefault(false)
                main.execute {
                    if (panel === area) {
                        workflowStatus(if (resumed) "Resumed. Select the run again to attach." else "Resume unavailable.")
                        openThread()
                    }
                }
            } else {
                val device = runCatching {
                    discovery.select(run) { androidWorkflowJournal(activity, target.owner, target.device, run.run).read() }
                }.getOrNull()
                main.execute {
                    if (panel !== area || device == null || !device.current()) {
                        device?.retire()
                        if (panel === area) busy.text = "Unavailable. Check inputs, permissions and the selected tab."
                    } else mountRun(device)
                }
            }
        }
    }

    private fun clearSchedule() {
        schedule?.let { it.close(); WorkflowAlarms.withdraw(it) }
        schedule = null
    }

    private fun showSchedule(source: NativeSchedule, area: LinearLayout, status: ScheduleView?) {
        if (status == null) {
            area.addView(TextView(activity).apply { text = "Schedules unavailable. Reopen this task to recheck." })
            return
        }
        if (status.needsInput > 0 || status.unsupported > 0 || status.tickets.isNotEmpty()) {
            area.addView(TextView(activity).apply {
                text = buildList {
                    if (status.needsInput > 0) add("Needs input · " + status.needsInput)
                    if (status.unsupported > 0) add("Unsupported on this phone · " + status.unsupported)
                    if (status.tickets.isNotEmpty()) add("Scheduled windows · " + status.tickets.size)
                    add("Reopen the task for missed windows and Inbox updates.")
                }.joinToString("\n")
            })
        }
        if (status.notifications || source.optedIn()) showAlerts(source, area)
    }

    private fun showAlerts(source: NativeSchedule, area: LinearLayout) {
        area.addView(CheckBox(activity).apply {
            isSaveEnabled = false
            filterTouchesWhenObscured = true
            text = "Allow workflow alerts for this Drive session when Android permits. Quiet hours still apply."
            isChecked = source.optedIn()
            setOnClickListener {
                if (!isChecked || schedule === source && source.enabled()) source.optIn(isChecked)
                isChecked = source.optedIn()
                WorkflowAlarms.refresh()
            }
        })
    }

    private fun mountRun(device: WorkflowDeviceSession) {
        dismiss()
        lateinit var runtime: NativeWorkflowSession
        runtime = NativeWorkflowSession(device, worker, main, { delay, task -> handler.postDelayed(task, delay) },
            SystemClock::elapsedRealtime, ::workflowStatus, {
                if (session === runtime) {
                    session = null
                    activity.releaseWorkflow(device.run, false)
                }
            })
        val runner = activity.bindWorkflow(device.run, device.binding, device.program, device, runtime)
        if (runner == null) {
            runtime.cancel(device.run)
            workflowStatus("A live Drive window and a current tab are required.")
            return
        }
        session = runtime
        leaseDeadline = SystemClock.elapsedRealtime() + (device.binding.expiresAt - System.currentTimeMillis())
        runtime.attach(runner)
    }

    private fun settings() {
        val view = snapshot() ?: run {
            Toast.makeText(activity, "Add a file to choose upload-only or Main read access. Each grant requires your screen lock.",
                Toast.LENGTH_LONG).show()
            return
        }
        val area = surface(view) ?: return
        val actions = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        area.addView(ScrollView(activity).apply { addView(actions) })
        actions.addView(TextView(activity).apply {
            text = "Access applies only during this Drive. Each grant requires your screen lock."
        })
        view.participants.filter { it.role == ParticipantRole.MAIN && it.live(Instant.now()) }.forEach { participant ->
            view.liveTabs.lastOrNull()?.let { tab ->
                actions.addView(button("Allow " + participant.name + " to read " + tab.site) {
                    host.grantSite(participant.ref, tab, ::result)
                })
            }
            view.files.filter { it.expiresAt > Instant.now() }.forEach { file ->
                actions.addView(button(participant.name + " · " + file.access.label + " · " + file.name + " v" + file.version) {
                    host.grantFile(participant.ref, file, ::result)
                })
            }
        }
        fun invite(request: AndroidDriveTaskHost.WorkerRequest?) {
            host.requestInvitation(request) { invitation ->
                if (invitation == null || !available() || displayed != view.task) return@requestInvitation unavailable()
                actions.addView(WorkerCards.invitation(activity, invitation, Instant::now) {
                    available() && displayed == view.task && (request != null || host.needsMain())
                })
            }
        }
        if (host.needsMain()) actions.addView(button("Invite Main") { invite(null) })
        host.workers().forEach { worker ->
            actions.addView(button("Invite " + worker.role + " · " + worker.output) { invite(worker) })
        }
    }

    private fun result(outcome: DecisionOutcome) {
        Toast.makeText(activity, if (outcome == DecisionOutcome.ACCEPTED) "Access granted." else "Access not granted.",
            Toast.LENGTH_SHORT).show()
    }

    private fun button(label: String, action: () -> Unit) = Button(activity).apply {
        text = label
        isAllCaps = false
        filterTouchesWhenObscured = true
        setOnClickListener { if (available()) action() }
    }

    private fun surface(view: DriveTaskSnapshot, hasTaskBack: Boolean = false): LinearLayout? {
        if (!available()) return null
        dismiss()
        displayed = view.task
        visibilityKey = view.liveTabs
        val area = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            isSaveFromParentEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            val night = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES
            setBackgroundColor(if (night) 0xff262624.toInt() else 0xfffaf9f5.toInt())
            val inset = (12 * resources.displayMetrics.density).toInt()
            setPadding(inset, inset, inset, inset)
            if (!hasTaskBack) addView(button("Back to browser") { dismiss() })
        }
        page.addView(area, FrameLayout.LayoutParams(-1, -1))
        panel = area
        return area
    }

    fun dismiss(): Boolean {
        val area = panel ?: return false
        reviewSearch = null
        refreshControls?.close()
        refreshControls = null
        approval.cancel()
        thread?.clear()
        thread = null
        page.removeView(area)
        panel = null
        displayed = null
        visibilityKey = emptyList()
        return true
    }

    override fun close() {
        clearSchedule()
        SearchRunHandoff.detach(this)
        pendingSearch = null
        returnSearch = null
        runKit?.close()
        runKit = null
        session?.let { it.cancel(it.device.run) }
        session = null
        closed = true
        pause()
        dismiss()
        controls.close()
        decisions.close()
        host.close()
        worker.execute { channel.close() }
        worker.shutdown()
    }

    companion object {
        fun create(activity: BrowserActivity, pane: BrowserSessionPane, page: FrameLayout,
                   seat: () -> GeckoKitSeat?, remount: () -> Unit): DriveTaskController? {
            if (Build.VERSION.SDK_INT < 30) return null
            val gateway = AndroidLifeGateway.instance() ?: return null
            val core = CompanionCore.access ?: return null
            if (core.current() == null) return null
            return runCatching {
                DriveTaskController(activity, pane, page, seat, remount, DriveDeviceChannel(activity, gateway, core))
            }.getOrNull()
        }
    }
}
