package io.github.mymayankyadav.lemma.gateway.keys

import org.lemma.browser.agent.DriveScheduler
import org.lemma.browser.agent.ElementRef
import org.lemma.browser.agent.StepRunner
import org.lemma.browser.agent.approval.ApprovalAuthority
import org.lemma.browser.agent.approval.ApprovalDetails
import org.lemma.browser.agent.approval.ApprovalFrame as BrowserFrame
import org.lemma.browser.agent.approval.ApprovalRequestCommitment
import org.lemma.browser.agent.approval.ApprovalSignature
import org.lemma.browser.agent.approval.ApprovalSigner as BrowserSigner
import org.lemma.browser.agent.approval.ApprovalSummary
import org.lemma.browser.agent.approval.P256ApprovalVerifier
import org.lemma.browser.agent.approval.PasskeyChoice
import org.lemma.browser.agent.approval.PasskeyPrompt
import org.lemma.browser.agent.approval.PasskeyReply
import org.lemma.browser.rules.Origin
import org.lemma.browser.rules.PasskeyRequirement
import org.lemma.browser.rules.Preset
import org.lemma.browser.rules.RuleDefaults
import org.lemma.browser.rules.RuleEngine
import org.lemma.browser.rules.RuleRequest
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.HexFormat

private const val ISSUED_AT = 1_796_490_000_123L

private fun summary(
    details: ApprovalDetails,
    request: ApprovalRequestCommitment? = null,
    origin: String = "https://checkout.fixture.invalid",
) = ApprovalSummary(
    "session-1", "step-9", "t1", checkNotNull(Origin.parse(origin)),
    ElementRef("123-456-789:4", "e17"), details, request,
)

private fun browserSigner(nativeSigner: ApprovalSigner) = BrowserSigner { incoming ->
    nativeSigner.signAsync(ApprovalFrame.parse(incoming.bytes())) { result ->
        (result as? ApprovalSigner.Signed)?.let { ApprovalSignature(it.signatureDer()) }
    }
}

private fun fixtureProof(frame: ApprovalFrame, key: PrivateKey): ApprovalSigner.Signed {
    val signer = Signature.getInstance("SHA256withECDSA")
    signer.initSign(key)
    signer.update(frame.signingBytes())
    return ApprovalSigner.Signed("fixture", signer.sign())
}

