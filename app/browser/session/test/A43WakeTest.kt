package io.github.mymayankyadav.lemma.browser.drive.wake

import io.github.mymayankyadav.lemma.browser.drive.workflow.*
import java.nio.file.Files
import java.time.Instant
import java.util.UUID
import javax.crypto.KeyGenerator
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Test

internal class A43WakeTest : WakePlatform, WakeAuthority {
    private val directory = Files.createTempDirectory("a43-wake")
    private val secret = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val ledger = WorkflowJournal(directory, "owner001", "device001", "workflow-alarm") { secret }
    private val start = WakeTicket("task_0001", "sample", 1, 3, 0, 0, Need.START, 100, 5000, 6000,
        "a".repeat(64), slot = "2026-12-19:09:00", latest = 4000)
    private val watch = start.copy(need = Need.WATCH, run = UUID.randomUUID().toString(), slot = null, latest = 5000)
    private val lookup = watch.copy(need = Need.PUBLIC_LOOKUP, grant = UUID.randomUUID().toString(), recipe = "sample")
    private var state = DeviceState(WakeClock(100, 100, 1), workflows = true, installed = true,
        online = true, awake = true, notifications = true, foreground = true)
    private var authorization = Authorization.CURRENT
    private var checking: () -> Unit = {}
    private var owner = true
    private var enabled = true
    private var available = false
    private var notificationAllowed = true
    private var alarm: Long? = null
    private val posted = mutableListOf<WakeNotice>()
    private val dismissed = mutableListOf<String>()
    private val started = mutableListOf<WakeTicket>()
    private var checked = 0
    private var watches = 0
    private var lookups = 0
    private fun fresh() = WakeScheduler(ledger, this) { if (enabled) this else null }
    private var queue = fresh()

    @After fun cleanup() { directory.toFile().deleteRecursively() }
    override fun currentOwner() = owner
    override fun device() = state
    override fun schedule(delay: Long?) { alarm = delay }
    override fun post(notice: WakeNotice): Boolean {
        if (notificationAllowed) posted += notice
        return notificationAllowed
    }
    override fun dismiss(key: String) { dismissed += key }
    override fun watch(ticket: WakeTicket): Boolean { watches++; return true }
    override fun approvedLookup(ticket: WakeTicket) = available
    override fun access(ticket: WakeTicket): Authorization { checked++; checking(); return authorization }
    override fun start(ticket: WakeTicket): Boolean { started += ticket; return true }
    override fun publicLookup(ticket: WakeTicket): Boolean { lookups++; return true }

    private fun enqueue(ticket: WakeTicket) { check(queue.enqueue(ticket)) }
    private fun pass() = queue.reconcile()
    private fun reason(reason: Reason) { check(queue.views().single().reason == reason) { queue.views() } }
    private fun clock(wall: Long, elapsed: Long = wall, boot: Long = 1) {
        state = state.copy(clock = WakeClock(wall, elapsed, boot))
    }

    @Test fun exactSlotCoalescesBeforeAndAfterRestart() {
        enqueue(start); enqueue(start)
        check(!queue.enqueue(start.copy(due = 110)))
        pass(); queue = fresh(); enqueue(start); pass()
        check(started == listOf(start) && alarm == null)
    }

    @Test fun futureStartsHaveOneNextWake() {
        enqueue(start.copy(due = 900)); enqueue(start.copy(due = 300, slot = "second"))
        pass(); check(started.isEmpty() && alarm == 200L)
        clock(300); pass(); check(started.single().slot == "second" && alarm == 600L)
    }

    @Test fun activePolicyKeepsMostRecentDueAndSkipsOthers() {
        authorization = Authorization.ACTIVE_RUN
        enqueue(start)
        val older = start.copy(policy = ActivePolicy.KEEP_ONE, slot = "older")
        val latest = older.copy(due = 175, slot = "latest")
        enqueue(older); enqueue(latest); clock(200); pass()
        check(started.isEmpty()); reason(Reason.WORKSPACE)
        authorization = Authorization.CURRENT; pass()
        check(started == listOf(latest))
    }

    @Test fun dozeCannotLoseOrExtendTheWindow() {
        state = state.copy(idle = true)
        enqueue(start); pass(); reason(Reason.DOZE); check(checked == 0 && alarm == 3900L)
        clock(4000); pass(); reason(Reason.MISSED); check(started.isEmpty())
    }

    @Test fun backgroundBatteryRestrictionDelaysUntilForeground() {
        state = state.copy(restricted = true, foreground = false)
        enqueue(start); pass(); reason(Reason.RESTRICTED); check(checked == 0)
        state = state.copy(foreground = true); pass(); check(started == listOf(start))
    }

