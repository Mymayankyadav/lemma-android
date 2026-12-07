package io.github.mymayankyadav.lemma.browser.securefill

import org.lemma.browser.agent.DriveAuditEvent
import org.lemma.browser.agent.ElementRef
import org.lemma.browser.agent.StepKind
import org.lemma.browser.agent.StepOutcome
import org.lemma.browser.agent.approval.ApprovalAuthority
import org.lemma.browser.agent.approval.ApprovalDetails
import org.lemma.browser.agent.approval.ApprovalSignature
import org.lemma.browser.agent.approval.ApprovalSummary
import org.lemma.browser.agent.approval.VerifiedApprovalProof
import org.lemma.browser.rules.Origin
import org.lemma.browser.rules.PasskeyRequirement
import org.lemma.browser.securefill.FillKind
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletableFuture

object SecureFillFrameTest {
    private val session = UUID.fromString("d0ec0167-51f6-495f-8c2e-bb6cf506ea05")
    private const val now = 1_796_643_600_000L

    @JvmStatic
    fun main(args: Array<String>) {
        val code = codeFrame(now - 590_000, now + 60_000)
        val approvedCode = checkNotNull(parse(code))
        check(approvedCode.bytes.contentEquals(code.toByteArray()))
        check(approvedCode.expiresAtMillis == now + 10_000)
        check(approvedCode.kind == FillKind.CODE && approvedCode.origin.value == "https://signin.example")
        val password = frame("password", "null", "null", now + 60_000)
        val approvedPassword = checkNotNull(parse(password))
        check(approvedPassword.bytes.contentEquals(password.toByteArray()))
        check(approvedPassword.kind == FillKind.PASSWORD && approvedPassword.expiresAtMillis == now + 60_000)
        check(SecureFillFrame.parse(code.toByteArray(), UUID.randomUUID(), now) == null)
        check(parse(codeFrame(now - 600_000, now + 60_000)) == null)
        check(parse(codeFrame(now + 1, now + 60_000)) == null)
        check(parse(codeFrame(now - 1, now)) == null)
        check(parse(codeFrame(now - 1, now + 60_001)) == null)
        check(parse(frame("password", "$now", "null", now + 60_000)) == null)
        check(parse(frame("password", "null", "\"sender\"", now + 60_000)) == null)
        check(parse(code.replace("\"kind\":\"code\"", "\"kind\":\"password\"")) == null)
        check(parse(code.replace("\"field\":\"e12\"", "\"field\":\"e00\"")) == null)
        check(parse(code.replace("\"target\":\"2/7/13\"", "\"target\":\"renderer\"")) == null)
        check(parse(code.replace("https://signin.example", "https://signin.example:443")) == null)
        check(parse(code.replace("\"version\":1", "\"version\":1,\"version\":1")) == null)
        check(parse(code.replace("\"version\":1", "\"version\":\"1\"")) == null)
        check(parse(code.replace("\"version\":1", "\"version\":1.0")) == null)
        check(parse(" $code") == null)
        check(parse(code.replace("\"sender\":", "\"sender\" :")) == null)
        check(parse(code.replace("लेम्मा\\\" - SMS", "लेम्मा\u202e - SMS")) == null)
        enrollmentMustPrecedeTheFrame()
        auditRetainsOnlyImmutableHashAndSignature()
        auditAcceptsRealPasskeyProof()
        println("SecureFillFrameTest passed")
    }

    private fun enrollmentMustPrecedeTheFrame() {
        val old = checkNotNull(parse(codeFrame(now - 590_000, now + 60_000)))
        // Receipt expiry is only ten seconds away, but the signed frame was issued at now.
        check(old.issuedAtMillis == now && old.expiresAtMillis == now + 10_000)
        val first = ApprovalEnrollmentTime(now + 5)
        check(!first.accepts(old.issuedAtMillis) && !first.accepts(now + 5))
        val next = checkNotNull(parse(frame("password", "null", "null", now + 60_006), now + 6))
        check(first.accepts(next.issuedAtMillis))
        val replacement = ApprovalEnrollmentTime(now + 7)
        check(!replacement.accepts(old.issuedAtMillis) && !replacement.accepts(next.issuedAtMillis))
        val fresh = checkNotNull(parse(frame("password", "null", "null", now + 60_008), now + 8))
        check(replacement.accepts(fresh.issuedAtMillis))
    }

