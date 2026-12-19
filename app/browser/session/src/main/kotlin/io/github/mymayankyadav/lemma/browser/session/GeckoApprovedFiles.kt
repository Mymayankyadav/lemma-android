package io.github.mymayankyadav.lemma.browser.session

import android.os.Handler
import android.os.Looper
import io.github.mymayankyadav.lemma.browser.drive.DriveArtifact
import io.github.mymayankyadav.lemma.browser.drive.DriveFilePort
import io.github.mymayankyadav.lemma.browser.drive.DriveFileRead
import io.github.mymayankyadav.lemma.browser.drive.DriveFileResult
import io.github.mymayankyadav.lemma.browser.drive.DriveFileStatus
import io.github.mymayankyadav.lemma.browser.drive.DriveFileTarget
import io.github.mymayankyadav.lemma.browser.drive.DriveTaskBinding
import org.lemma.browser.agent.DriveRuleInputs
import org.lemma.browser.agent.StepContext
import org.lemma.browser.agent.StepKind
import org.lemma.browser.agent.StepPermission
import org.lemma.browser.agent.tabs.DriveTabBinding
import org.lemma.browser.core.InstalledRuleEvaluation
import org.lemma.browser.rules.ActionClass
import org.lemma.browser.rules.Decision
import org.lemma.browser.rules.Origin
import org.lemma.browser.rules.RuleEngine
import org.lemma.browser.agent.tabs.DriveTabProfile
import org.lemma.browser.approvals.ApprovedFileAuthority
import org.lemma.browser.approvals.ApprovedFileClaim
import org.lemma.browser.approvals.ApprovedFilePolicy
import org.lemma.browser.approvals.ApprovedFileProposal
import org.lemma.browser.approvals.ApprovedFileResult
import org.lemma.browser.approvals.ApprovedFileStatus
import org.lemma.browser.approvals.GeckoDriveSeat
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Only the signed-channel worker supplies operations. Kit callbacks run on the owner thread. */
internal class GeckoApprovedFiles(
    private val task: DriveTaskBinding,
    private val seat: GeckoDriveSeat,
    private val drivingAndIdle: () -> Boolean,
    private val currentTab: (DriveFileTarget) -> Boolean,
) : DriveFilePort, ApprovedFileAuthority {
    private data class Operation(val target: DriveFileTarget, val proposal: ApprovedFileProposal, val claim: ApprovedFileClaim?)
    private val operation = AtomicReference<Operation?>()
    private val owner = Handler(Looper.getMainLooper())

    init {
        seat.bindApprovedFiles(this)
        task.installFiles(this)
    }

    private fun live(op: Operation): Boolean {
        val target = op.target
        return Looper.myLooper() == owner.looper && operation.get() === op && drivingAndIdle() && task.current() &&
            task.session == target.session && task.task == target.task && task.generation == target.generation &&
            Instant.now() < target.expiresAt && Instant.now() < target.file.expiresAt &&
            task.fileCurrent(target) && currentTab(target)
    }

    val busy get() = operation.get() != null
    override val ready get() = !busy && drivingAndIdle() && task.current()

    /** B50 file reads are native requests, never relay Work. The Kit asks canRead against
     * the selected document and optional child before mapping the one approved input. */
    fun permission(context: StepContext, engine: RuleEngine,
                   inputs: (Origin, ActionClass) -> DriveRuleInputs?): StepPermission {
        val op = operation.get() ?: return StepPermission.Block
        val target = op.target
        val origin = SessionPage.origin(context.page) ?: return StepPermission.Block
        val child = target.frame.takeUnless { it == "top" }
        if (!live(op) || context.step.kind != StepKind.READ_MAP || context.step.action != "read_map" ||
            context.target != null || context.destination != null || context.tabId != target.tab.ref ||
            origin.value != target.tab.site || context.frameOrigin != child) return StepPermission.Block
        for (site in listOfNotNull(origin, child?.let { Origin.parse(it) ?: return StepPermission.Block })) {
            val rule = inputs(site, ActionClass.READ) ?: return StepPermission.Block
            val request = rule.request
            if (request.action != ActionClass.READ || request.origin != site ||
                request.sessionId != target.session.toString()) return StepPermission.Block
            val decision = InstalledRuleEvaluation.evaluate(engine, request, rule.site, rule.session, rule.relaxation)
            if (decision != Decision.ALLOW && !(decision == Decision.SESSION_ONLY && rule.approvedInSetup))
                return StepPermission.Block
        }
        return if (live(op)) StepPermission.Allow else StepPermission.Block
    }

    override fun pending(requestRef: String): ApprovedFileProposal? =
        operation.get()?.takeIf { it.claim == null && it.target.ref == requestRef && live(it) }?.proposal

    override fun current(claimRef: String): ApprovedFileClaim? =
        operation.get()?.takeIf { it.claim?.claimRef == claimRef && live(it) }?.claim

    private fun <T> call(target: DriveFileTarget, claim: UUID?, dispatch: (Operation) -> CompletableFuture<T>): T {
        check(Looper.myLooper() != owner.looper)
        val tab = target.tab
        val binding = DriveTabBinding(tab.ref, tab.version.toLong(), DriveTabProfile.entries.single { it.wireName == tab.profile.wire })
        val file = target.artifact
        val proposal = ApprovedFileProposal(target.task, target.session.toString(), target.generation.toLong(),
            target.ref, target.revision, target.digest, binding, tab.site, target.frame, target.field, target.recipient,
            target.file.ref, target.file.version, file.sha256, file.name, file.size, file.mime, target.expiresAt.toEpochMilli())
        val op = Operation(target, proposal, claim?.let { ApprovedFileClaim(it.toString(), proposal) })
        check(operation.compareAndSet(null, op))
        val reply = CompletableFuture<T>()
        try {
            check(owner.post {
                try {
                    check(live(op))
                    dispatch(op).whenComplete { result, failure ->
                        if (failure != null) reply.completeExceptionally(failure) else reply.complete(result)
                    }
                } catch (failure: Exception) {
                    reply.completeExceptionally(failure)
                }
            })
            return reply.get(30, TimeUnit.SECONDS)
        } finally {
            operation.compareAndSet(op, null)
        }
    }

    private fun facts(target: DriveFileTarget, policy: ApprovedFilePolicy?): List<String>? =
        policy?.takeIf { it.requestRef == target.ref && it.revision == target.revision && it.digest == target.digest &&
            it.fieldKind == "file" && it.origin == target.tab.site && it.frame == target.frame }?.policyFacts?.toList()

    override fun read(target: DriveFileTarget): DriveFileRead? {
        val policy = call(target, null) { seat.classifyFileProposal(it.proposal) }
        return facts(target, policy)?.let(::DriveFileRead)
    }

    private fun result(target: DriveFileTarget, value: ApprovedFileResult): DriveFileResult {
        val status = when (value.status) {
            ApprovedFileStatus.CONFIRMED -> DriveFileStatus.CONFIRMED
            ApprovedFileStatus.FAILED -> DriveFileStatus.FAILED
            ApprovedFileStatus.UNCERTAIN -> DriveFileStatus.UNCERTAIN
        }
        return DriveFileResult(status, facts(target, value.policy), value.acknowledgement)
    }

    override fun assign(target: DriveFileTarget, artifact: DriveArtifact, bytes: ByteArray, claim: UUID): DriveFileResult {
        require(target.artifact == artifact && bytes.size.toLong() == artifact.size)
        return result(target, call(target, claim) { seat.assignApprovedFile(checkNotNull(it.claim), bytes) })
    }

    override fun reconcile(target: DriveFileTarget, claim: UUID): DriveFileResult =
        result(target, call(target, claim) { seat.reconcileApprovedFile(checkNotNull(it.claim)) })
}