    @Test fun offlineRetriesDoNotStartOrClaim() {
        state = state.copy(online = false)
        enqueue(start); pass(); reason(Reason.OFFLINE); check(checked == 0)
        state = state.copy(online = true); pass(); check(started.size == 1)
    }

    @Test fun reopenAfterForceStopRecordsAllExpiredRowsBeforeAnyNewAccess() {
        enqueue(watch); enqueue(start)
        val future = start.copy(slot = "fresh", deadline = 20_000, latest = 12_000, grantUntil = 22_000)
        enqueue(future); clock(7000, 100, 2); queue = fresh()
        checking = {
            val saved = ledger.read()!!.rows("items")
            check(saved.take(2).all { it.text("reason") == "EXPIRED" })
        }
        pass(); check(started == listOf(future) && watches == 0 && checked == 1)
    }

    @Test fun rollbackNeverExtendsGrantOrRunsEarly() {
        clock(40_000); val next = start.copy(due = 41_000, latest = 60_000, deadline = 65_000, grantUntil = 55_000)
        enqueue(next); clock(1000, 42_000); pass(); reason(Reason.CLOCK)
        clock(2000, 55_000); queue = fresh(); pass(); reason(Reason.WITHDRAWN); check(checked == 0)
    }

    @Test fun forwardJumpMissesSlotEvenWithoutAnAlarm() {
        enqueue(start); clock(4010, 102); pass(); reason(Reason.MISSED)
        clock(101, 103); pass(); reason(Reason.MISSED)
        check(checked == 0 && posted.size == 1)
    }

    @Test fun deadlineWinsWhenAReplyArrivesLate() {
        enqueue(watch); checking = { clock(5000) }
        pass(); reason(Reason.EXPIRED); check(watches == 0)
    }

    @Test fun disabledAndMissingCapabilitiesAreNotAuthorization() {
        enqueue(start)
        state = state.copy(workflows = false); pass(); reason(Reason.OFF)
        state = state.copy(workflows = true, installed = false); pass(); reason(Reason.UNAVAILABLE)
        enabled = false; state = state.copy(installed = true); pass(); reason(Reason.UNAVAILABLE)
        check(checked == 0 && started.isEmpty() && posted.isEmpty())
    }

    @Test fun revokedAtLastGateCannotReachDriver() {
        enqueue(watch); checking = { owner = false }
        pass(); check(watches == 0 && alarm == null && queue.views().isEmpty())
        check(!queue.enqueue(start)); queue.erase(); check(ledger.read() == null)
    }

    @Test fun lockDuringFreshAccessBlocksWatch() {
        enqueue(watch); checking = { state = state.copy(awake = false) }
        pass(); reason(Reason.LOCKED); check(watches == 0)
    }

    @Test fun visibleWatchRequiredAndRevalidated() {
        state = state.copy(foreground = false)
        enqueue(watch); pass(); reason(Reason.WATCH); check(watches == 0)
        state = state.copy(foreground = true)
        authorization = Authorization.PAUSED; pass(); reason(Reason.PAUSED)
        authorization = Authorization.RECONCILE; pass(); reason(Reason.RECONCILE)
        authorization = Authorization.CURRENT; pass(); check(watches == 1 && queue.views().isEmpty())
    }

    @Test fun hiddenLookupNeverBecomesBrowserWork() {
        state = state.copy(foreground = false)
        enqueue(lookup); pass(); reason(Reason.LOOKUP); check(lookups == 0 && watches == 0)
        available = true; pass(); check(lookups == 1 && watches == 0)
    }

    @Test fun lookupLosesEligibilityOnLockAndGrantExpiry() {
        enqueue(lookup.copy(grantUntil = 250)); available = true
        state = state.copy(awake = false); pass(); reason(Reason.LOCKED)
        state = state.copy(awake = true); clock(250); pass(); reason(Reason.WITHDRAWN)
        check(lookups == 0 && watches == 0)
    }

    @Test fun workspacePickupNeverInvokesPhoneOrProducer() {
        enqueue(watch.copy(need = Need.WORKSPACE)); pass(); reason(Reason.WORKSPACE)
        check(watches == 0 && lookups == 0 && started.isEmpty())
    }

    @Test fun cancellationPersistsEvenWhenOfflineAndDisabled() {
        enqueue(watch.copy(need = Need.OWNER)); pass()
        state = state.copy(workflows = false, online = false)
        queue.cancel(watch.key); queue = fresh(); pass()
        check(dismissed.contains(watch.key) && queue.views().isEmpty() && alarm == null)
        check(!queue.enqueue(watch.copy(version = 1)))
    }

