package io.github.mymayankyadav.lemma.browser.session

import io.github.mymayankyadav.lemma.browser.securefill.ApprovalAuditProof
import io.github.mymayankyadav.lemma.browser.securefill.SecureFillFrame
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Work
import org.lemma.browser.agent.DriveAuditEvent
import org.lemma.browser.agent.DriveBrowser
import org.lemma.browser.agent.DriveRuleInputs
import org.lemma.browser.agent.DriveRulePolicy
import org.lemma.browser.agent.DriveScheduler
import org.lemma.browser.agent.DriveStep
import org.lemma.browser.agent.DriveTab
import org.lemma.browser.agent.ElementRef
import org.lemma.browser.agent.GuardLease
import org.lemma.browser.agent.PreparedBrowserStep
import org.lemma.browser.agent.StepContext
import org.lemma.browser.agent.StepOutcome
import org.lemma.browser.agent.StepRunner
import org.lemma.browser.agent.StepTarget
import org.lemma.browser.agent.TargetRect
import org.lemma.browser.rules.Preset
import org.lemma.browser.rules.RuleDefaults
import org.lemma.browser.rules.RuleEngine
import org.lemma.browser.rules.RuleRequest
import org.lemma.browser.securefill.CodeDigits
import org.lemma.browser.securefill.FillChoice
import org.lemma.browser.securefill.FillKind
import org.lemma.browser.securefill.PreparedSecureFill
import org.lemma.browser.securefill.ReceivedCode
import org.lemma.browser.securefill.SecureFill
import org.lemma.browser.securefill.SecureInput
import java.net.URI
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.HexFormat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage

/** Runs the merged Kit's credential step under the installed command fence. */
internal object SecureFillCommandTest {
    private val page = URI("https://general.fixture.invalid/login")
    private val origin = checkNotNull(SessionPage.origin(page))
    private val field = ElementRef("1760241400123:7", "e12")
    private const val now = 1_796_643_600_000L
    private val key = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    fun runAll(base: Work, defaults: RuleDefaults) {
        val work = Work(base.command(), base.claim(), base.permit()) { true }
        runCode(work, defaults, FillChoice.APPROVE, now, StepOutcome.FILLED)
        runCode(work, defaults, FillChoice.DECLINE, now - 1, StepOutcome.DECLINED)
        runCode(work, defaults, FillChoice.APPROVE, now - 600_000, StepOutcome.EXPIRED)
        runCode(work, defaults, FillChoice.YOUR_TURN, now - 2, StepOutcome.YOUR_TURN)
        println("A19_REAL_SECURE_FILL_COMMAND_PASS")
    }

