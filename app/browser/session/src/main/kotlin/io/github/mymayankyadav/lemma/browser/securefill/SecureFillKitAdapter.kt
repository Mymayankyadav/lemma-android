package io.github.mymayankyadav.lemma.browser.securefill

import android.app.Activity
import io.github.mymayankyadav.lemma.browser.session.BrowserSafetySettings
import io.github.mymayankyadav.lemma.browser.session.BrowserSecureFillBinding
import io.github.mymayankyadav.lemma.browser.session.CommandRuleFence
import io.github.mymayankyadav.lemma.browser.session.SessionPage
import io.github.mymayankyadav.lemma.browser.session.TrustedBrowserPrompt
import org.json.JSONObject
import org.lemma.browser.agent.DriveAudit
import org.lemma.browser.agent.DriveAuditEvent
import org.lemma.browser.agent.DriveGuard
import org.lemma.browser.agent.DriveRulePolicy
import org.lemma.browser.agent.DriveStep
import org.lemma.browser.agent.ElementRef
import org.lemma.browser.agent.RequestField
import org.lemma.browser.agent.StepContext
import org.lemma.browser.agent.StepResult
import org.lemma.browser.agent.payment.PaymentHandover
import org.lemma.browser.approvals.GeckoDriveSeat
import org.lemma.browser.approvals.LemmaColors
import org.lemma.browser.rules.ActionClass
import org.lemma.browser.rules.Origin
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebResponse
import java.net.URI
import java.security.PublicKey
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage

/** The pinned Kit's only A19 call site. These declarations are replaced by B23/B25 imports at the pin update. */
internal object SecureFillKitAdapter {
    internal enum class FillKind(val wireName: String) { CODE("code"), PASSWORD("password") }
    internal enum class FillChoice { APPROVE, DECLINE, YOUR_TURN }
    internal data class FillSheetRequest(val site: Origin, val kind: FillKind, val sender: String?,
        val codeExpiresAtMillis: Long?, val maskedCode: String?)
    internal fun interface FillSheet {
        fun show(request: FillSheetRequest, finished: CompletionStage<Unit>): CompletionStage<FillChoice>
    }
    internal class ReceivedCode(val origin: Origin, val sender: String, val arrivedAtMillis: Long, private val digits: CharArray)
    internal fun interface CodeSource {
        fun request(origin: Origin, finished: CompletionStage<Unit>): CompletionStage<ReceivedCode?>
    }
    internal interface PasswordTarget {
        val origin: Origin
        val field: ElementRef
        val tabId: String
        val virtualId: Int
    }
    internal fun interface PasswordFill {
        fun fill(target: PasswordTarget, stillAuthorized: () -> Boolean, finished: CompletionStage<Unit>): CompletionStage<Boolean>
    }
    internal fun interface FillApprovalSigner {
        fun sign(frame: ByteArray, finished: CompletionStage<Unit>): CompletionStage<ByteArray?>
    }
    internal fun interface FillApprovalVerifier {
        fun verifies(ownerId: String, phoneId: String, frame: ByteArray, signature: ByteArray): Boolean
    }
    internal interface ApprovalFrame { fun bytes(): ByteArray }
    internal class ApprovalSignature(der: ByteArray) {
        init { require(der.size in 8..72) }
        private val der = der.copyOf()
        fun bytes(): ByteArray = der.copyOf()
    }
    internal fun interface ApprovalSigner {
        fun sign(frame: ApprovalFrame): CompletionStage<ApprovalSignature?>
    }
    internal interface ApprovalDetails { val action: ActionClass }
    internal class ApprovalRequest(val method: String, val destination: URI, body: List<RequestField> = emptyList()) {
        private val fields = body.toList()
    }
    internal class DriveApprovalMetadata(val details: ApprovalDetails, val request: ApprovalRequest)
    internal fun interface ApprovalMetadataProvider {
        fun metadata(context: StepContext): DriveApprovalMetadata?
    }
    internal interface SecureFillEvidence {
        val stepSummaryDigest: String
        val signature: String
    }
    internal interface VerifiedApprovalProof {
        val frameSha256: String
        val signature: ApprovalSignature
    }