    @Test fun redactedAlertUsesOnlyValidatedOwnerLink() {
        enqueue(watch.copy(need = Need.OWNER, plan = "SensitiveData")); pass()
        val notice = posted.single()
        check(notice.title == "Lemma" && notice.text == "Open Inbox to check a workflow.")
        check(notice.route == "/life?section=workflows&task=task_0001&run=" + watch.run)
        check("SensitiveData" !in notice.toString() && watch.binding !in notice.toString())
        check(runCatching { watch.copy(task = "task_0001&run=evil") }.isFailure)
        check(runCatching { watch.copy(run = "file:///private") }.isFailure)
        check(runCatching { start.copy(slot = "web domain") }.isFailure)
        check(runCatching { watch.copy(need = Need.PUBLIC_LOOKUP) }.isFailure)
    }

    @Test fun repeatedAlarmsAndProcessRestartCannotDuplicateAlerts() {
        enqueue(watch.copy(need = Need.OWNER)); repeat(4) { pass(); queue = fresh() }
        check(posted.size == 1)
        queue.acknowledge(watch.key); queue = fresh(); pass()
        check(posted.size == 1 && dismissed.single() == watch.key && queue.views().isEmpty())
    }

    @Test fun deniedNotificationsRetainInboxAndRoute() {
        state = state.copy(notifications = false)
        enqueue(watch.copy(need = Need.OWNER)); pass(); queue = fresh(); pass()
        check(posted.isEmpty() && queue.views().single().route == watch.route)
        state = state.copy(notifications = true); notificationAllowed = false; pass()
        check(posted.isEmpty() && queue.views().single().route == watch.route)
        notificationAllowed = true; pass(); pass(); check(posted.size == 1)
    }

    @Test fun quietHoursDelayOnlyTheNotice() {
        state = state.copy(quietUntil = 525)
        enqueue(watch.copy(need = Need.OWNER)); pass(); reason(Reason.OWNER)
        check(posted.isEmpty() && alarm == 425L)
        clock(525); pass(); check(posted.size == 1)
    }

    @Test fun staleCursorAndMismatchedBindingAreRejected() {
        enqueue(watch.copy(version = 7))
        for (stale in listOf(watch, watch.copy(version = 8, binding = "b".repeat(64)),
            watch.copy(version = 8, generation = 2), watch.copy(version = 8, epoch = 1))) check(!queue.enqueue(stale))
        enqueue(watch.copy(version = 8)); pass(); check(watches == 1)
    }

    @Test fun ownerAndDeviceBoundLedgerCannotMoveAcrossAccounts() {
        enqueue(start)
        val other = WorkflowJournal(directory, "wrong-owner", "device001", "workflow-alarm") { secret }
        check(other.read() == null)
        val encrypted = Files.walk(directory).use { paths -> paths.filter { it.fileName.toString() == "checkpoint" }.findFirst().get() }
        val text = Files.readAllBytes(encrypted).toString(Charsets.ISO_8859_1)
        check(start.task !in text && start.slot!! !in text)
        queue.erase(); check(ledger.read() == null && alarm == null)
    }

    @Test fun leaveLockReopenProducesOneOutstandingAlert() {
        state = state.copy(foreground = false)
        enqueue(watch); pass(); reason(Reason.WATCH)
        state = state.copy(awake = false); pass(); reason(Reason.LOCKED)
        clock(5100); queue = fresh(); pass(); reason(Reason.EXPIRED)
        check(posted.size == 1 && dismissed.isEmpty() && watches == 0)
    }

    @Test fun journalObserverOnlySeesCommittedWrites() {
        val writes = mutableListOf<Long?>()
        ledger.changed = { writes += ledger.read()?.number("serial") }
        check(ledger.replace(0, JSONObject()))
        check(!ledger.replace(0, JSONObject()))
        ledger.erase()
        check(writes == listOf(1L, null))
    }

