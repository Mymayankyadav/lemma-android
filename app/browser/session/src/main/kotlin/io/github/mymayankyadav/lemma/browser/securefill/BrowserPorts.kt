package io.github.mymayankyadav.lemma.browser.securefill

import android.app.Activity
import io.github.mymayankyadav.lemma.browser.session.BrowserSafetySettings
import io.github.mymayankyadav.lemma.browser.session.BrowserSecureFillBinding
import io.github.mymayankyadav.lemma.browser.session.CommandRuleFence
import io.github.mymayankyadav.lemma.browser.session.SessionPage
import io.github.mymayankyadav.lemma.browser.session.TrustedBrowserPrompt
import org.lemma.browser.agent.DriveApprovalMetadata
import org.lemma.browser.agent.approval.ApprovalAuthority
import org.lemma.browser.agent.approval.ApprovalSigner
import org.lemma.browser.agent.approval.ApprovalSummary
import org.lemma.browser.agent.approval.P256ApprovalVerifier
import org.lemma.browser.rules.ActionClass
import org.lemma.browser.rules.Origin
import org.lemma.browser.securefill.ApprovalSigner as FillApprovalSigner
import org.lemma.browser.securefill.ApprovalVerifier as FillApprovalVerifier
import org.lemma.browser.securefill.CodeSource
import org.lemma.browser.securefill.FillChoice
import org.lemma.browser.securefill.FillKind
import org.lemma.browser.securefill.FillSheet
import org.lemma.browser.securefill.PasswordFill
import org.lemma.browser.securefill.ReceivedCode
import org.lemma.browser.securefill.SecureFill
import java.util.concurrent.CompletableFuture