    fun createSeat(
        activity: Activity,
        runtime: GeckoRuntime,
        extension: WebExtension,
        initialPage: URI,
        theme: LemmaColors,
        policy: CommandRuleFence.PolicyInputs,
        guard: DriveGuard,
        audit: DriveAudit,
        allowsUri: (URI) -> Boolean,
        receiveDownload: (WebResponse) -> Boolean,
        onTabSession: (String, GeckoSession) -> Unit,
        onStop: () -> Unit,
        paymentHandover: PaymentHandover?,
        browserPorts: () -> BrowserPorts?,
    ): GeckoDriveSeat {
        val passkeyEnabled = BrowserSafetySettings.featureEnabled(activity)
        val supervisedAutofill = passkeyEnabled && browserPorts()?.ownsDriveAutofill() == true
        val metadata = ApprovalMetadataProvider { context ->
            policy.approvalFrom(context) { target -> browserPorts()?.approvalMetadata(target) }
        }
        val kitPolicy = createPolicy(policy, metadata, passkeyEnabled)
        // The pin update attaches B23 SecureFill and B25 ApprovalAuthority at this constructor.
        return GeckoDriveSeat(activity, runtime, extension, initialPage, theme, kitPolicy, guard, audit, allowsUri,
            receiveDownload, onTabSession, onStop, paymentHandover, true, supervisedAutofill)
    }

    @Suppress("UNUSED_PARAMETER")
    private fun createPolicy(inputs: CommandRuleFence.PolicyInputs, metadata: ApprovalMetadataProvider,
        passkeyEnabled: Boolean): DriveRulePolicy =
        DriveRulePolicy(inputs.engine, inputs.rules, inputs.expectedScriptWrite, inputs.classifyTarget)
        // B25's constructor additionally takes metadata::metadata and the same passkeyEnabled flag.

    @Suppress("UNUSED_PARAMETER")
    fun auditProof(event: DriveAuditEvent): ApprovalAuditProof? = null
        // The pinned event has no proof. Use event.secureFillEvidence and event.approval at the pin update.

    fun auditProof(evidence: SecureFillEvidence): ApprovalAuditProof =
        ApprovalAuditProof.fromBase64(evidence.stepSummaryDigest, evidence.signature)

    fun auditProof(evidence: VerifiedApprovalProof): ApprovalAuditProof =
        ApprovalAuditProof(evidence.frameSha256, evidence.signature.bytes())

    @Suppress("UNUSED_PARAMETER")
    fun parseSecureFill(target: ElementRef, kind: String): DriveStep? = null

    fun secureFieldKind(entry: JSONObject): String? = MaskedFillTarget.kind(entry)

    fun allowsFieldCommand(fillKind: String?, command: String, requestedKind: String?): Boolean =
        MaskedFillTarget.allowsCommand(fillKind, command, requestedKind)

    @Suppress("UNUSED_PARAMETER")
    fun writeStepOutcome(step: StepResult, row: JSONObject) {
        row.put("outcome", "refused").put("code", "unsupported")
    }
}