    @Test fun a42WaitTickRechecksExactLeaseVersionPersonalGrantAndVisibleWatch() {
        val program = WorkflowProgram(coreVectors().getJSONObject("programs").getJSONObject("waiting").toString())
        val binding = WorkflowBinding("owner001", "device001", watch.task, "session", "binding-1", 3, "tab",
            "personal", 2, 6000, "inputs-01", fingerprint("{}".toByteArray()))
        val run = checkNotNull(watch.run)
        val journal = WorkflowJournal(directory, binding.owner, binding.device, run) { secret }
        val engine = WorkflowInterpreter(program)
        var cp = engine.start(run, JSONObject(), 100)
        repeat(2) { cp = engine.transition(cp, cp.stamp.event("tick"), 100).cursor }
        check(cp.status == "waiting")
        val row = JSONObject().put("cursor", cp.wire).put("binding", binding.pin()).put("program", program.digest)
            .put("deliveries", JSONObject()).put("issued", JSONObject()).put("reviews", JSONObject())
        check(journal.replace(0, row))
        val hint = checkNotNull(WakeTicket.fromCheckpoint(checkNotNull(journal.read()), binding, program))
        check(hint.due == 300L && hint.need == Need.WATCH)
        check(WakeTicket.fromCheckpoint(row, binding.copy(tabVersion = 3), program) == null)
        var version = cp.stamp.version
        var claims = 0
        val access = object : WorkflowAuthority {
            override fun claim(run: String, epoch: Long): JSONObject {
                claims++
                val snap = JSONObject().put("state", "waiting").put("node_id", "ready").put("loop_path", JSONArray())
                    .put("steps", cp.wire.getJSONObject("spent").number("steps")).put("value_ref", binding.inputRef)
                return cp.stamp.event("lease").put("lease_id", UUID.randomUUID().toString())
                    .put("lease_until", Instant.ofEpochMilli(500).toString()).put("deadline", Instant.ofEpochMilli(5000).toString())
                    .put("binding_id", binding.bindingId).put("plan_id", program.id).put("checkpoint", snap)
                    .put("pending", JSONArray())
            }
            override fun advance(batch: JSONObject): JSONObject {
                check(batch.number("expected_version") == version && batch.rows("requests").isEmpty())
                return JSONObject().put("run_id", run).put("event_id", batch.text("event_id"))
                    .put("epoch", 0).put("version", ++version).put("deliveries", JSONArray())
            }
            override fun stop(run: String, epoch: Long) = error("not a Stop request")
        }
        val drive = object : WorkflowDrive {
            override fun live() = LiveWorkflow(binding, cp.stamp.epoch, program.digest, true, true, true, true, true, 1,
                serviceVersion = version, ownerPaused = false)
            override fun observe(call: DriveDispatch) = error("unexpected observation")
            override fun transform(call: DriveDispatch) = error("unexpected transform")
            override fun consult(call: DriveDispatch) = error("unexpected consult")
            override fun stage(call: DriveDispatch, alias: String, expectedVersion: Long) = error("unexpected staging")
            override fun revision(stage: String, decision: String?) = error("unexpected lookup")
            override fun review(call: DriveDispatch) = error("unexpected approval")
            override fun write(call: DriveDispatch, alias: String, expectedVersion: Long) = error("unexpected write")
            override fun notifyOwner(call: DriveDispatch) = error("unexpected alert")
            override fun cancel() = Unit
        }
        val runner = WorkflowRunner(program, binding, journal, access, drive) { 300L }
        val live = drive.live()
        for (bad in listOf(live.copy(selectedCount = 2), live.copy(visibleWatch = false), live.copy(ownerPaused = true),
            live.copy(epoch = 1), live.copy(serviceVersion = 0), live.copy(binding = binding.copy(tabVersion = 3)))) {
            check(!tickVisible(hint, run, binding, bad, runner, 500))
        }
        for (age in listOf(null, -1L, 900_000L)) check(!tickVisible(hint, run, binding, live, runner, age))
        check(claims == 0)
        check(tickVisible(hint, run, binding, live, runner, 899_999))
        check(runner.status()!!.reason == "wait_timeout" && claims == 1)
        check(!tickVisible(hint, run, binding, live, runner, 899_999))
    }

    @Test fun scheduledStartEncodesExactOccurrenceAndRejectsChangedOrExpiredAdmission() {
        val proposal = ScheduledStart(start, "main_0001", "binding_0001", "input_0001")
        check(!proposal.submit(start.copy(slot = "other"), 100) { error("wrong occurrence") })
        check(!proposal.submit(start, 99) { error("early") })
        check(!proposal.submit(start, 4000) { error("missed") })
        check(!proposal.submit(start, 101) { "unexpected" })
        check(proposal.submit(start, 101) { args ->
            check(args.length() == 10 && args.getBoolean("p_scheduled") && args.text("p_task") == start.task)
            check(args.text("p_plan") == start.plan && args.number("p_revision") == 1L)
            check(args.text("p_slot") == start.slot && Instant.parse(args.text("p_due")).toEpochMilli() == 100L)
            check(Instant.parse(args.text("p_grant_expires")).toEpochMilli() == 6000L)
            check(args.text("p_participant") == "main_0001" && args.text("p_binding") == "binding_0001")
            check(args.text("p_input_ref") == "input_0001")
            watch.run
        })
    }
}