/** One authenticated Drive lease owns these Android host services. */
internal class BrowserPorts private constructor(
    private val activity: Activity,
    private val binding: BrowserSecureFillBinding,
    private val passwords: AndroidPasswordFill,
    private val commandActive: () -> Boolean,
    private val settings: BrowserSafetySettings,
    private val retainVerifiedFill: (VerifiedSecureFill) -> Boolean,
    private val trustedApprovalPlan: (CommandRuleFence.ApprovalTarget) -> DriveApprovalMetadata?,
) : AutoCloseable {
    private val sms = lazy(LazyThreadSafetyMode.NONE) { SmsCodeSource(activity) }
    private val sheet = SecureFillSheet(activity, binding.task, ::allowsFill)
    private val approval = AndroidDriveApproval(activity, binding, ::current)
    private var closed = false
    private val promptOwnership = TrustedBrowserPrompt.register(activity, ::trustedPromptHasFocus)

    private val codeSource = CodeSource { origin, finished ->
        if (!allowsCode(origin)) CompletableFuture.completedFuture(null)
        else {
            val reply = CompletableFuture<ReceivedCode?>()
            val request = sms.value.request(finished) { allowsCode(origin) }
            request.whenComplete { code, error ->
                val digits = code?.takeDigits()
                val allowed = runCatching { allowsCode(origin) && !finished.toCompletableFuture().isDone }.getOrDefault(false)
                if (code == null || digits == null || error != null || !allowed) {
                    digits?.fill('\u0000')
                    reply.complete(null)
                } else {
                    val delivered = reply.complete(ReceivedCode(origin, code.sender, code.arrivedAtMillis, digits))
                    if (!delivered) digits.fill('\u0000')
                }
            }
            reply.whenComplete { _, _ -> if (reply.isCancelled) request.toCompletableFuture().cancel(false) }
            reply
        }
    }

    private val passwordFill = PasswordFill { target, stillAuthorized, finished ->
        passwords.request(target.tabId, target.virtualId, { allowsPassword(target.origin) }, stillAuthorized, finished)
    }

    private val fillSigner = FillApprovalSigner { bytes, finished ->
        val frame = fillFrame(bytes)
        if (frame == null || !allowsFill(frame.origin, frame.kind)) CompletableFuture.completedFuture(null)
        else approval.signFill(frame, finished) { allowsFill(frame.origin, frame.kind) }
    }

    private val fillVerifier = FillApprovalVerifier { ownerId, phoneId, bytes, signature ->
        val frame = fillFrame(bytes) ?: return@FillApprovalVerifier false
        val proof = if (allowsFill(frame.origin, frame.kind)) approval.verifyFill(ownerId, phoneId, frame, signature) else null
        val accepted = proof != null && retainVerifiedFill(proof)
        if (!accepted) frame.bytes.fill(0)
        accepted
    }

    fun approvalMetadata(target: CommandRuleFence.ApprovalTarget): DriveApprovalMetadata? {
        val rule = target.rule
        val phone = binding.connection.phone()
        val action = rule.action.wireName
        if (!current() || rule.sessionId != binding.permit.session().toString() ||
            rule.ownerId != phone.owner().toString() || rule.phoneId != phone.device().toString() ||
            !settings.allowsPasskey(rule.origin.value, action)) return null
        val plan = trustedApprovalPlan(target) ?: return null
        val destination = SessionPage.origin(plan.request.destination) ?: return null
        return plan.takeIf { it.details.action == rule.action && current() &&
            settings.allowsPasskey(rule.origin.value, action) && settings.allowsPasskey(destination.value, action) }
    }

    private fun allowsStepApproval(summary: ApprovalSummary): Boolean {
        val destination = summary.requestOrigin ?: return false
        val action = summary.details.action.wireName
        return current() && settings.allowsPasskey(summary.origin.value, action) &&
            settings.allowsPasskey(destination.value, action)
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
    private fun allowsFill(origin: Origin, kind: FillKind) = when (kind) {
        FillKind.CODE -> allowsCode(origin)
        FillKind.PASSWORD -> allowsPassword(origin)
    }

    private fun fillFrame(bytes: ByteArray) = SecureFillFrame.parse(bytes, binding.permit.session(), System.currentTimeMillis())

    private fun trustedPromptHasFocus(): Boolean = current() &&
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
        fun create(
            activity: Activity,
            binding: BrowserSecureFillBinding,
            passwordFill: AndroidPasswordFill,
            commandActive: () -> Boolean,
            settings: BrowserSafetySettings,
            retainVerifiedFill: (VerifiedSecureFill) -> Boolean,
            trustedApprovalPlan: (CommandRuleFence.ApprovalTarget) -> DriveApprovalMetadata? = { null },
        ): BrowserPorts = BrowserPorts(activity, binding, passwordFill, commandActive, settings, retainVerifiedFill,
            trustedApprovalPlan).also {
            it.approval.prepareEnrollment()
        }

        /** A retained Kit seat may only call ports opened for its current owner-approved lease. */
        fun secureFill(ports: () -> BrowserPorts?): SecureFill = SecureFill(
            codeSource = CodeSource { origin, finished ->
                ports()?.codeSource?.request(origin, finished) ?: CompletableFuture.completedFuture(null)
            },
            passwordFill = PasswordFill { target, stillAuthorized, finished ->
                ports()?.passwordFill?.fill(target, stillAuthorized, finished) ?: CompletableFuture.completedFuture(false)
            },
            sheet = FillSheet { request, finished ->
                ports()?.sheet?.show(request, finished) ?: CompletableFuture.completedFuture(FillChoice.YOUR_TURN)
            },
            signer = FillApprovalSigner { frame, finished ->
                ports()?.fillSigner?.sign(frame, finished) ?: CompletableFuture.completedFuture(null)
            },
            verifier = FillApprovalVerifier { owner, phone, frame, signature ->
                ports()?.fillVerifier?.verifies(owner, phone, frame, signature) == true
            },
            trustedPromptHasFocus = { ports()?.trustedPromptHasFocus() == true },
        )

        fun approvalAuthority(ports: () -> BrowserPorts?): ApprovalAuthority = ApprovalAuthority(
            signer = ApprovalSigner { frame ->
                val current = ports() ?: return@ApprovalSigner CompletableFuture.completedFuture(null)
                current.approval.signStep(frame, current::allowsStepApproval)
            },
            enrolledPublicKey = { ports()?.approval?.enrolledPublicKey() },
            verifier = P256ApprovalVerifier,
        )
    }
}