    private fun auditRetainsOnlyImmutableHashAndSignature() {
        val digest = "ab".repeat(32)
        val der = byteArrayOf(0x30, 6, 2, 1, 1, 2, 1, 1)
        val encoded = Base64.getEncoder().encodeToString(der)
        val fill = ApprovalAuditProof.fromBase64(digest, encoded)
        val passkey = ApprovalAuditProof(digest, der)
        check(fill.frameSha256 == digest && fill.signatureDer().contentEquals(passkey.signatureDer()))
        der[0] = 1
        passkey.signatureDer()[0] = 1
        check(passkey.signatureDer()[0] == 0x30.toByte())
        check(runCatching { ApprovalAuditProof.fromBase64(digest, encoded.trimEnd('=')) }.isFailure)
        check(runCatching { ApprovalAuditProof(digest.uppercase(), fill.signatureDer()) }.isFailure)
        check(runCatching { ApprovalAuditProof(digest, der) }.isFailure)
        val zero = byteArrayOf(0x30, 6, 2, 1, 0, 2, 1, 1)
        check(runCatching { ApprovalAuditProof(digest, zero) }.isFailure)
    }

    private fun auditAcceptsRealPasskeyProof() {
        val key = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val origin = checkNotNull(Origin.parse("https://mail.fixture.invalid"))
        val summary = ApprovalSummary(session.toString(), "fixture-step", "t1", origin,
            ElementRef("1760241400123:7", "e12"),
            ApprovalDetails.Send(listOf("owner@example.invalid"), emptyList(), emptyList(), "Fixture subject", "Fixture body"))
        val requirement = PasskeyRequirement(summary.details.action, origin, summary.digest)
        val authority = ApprovalAuthority({ frame ->
            val der = Signature.getInstance("SHA256withECDSA").run {
                initSign(key.private)
                update(frame.bytes())
                sign()
            }
            CompletableFuture.completedFuture(ApprovalSignature(der))
        }, { key.public }, clock = Clock.fixed(Instant.ofEpochMilli(now), ZoneOffset.UTC))
        val signed = checkNotNull(authority.requestSignature(summary).toCompletableFuture().join())
        check(authority.verifyAndConsume(signed, summary) { requirement })
        check(!authority.verifyAndConsume(signed, summary) { requirement })
        val event = DriveAuditEvent(StepKind.CLICK, "t1", origin.value, StepOutcome.APPLIED,
            approval = VerifiedApprovalProof(signed))
        val proof = checkNotNull(ApprovalAuditProof.fromEvent(event))
        check(proof.frameSha256 == signed.frame.digest)
        check(proof.signatureDer().contentEquals(signed.signature.bytes()))
        proof.signatureDer().fill(0)
        check(proof.signatureDer().contentEquals(signed.signature.bytes()))
    }

    private fun parse(frame: String, time: Long = now) = SecureFillFrame.parse(frame.toByteArray(), session, time)

    private fun codeFrame(arrival: Long, expires: Long) = frame("code", "$arrival", "\"लेम्मा\\\" - SMS\"", expires)

    private fun frame(kind: String, arrival: String, sender: String, expires: Long) =
        """{"action":"secret.fill.$kind","arrivalMillis":$arrival,"expiresAtMillis":$expires,"field":"e12","kind":"$kind","origin":"https://signin.example","sender":$sender,"session":"$session","snapshot":"1760241400123:7","step":"651fbb5d-0929-47c8-ac2d-2ae71fa9ffe8","tab":"t1","target":"2/7/13","version":1}"""
}
