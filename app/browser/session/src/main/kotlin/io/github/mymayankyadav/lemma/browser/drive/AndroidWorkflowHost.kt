package io.github.mymayankyadav.lemma.browser.drive

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.github.mymayankyadav.lemma.browser.drive.workflow.*
import io.github.mymayankyadav.lemma.browser.journey.JourneyAccess
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionPane
import io.github.mymayankyadav.lemma.browser.session.GeckoKitCommands
import io.github.mymayankyadav.lemma.browser.session.GeckoKitSeat
import io.github.mymayankyadav.lemma.gateway.CommandGateway
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Work
import java.security.KeyStore
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.lemma.browser.shell.companion.drive.DecisionRequest
import org.lemma.browser.shell.companion.drive.DriveTaskCompanionHost
import org.lemma.browser.shell.companion.drive.DriveTaskSnapshot

/** Only the enrolled Drive gateway can supply classified command work. Never reconstruct it from a plan. */
internal interface ClassifiedWorkflowRuntime : WorkflowRuntime {
    fun classified(call: DriveDispatch, request: DecisionRequest): Work?
    fun classifiedResult(call: DriveDispatch, outcome: CompletableFuture<CommandGateway.Outcome>)
}

/** Construct on the authenticated Drive session. Run journal and worker calls off the main thread.
 * A missing Kit adapter leaves Stop and reconciliation state available but cannot admit work. */