    private fun runCode(work: Work, defaults: RuleDefaults, choice: FillChoice, arrival: Long, expected: StepOutcome) {
        val fence = CommandRuleFence()
        val step = DriveStep.SecureFill(field, FillKind.CODE)
        val target = StepTarget(field, "textbox", "Sign-in code", "text", true, null, null, emptyList(),
            true, TargetRect(0f, 0f, 20f, 20f))
        val calls = mutableListOf<String>()
        val expectedDigits = "048215"
        val smsDigits = expectedDigits.toCharArray()
        val postCheck = CompletableFuture<Boolean>()
        val audit = mutableListOf<DriveAuditEvent>()
        val clock = Clock.fixed(Instant.ofEpochMilli(now), ZoneOffset.UTC)
        var signedFrame: ByteArray? = null
        var deliveredSignature: ByteArray? = null
        val host = SecureFill(
            { requested, _ ->
                check(requested == origin && fence.active)
                calls += "source"
                CompletableFuture.completedFuture(ReceivedCode(origin, "Lemma fixture", arrival, smsDigits))
            },
            { _, _, _ -> error("A code command reached the password manager") },
            { request, _ ->
                check(request.site == origin && request.kind == FillKind.CODE &&
                    request.sender == "Lemma fixture" && request.codeExpiresAtMillis == arrival + 600_000 &&
                    request.maskedCode == "••••")
                calls += "sheet"
                CompletableFuture.completedFuture(choice)
            },
            { bytes, _ ->
                val frame = checkNotNull(SecureFillFrame.parse(bytes, work.permit().session(), now))
                check(frame.kind == FillKind.CODE && frame.origin == origin && frame.bytes.contentEquals(bytes))
                calls += "sign"
                signedFrame = bytes
                val signature = Signature.getInstance("SHA256withECDSA").run {
                    initSign(key.private)
                    update(frame.bytes)
                    sign()
                }
                deliveredSignature = signature
                CompletableFuture.completedFuture(signature)
            },
            { owner, phone, bytes, signature ->
                check(owner == work.command().owner().toString() && phone == work.command().device().toString())
                calls += "verify"
                Signature.getInstance("SHA256withECDSA").run {
                    initVerify(key.public)
                    update(bytes)
                    verify(signature)
                }
            },
            clock,
        )
        val inputs = fence.policy(RuleEngine(defaults, passkeyEnabled = true), { site, action ->
            DriveRuleInputs(RuleRequest(work.command().owner().toString(), work.command().device().toString(),
                work.permit().session().toString(), defaults.revision, site, action, Preset.STANDARD))
        }, classifyTarget = ::classifyBrowserTarget)
        val policy = inputs.explainUnverifiedClicks(
            DriveRulePolicy(inputs.engine, inputs.rules, inputs.expectedScriptWrite, inputs.classifyTarget).withSecureFill(host),
        ) { error("Secure fill showed the ordinary unverified-click notice") }
        val browser = object : DriveBrowser {
            override fun isAvailable() = true
            override fun tabs(): List<DriveTab> = emptyList()
            override fun prepare(step: DriveStep) = CompletableFuture.completedFuture<PreparedBrowserStep?>(
                object : PreparedSecureFill {
                    override val context = StepContext(step, "t1", page, target = target)
                    override val targetBinding = "2/7/13"
                    override val boxes = expectedDigits.length
                    override fun isCurrent() = CompletableFuture.completedFuture(true)
                    override fun typeCode(digits: CodeDigits, input: SecureInput): CompletionStage<Boolean> {
                        check(fence.active && input.beginDelivery() == 60_000L)
                        check(digits.size == boxes && expectedDigits.indices.all { digits.digitAt(it) == expectedDigits[it].digitToInt() })
                        calls += "native"
                        return CompletableFuture.completedFuture(true)
                    }
                    override fun fillPassword(requestDataset: (Int, () -> Boolean) -> CompletionStage<Boolean>,
                        input: SecureInput, finished: CompletionStage<Unit>): CompletionStage<Boolean> =
                        error("A code command reached the password editor")
                    override fun revokeInput() = CompletableFuture.completedFuture(true)
                },
            )
            override fun perform(step: PreparedBrowserStep, stillAuthorized: () -> Boolean): CompletionStage<Boolean> =
                error("A code command reached the ordinary editor")
            override fun cancelInput() = Unit
        }
        val scheduler = object : DriveScheduler {
            override fun nowMillis() = 0L
            override fun after(delayMillis: Long, action: () -> Unit): AutoCloseable {
                if (delayMillis == 0L) dispatch(action)
                return AutoCloseable {}
            }
            override fun dispatch(action: () -> Unit) = action()
        }
        val runner = StepRunner(browser, policy, {
            calls += "guard"
            CompletableFuture.completedFuture(object : GuardLease {
                override fun finish(): CompletionStage<Boolean> = postCheck
                override fun cancel() = Unit
            })
        }, { audit += it }, scheduler)
        check(runner.giveBack())

        val result = fence.run(work, listOf(step)) { runner.run(listOf(step)) }
        if (expected == StepOutcome.FILLED) {
            check(calls == listOf("source", "sheet", "sign", "verify", "guard", "native"))
            check(!result.isDone && audit.isEmpty()) { "The secure result escaped before the guard post-check" }
            postCheck.complete(true)
        } else {
            val expectedCalls = if (expected == StepOutcome.EXPIRED) listOf("source") else listOf("source", "sheet")
            check(calls == expectedCalls)
        }
        val event = audit.single()
        val receipt = result.join().single()
        check(event.action == "secure_fill" && receipt.action == event.action)
        check(receipt.outcome == expected && event.outcome == expected)
        check(smsDigits.all { it == '\u0000' } && !fence.active)
        val proof = ApprovalAuditProof.fromEvent(event)
        if (expected == StepOutcome.FILLED) {
            val digest = MessageDigest.getInstance("SHA-256").digest(checkNotNull(signedFrame))
            check(checkNotNull(proof).frameSha256 == HexFormat.of().formatHex(digest))
            check(proof.signatureDer().contentEquals(checkNotNull(deliveredSignature)))
        } else {
            check(proof == null)
        }
    }
}