fun main(args: Array<String>) {
    val decoder = Base64.getDecoder()
    val b25 = Path.of(args[1])
    val fixtures = linkedMapOf(
        "account-change" to ApprovalDetails.AccountChange.visible("Delivery notices", "Off"),
        "account-create" to ApprovalDetails.AccountCreate("Fixture reader"),
        "delete" to ApprovalDetails.Delete(listOf("Draft 3", "Old note")),
        "password" to ApprovalDetails.Password,
        "send" to ApprovalDetails.Send(listOf("reader@example.test"), emptyList(), emptyList(), "Résumé / revision",
            "Line 1\nLine 2\nLine 3\nFixture footer"),
        "order" to ApprovalDetails.Order(listOf("2 × Travel mug", "Notebook \"A6\""), "₹1,234.50", "UPI", "Home"),
        "code" to ApprovalDetails.Code("VM-FIXTURE", 1_796_490_000_000L),
    )
    val nonces = fixtures.keys.take(5).mapIndexed { index, name -> name to (index + 1).toString(16).padStart(32, '0') }.toMap()
        .plus("order" to "00112233445566778899aabbccddeeff")
        .plus("code" to "ffeeddccbbaa99887766554433221100")

    for (line in Files.readAllLines(Path.of(args[0]))) {
        val (name, hex, spki, _, signature) = line.split('\t')
        val bytes = HexFormat.of().parseHex(hex)
        val publicKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(decoder.decode(spki)))
        val proof = ApprovalSignature(decoder.decode(signature))
        val frame = BrowserFrame(summary(fixtures.getValue(name)), nonces.getValue(name), ISSUED_AT)
        check(frame.bytes().contentEquals(bytes)) { "$name differs from B25 production bytes" }
        check(ApprovalFrame.parse(bytes).signingBytes().contentEquals(bytes)) { "$name changed at the A18 boundary" }
        check(P256ApprovalVerifier.verify(frame, proof, publicKey)) { "B25 refused $name signature" }

        if (name == "order" || name == "code") {
            check(bytes.contentEquals(Files.readAllBytes(b25.resolve("$name.json"))))
            check(proof.bytes().contentEquals(decoder.decode(Files.readString(b25.resolve("$name.sig.base64")).trim())))
            check(publicKey.encoded.contentEquals(decoder.decode(Files.readString(b25.resolve("public-key.der.base64")).trim())))
        }
    }

    val pairs = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
    val syntheticKey = pairs.generateKeyPair()
    var enrolled: PublicKey? = syntheticKey.public
    val signer = browserSigner(ApprovalSigner { frame, complete ->
        complete.accept(fixtureProof(frame, syntheticKey.private))
        ApprovalSigner.Cancellation {}
    })
    val clock = Clock.fixed(Instant.ofEpochMilli(ISSUED_AT), ZoneOffset.UTC)
    val authority = ApprovalAuthority(signer, { enrolled }, clock = clock)
    val defaults = RuleDefaults.bundled()
    val rules = RuleEngine(defaults, clock = clock, passkeyEnabled = true)
    fun policy(step: ApprovalSummary, preset: Preset = Preset.STANDARD) = rules.evaluateStep(
        RuleRequest("fixture-owner", "fixture-phone", step.sessionId, defaults.revision, step.origin,
            step.details.action, preset), step.bytes(),
    ).passkey

    val liveOrigin = "https://general.fixture.invalid"
    val request = ApprovalRequestCommitment.Binder()
    val masked = ApprovalDetails.AccountChange.masked("Recovery address")
    val current = summary(masked, request.commit("address=first".encodeToByteArray()), liveOrigin)
    val changed = summary(masked, request.commit("address=second".encodeToByteArray()), liveOrigin)
    val proof = authority.requestSignature(current).toCompletableFuture().join()!!
    check(!authority.verifyAndConsume(proof, changed) { checkNotNull(policy(changed)) })
    val accepted = authority.requestSignature(current).toCompletableFuture().join()!!
    check(authority.verifyAndConsume(accepted, current) { checkNotNull(policy(current)) })
    check(!authority.verifyAndConsume(accepted, current) { checkNotNull(policy(current)) })

    val policyRevoked = authority.requestSignature(current).toCompletableFuture().join()!!
    check(!authority.verifyAndConsume(policyRevoked, current) { policy(current, Preset.READ_ONLY) })
    val enrollmentRevoked = authority.requestSignature(current).toCompletableFuture().join()!!
    check(!authority.verifyAndConsume(enrollmentRevoked, current) {
        enrolled = null
        checkNotNull(policy(current))
    })
    enrolled = syntheticKey.public
    check(!authority.verifyAndConsume(enrollmentRevoked, current) { checkNotNull(policy(current)) })

    val recipients = List(40) { "क".repeat(512) }
    val large = summary(ApprovalDetails.Send(recipients, recipients, recipients, "Fixture", "First line"), origin = liveOrigin)
    val largeProof = authority.requestSignature(large).toCompletableFuture().join()!!
    check(largeProof.frame.bytes().size > 32 * 1024)
    check(authority.verifyAndConsume(largeProof, large) { checkNotNull(policy(large)) })
    checkB25Cancellation(current, checkNotNull(policy(current)), clock, syntheticKey.private, syntheticKey.public)
    println("A18/B25 interoperability passed for seven signed vectors, live policy, enrollment revocation, masked changes, " +
        "nonce replay, large recipient lists and sheet-to-native cancellation on startup, Block and the visible-sheet timeout")
}