/** One active, authenticated Drive lease owns these Android host services. */
internal class BrowserPorts private constructor(
    private val activity: Activity,
    private val binding: BrowserSecureFillBinding,
    private val passwords: AndroidPasswordFill,
    private val commandActive: () -> Boolean,
    private val settings: BrowserSafetySettings,
    private val trustedApprovalPlan: (CommandRuleFence.ApprovalTarget) -> SecureFillKitAdapter.DriveApprovalMetadata?,
) : AutoCloseable {
    private val sms = lazy(LazyThreadSafetyMode.NONE) { SmsCodeSource(activity) }
    private val sheet = SecureFillSheet(activity)
    private val approval = AndroidDriveApproval(activity, binding, ::current)
    private var closed = false
    private val promptOwnership = TrustedBrowserPrompt.register(activity, ::trustedPromptHasFocus)

    val codeSource = SecureFillKitAdapter.CodeSource { origin, finished ->
        if (!allowsCode(origin)) CompletableFuture.completedFuture(null)
        else {
            val reply = CompletableFuture<SecureFillKitAdapter.ReceivedCode?>()
            sms.value.request(finished) { allowsCode(origin) }.whenComplete { code, error ->
                val digits = code?.takeDigits()
                val allowed = runCatching { allowsCode(origin) && !finished.toCompletableFuture().isDone }.getOrDefault(false)
                if (code == null || digits == null || error != null || !allowed) {
                    digits?.fill('\u0000')
                    reply.complete(null)
                } else {
                    val delivered = reply.complete(SecureFillKitAdapter.ReceivedCode(origin, code.sender, code.arrivedAtMillis, digits))
                    if (!delivered) digits.fill('\u0000')
                }
            }
            reply
        }
    }

    val passwordFill = SecureFillKitAdapter.PasswordFill { target, stillAuthorized, finished ->
        passwords.request(target.tabId, target.virtualId, { allowsPassword(target.origin) }, stillAuthorized, finished)
    }

    val fillSheet = SecureFillKitAdapter.FillSheet { request, finished ->
        val code = request.kind == SecureFillKitAdapter.FillKind.CODE
        sheet.show(request.site.value, binding.task, code, request.sender, request.codeExpiresAtMillis,
            request.maskedCode, finished) { allowsFill(request.site, code) }.thenApply {
            when (it) {
                SecureFillSheet.Choice.APPROVE -> SecureFillKitAdapter.FillChoice.APPROVE
                SecureFillSheet.Choice.DECLINE -> SecureFillKitAdapter.FillChoice.DECLINE
                SecureFillSheet.Choice.YOUR_TURN -> SecureFillKitAdapter.FillChoice.YOUR_TURN
            }
        }
    }

    val fillSigner = SecureFillKitAdapter.FillApprovalSigner { bytes, finished ->
        val frame = fillFrame(bytes)
        if (frame == null || !allowsFill(frame.origin, frame.code)) CompletableFuture.completedFuture(null)
        else approval.signFill(frame, finished) { allowsFill(frame.origin, frame.code) }
    }

    val fillVerifier = SecureFillKitAdapter.FillApprovalVerifier { ownerId, phoneId, bytes, signature ->
        val frame = fillFrame(bytes)
        frame != null && allowsFill(frame.origin, frame.code) && approval.verifies(ownerId, phoneId, frame.bytes, signature)
    }

    val stepSigner = SecureFillKitAdapter.ApprovalSigner { frame ->
        val native = approval.signStep(frame.bytes(), settings::allowsPasskey)
        val reply = CompletableFuture<SecureFillKitAdapter.ApprovalSignature?>()
        native.whenComplete { bytes, error ->
            reply.complete(if (error == null && bytes != null) SecureFillKitAdapter.ApprovalSignature(bytes) else null)
        }
        reply.whenComplete { _, _ -> if (reply.isCancelled) native.cancel(false) }
        reply
    }

    fun enrolledPublicKey(): PublicKey? = approval.enrolledPublicKey()

    fun approvalMetadata(target: CommandRuleFence.ApprovalTarget): SecureFillKitAdapter.DriveApprovalMetadata? {
        val rule = target.rule
        val action = rule.action.wireName
        if (!current() || rule.sessionId != binding.permit.session().toString() ||
            !settings.allowsPasskey(rule.origin.value, action)) return null
        val plan = trustedApprovalPlan(target) ?: return null
        val destination = SessionPage.origin(plan.request.destination) ?: return null
        return plan.takeIf { it.details.action == rule.action && current() &&
            settings.allowsPasskey(rule.origin.value, action) && settings.allowsPasskey(destination.value, action) }
    }

    fun allows(origin: Origin, action: ActionClass): Boolean = when (action) {
        ActionClass.SECRET_FILL_CODE -> allowsCode(origin)
        ActionClass.SECRET_FILL_PASSWORD -> allowsPassword(origin)
        else -> true
    }

    private fun current() = !closed && !activity.isFinishing && !activity.isDestroyed &&
        !activity.isInPictureInPictureMode && runCatching { binding.current() && commandActive() }.getOrDefault(false)
    private fun allowsCode(origin: Origin) = current() && settings.allowsCode(origin.value)
    private fun allowsPassword(origin: Origin) = current() && settings.allowsPassword(origin.value)
    private fun allowsFill(origin: Origin, code: Boolean) = if (code) allowsCode(origin) else allowsPassword(origin)

    private fun fillFrame(bytes: ByteArray) = SecureFillFrame.parse(bytes, binding.permit.session(), System.currentTimeMillis())

    fun trustedPromptHasFocus(): Boolean = current() &&
        (sms.isInitialized() && sms.value.trustedPromptHasFocus() || passwords.trustedPromptHasFocus() ||
            sheet.trustedPromptHasFocus() || approval.trustedPromptHasFocus())

    fun ownsDriveAutofill(): Boolean = !closed && binding.current()

    fun cancel() {
        if (sms.isInitialized()) sms.value.cancel()
        passwords.cancel()
        sheet.cancel()
        approval.cancel()
    }

    override fun close() {
        if (closed) return
        closed = true
        promptOwnership.close()
        if (sms.isInitialized()) sms.value.close()
        passwords.close()
        sheet.cancel()
        approval.close()
        settings.close()
    }

    companion object {
        fun create(activity: Activity, binding: BrowserSecureFillBinding, passwordFill: AndroidPasswordFill,
            commandActive: () -> Boolean, settings: BrowserSafetySettings,
            trustedApprovalPlan: (CommandRuleFence.ApprovalTarget) -> SecureFillKitAdapter.DriveApprovalMetadata? = { null }): BrowserPorts =
            BrowserPorts(activity, binding, passwordFill, commandActive, settings, trustedApprovalPlan).also {
                it.approval.prepareEnrollment()
            }
    }
}