internal class AndroidWorkflowHost(
    context: Context,
    val run: String,
    private val binding: WorkflowBinding,
    private val program: WorkflowProgram,
    authority: WorkflowAuthority,
    private val runtime: WorkflowRuntime?,
    private val pane: BrowserSessionPane,
    private val companion: DriveTaskCompanionHost,
    private val task: DriveTaskBinding,
    private val seat: () -> GeckoKitSeat?,
    private val commands: GeckoKitCommands,
) : WorkflowDrive, AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var closed = false
    @Volatile var detached = false
        private set
    var controls: AutoCloseable? = null

    private fun releaseControls() {
        val prior = controls ?: return
        controls = null
        if (Looper.myLooper() == Looper.getMainLooper()) runCatching { prior.close() }
        else main.post { runCatching { prior.close() } }
    }

    private val journal = androidWorkflowJournal(context, binding, run)
    val runner = WorkflowRunner(program, binding, journal, authority, this,
        androidWorkflowStops(context, binding.owner), System::currentTimeMillis)

    fun observeSchedule() {
        WorkflowAlarms.bind(this, binding, program, journal, WorkflowAlarms.sourceFor(binding.owner))
    }

    private fun <T> onOwnerThread(block: () -> T?): T? {
        if (closed) return null
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val check = FutureTask { if (closed) null else block() }
        if (!main.post(check)) return null
        return try {
            check.get(1, TimeUnit.SECONDS)
        } catch (_: Exception) {
            check.cancel(false)
            null
        }
    }

    private fun snapshot(): DriveTaskSnapshot? {
        if (closed || !pane.visibleAndUnlocked() || !companion.enabled || !task.current() ||
            task.session.toString() != binding.session || task.task != binding.task ||
            task.generation.toLong() != binding.generation) return null
        val active = seat() ?: return null
        if (active.ownerOpening || active.driveTask !== task || active.activeTab() != binding.tab) return null
        val view = companion.snapshot() ?: return null
        val tab = binding.tabIn(view) ?: return null
        return view.takeIf { active.currentTaskTab(task.session, tab.ref, tab.profile.wire, tab.version, tab.site) }
    }

    override fun live(): LiveWorkflow? = onOwnerThread {
        if (snapshot() == null || runtime?.observationsAvailable() != true) null else runtime.capabilities()
    }

    override fun observe(call: DriveDispatch) = checkNotNull(runtime).deliver(call)
    override fun transform(call: DriveDispatch) = checkNotNull(runtime).deliver(call)
    override fun consult(call: DriveDispatch) = checkNotNull(runtime).deliver(call)
    override fun stage(call: DriveDispatch, alias: String, expectedVersion: Long) {
        check(call.op.text("alias") == alias && call.op.number("expected_version") == expectedVersion)
        checkNotNull(runtime).deliver(call)
    }
    override fun notifyOwner(call: DriveDispatch) = checkNotNull(runtime).deliver(call)
    override fun cancel() { runtime?.cancel(run) }

    override fun revision(stage: String, decision: String?) = runtime?.revision(stage, decision)

    private fun request(call: DriveDispatch): DecisionRequest? {
        val stage = call.inputs.text("stage")
        val decision = call.inputs.value("decision") as? String
        val source = program.ops.single { it.text("node_id") == call.op.text("staged_by") }
        val revision = runtime?.revision(stage, decision) ?: return null
        return onOwnerThread {
            val view = snapshot() ?: return@onOwnerThread null
            revision.resolve(view, binding, stage, decision, source.text("alias"),
                source.number("expected_version"), Instant.now())
        }
    }

    override fun review(call: DriveDispatch) {
        // The existing native card is the only signer. Opening it is never an approval or a receipt.
        check(onOwnerThread {
            if (!call.current() || request(call) == null) false else { task.showThread(); true }
        } == true)
        checkNotNull(runtime).deliver(call)
    }

    override fun write(call: DriveDispatch, alias: String, expectedVersion: Long) {
        val port = checkNotNull(runtime)
        val card = checkNotNull(request(call))
        val guarded = DriveDispatch(call.delivery, call.key, call.attempt, call.op, call.inputs, call.resultId) {
            call.current() && request(call) == card
        }
        check(guarded.current())
        check(call.op.text("alias") == alias && call.op.number("expected_version") == expectedVersion)
        if (port is ClassifiedWorkflowRuntime) {
            val work = checkNotNull(port.classified(guarded, card))
            val result = onOwnerThread { classified(work, guarded) }
            port.classifiedResult(guarded, checkNotNull(result))
        } else {
            check(guarded.current())
            port.deliver(guarded)
        }
    }

    private fun classified(work: Work, call: DriveDispatch): CompletableFuture<CommandGateway.Outcome>? {
        val command = work.command()
        val claim = work.claim()
        val permit = work.permit()
        if (command.kind() != CommandGateway.Kind.ACT || command.owner().toString() != binding.owner ||
            command.device().toString() != binding.device || command.session() != task.session ||
            command.id() != claim.id() || claim.session() != task.session || claim.device() != command.device() ||
            claim.protocol() != command.protocol() || claim.kind() != command.kind() || claim.nonce() != command.nonce() ||
            command.issued() != claim.issued() || command.expires() != claim.expires() ||
            permit.mode() != CommandGateway.Mode.DRIVE || permit.session() != task.session ||
            permit.grant() != command.grant() || permit.epoch() != command.epoch() ||
            !task.matches(work, claim.args())) return null
        fun active() = work.active().asBoolean && Instant.now() < command.expires() &&
            Instant.now() < permit.ends() && call.current()
        if (!active()) return null
        // Retain Drive's classifier, rule engine, owner prompt and bound seat through the final step.
        return commands.execute(Work(command, claim, permit) { active() })
    }

    override fun close() {
        if (closed) return
        closed = true
        runner.retire()
        // A terminal or detached seat cannot keep a workflow measurement alive.
        JourneyAccess.stopWorkflow(binding.owner)
        runtime?.cancel(run)
        releaseControls()
        WorkflowAlarms.release(this)
        CompletableFuture.runAsync {
            runner.suspendForOwner()
            detached = true
        }
    }

    fun stop() {
        closed = true
        runner.retire()
        JourneyAccess.stopWorkflow(binding.owner)
        runtime?.cancel(run)
        releaseControls()
        WorkflowAlarms.release(this)
        CompletableFuture.runAsync {
            runner.stop()
            runner.syncStop()
            WorkflowAlarms.sendStops()
        }
    }

    /** Explicit owner deletion runs on the serial worker. */
    fun erase() {
        closed = true
        runner.retire()
        runtime?.cancel(run)
        releaseControls()
        WorkflowAlarms.release(this)
        journal.erase()
    }
}

internal fun androidWorkflowJournal(context: Context, binding: WorkflowBinding, run: String): WorkflowJournal =
    androidWorkflowJournal(context, binding.owner, binding.device, run)

/** Stays under the owner's own key. Another account can neither read nor send it. */
internal fun androidWorkflowStops(context: Context, owner: String) = WorkflowStops(
    androidWorkflowJournal(context, owner, "native-phone", "stop-queue-v1"),
) { androidWorkflowJournal(context, owner, it.device, it.run) }

internal fun androidWorkflowJournal(context: Context, owner: String, device: String, run: String): WorkflowJournal {
    val alias = "lemma.a42.v1." + fingerprint((owner + "\n" + device).toByteArray())
    return WorkflowJournal(context.noBackupFilesDir.toPath(), owner, device, run) {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = store.getKey(alias, null)
        if (existing != null) existing as SecretKey else {
            val purpose = KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            val spec = KeyGenParameterSpec.Builder(alias, purpose)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).setRandomizedEncryptionRequired(true).build()
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                init(spec)
                generateKey()
            }
        }
    }
}