private enum class CancellationPath { STARTUP, BLOCK, TIMEOUT }

private class SheetScheduler : DriveScheduler {
    private data class Deadline(val at: Long, val action: () -> Unit)

    private var elapsed = 0L
    private var deadline: Deadline? = null

    override fun nowMillis() = elapsed

    override fun after(delayMillis: Long, action: () -> Unit): AutoCloseable {
        check(deadline == null)
        val scheduled = Deadline(elapsed + delayMillis, action)
        deadline = scheduled
        return AutoCloseable { if (deadline === scheduled) deadline = null }
    }

    override fun dispatch(action: () -> Unit) = action()

    fun advanceTo(now: Long) {
        check(now >= elapsed)
        elapsed = now
        val scheduled = deadline ?: return
        if (elapsed >= scheduled.at) {
            deadline = null
            scheduled.action()
        }
    }
}

private fun checkB25Cancellation(
    summary: ApprovalSummary,
    requirement: PasskeyRequirement,
    clock: Clock,
    privateKey: PrivateKey,
    publicKey: PublicKey,
) {
    for (path in CancellationPath.entries) {
        val scheduler = SheetScheduler()
        val queued = ArrayDeque<Runnable>()
        val nativeResults = mutableListOf<ApprovalSigner.Result>()
        var forwarded = 0
        lateinit var attempt: ApprovalSigningRequest
        lateinit var lateProof: ApprovalSigner.Signed
        lateinit var prompt: PasskeyPrompt
        val nativeSigner = ApprovalSigner { frame, complete ->
            attempt = ApprovalSigningRequest(queued::addLast) { outcome ->
                nativeResults.add(outcome)
                complete.accept(outcome)
            }
            lateProof = fixtureProof(frame, privateKey)
            if (path == CancellationPath.STARTUP) prompt.cancel()
            ApprovalSigner.Cancellation {
                forwarded++
                attempt.cancel()
            }
        }
        val authority = ApprovalAuthority(browserSigner(nativeSigner), { publicKey }, clock = clock,
            monotonicMillis = scheduler::nowMillis)
        prompt = checkNotNull(PasskeyPrompt.open(summary, requirement, authority, scheduler))
        // An attached sheet may have been off-screen longer than its approval timeout before its first draw.
        val shownAt = StepRunner.APPROVAL_TIMEOUT_MS + 1_000
        val tapReady = shownAt + StepRunner.APPROVAL_TAP_GUARD_MS
        val expiresAt = shownAt + StepRunner.APPROVAL_TIMEOUT_MS
        scheduler.advanceTo(shownAt)
        check(!prompt.choose(PasskeyChoice.APPROVE))
        check(prompt.markPresented())
        scheduler.advanceTo(tapReady - 1)
        check(!prompt.choose(PasskeyChoice.APPROVE))
        check(!prompt.markPresented())
        scheduler.advanceTo(if (path == CancellationPath.TIMEOUT) expiresAt - 1 else tapReady)
        check(prompt.choose(PasskeyChoice.APPROVE))
        attempt.finish(lateProof)
        when (path) {
            CancellationPath.STARTUP -> check(prompt.result.toCompletableFuture().isDone)
            CancellationPath.BLOCK -> check(prompt.choose(PasskeyChoice.BLOCK))
            CancellationPath.TIMEOUT -> {
                check(!prompt.result.toCompletableFuture().isDone)
                scheduler.advanceTo(expiresAt)
                check(prompt.result.toCompletableFuture().isDone)
            }
        }

        check(prompt.result.toCompletableFuture().join() == PasskeyReply.Blocked)
        prompt.cancel()
        check(forwarded == 1 && queued.size == 1)
        queued.removeFirst().run()
        check(nativeResults == listOf(ApprovalSigner.Refusal.DECLINED))
    }
}
