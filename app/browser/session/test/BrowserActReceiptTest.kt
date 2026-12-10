package io.github.mymayankyadav.lemma.gateway

import io.github.mymayankyadav.lemma.browser.securefill.BrowserActReceipt
import io.github.mymayankyadav.lemma.browser.securefill.SecureFillFrame
import io.github.mymayankyadav.lemma.browser.securefill.VerifiedSecureFill
import io.github.mymayankyadav.lemma.gateway.CommandGateway.*
import io.github.mymayankyadav.lemma.gateway.keys.SignedDeviceResult
import org.json.JSONArray
import org.json.JSONObject
import org.lemma.browser.agent.DriveAuditEvent
import org.lemma.browser.agent.DriveStep
import org.lemma.browser.agent.ElementRef
import org.lemma.browser.agent.SecureFillEvidence
import org.lemma.browser.agent.StepOutcome
import org.lemma.browser.agent.StepResult
import org.lemma.browser.securefill.FillKind
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.function.BooleanSupplier

object BrowserActReceiptTest {
    private val now = Instant.parse("2026-12-03T10:01:00.150Z")
    private val publicKey = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()
    private val enrollment = UUID.randomUUID()

    @JvmStatic
    fun main(args: Array<String>) {
        val cases = JSONArray()
        for (kind in FillKind.entries) {
            val fixture = Fixture(kind)
            val outcome = fixture.filled(fixture.work())
            check(outcome.status() == "done")
            val wire = ResultWire.encode(fixture.command, outcome, now)
            check(!ResultWire.stepReceipt(fixture.claim, wire)) { "A raw proof fit the paused receipt allowlist" }
            cases.put(fixture.wire(kind.wireName, wire))
        }
        val payment = Fixture(FillKind.CODE)
        val click = DriveStep.Click(payment.step.target)
        payment.args.getJSONArray("steps").put(0, JSONObject().put("kind", "click").put("target_ref", click.target.ref))
        fun handover(origin: String?) = BrowserActReceipt(payment.work(), listOf(click)).outcome(
            listOf(StepResult(click.kind, StepOutcome.YOUR_TURN)), origin)
        val handover = handover("https://shop.example")
        val paymentWire = ResultWire.encode(payment.command, handover, now)
        check(handover.payload().getJSONObject("payment").getString("origin") == "https://shop.example")
        check(ResultWire.stepReceipt(payment.claim, paymentWire))
        cases.put(payment.wire("payment", paymentWire))
        for (origin in listOf(null, "https://shop.example/checkout?private=1")) {
            check(!handover(origin).payload().has("payment"))
        }
        val unsafe = JSONObject(paymentWire.toString(Charsets.UTF_8))
        unsafe.getJSONObject("payload").getJSONObject("payment").put("amount", "private")
        check(!ResultWire.stepReceipt(payment.claim, unsafe.toString().toByteArray()))

        val fixture = Fixture(FillKind.CODE)
        for (result in listOf(StepOutcome.DECLINED, StepOutcome.EXPIRED)) {
            val outcome = fixture.receipt().outcome(fixture.result(result))
            check(outcome.status() == "refused" && !outcome.payload().has("audit"))
            cases.put(fixture.wire(result.wireName, ResultWire.encode(fixture.command, outcome, now)))
        }
        checkRefusal(fixture.receipt().outcome(fixture.result(StepOutcome.FILLED)))
        val mismatched = fixture.receipt()
        val wrongTarget = fixture.proof("e2")
        check(!mismatched.retain(wrongTarget.first))
        wrongTarget.first.close()
        val wrongEvidence = fixture.proof()
        check(mismatched.retain(wrongEvidence.first))
        mismatched.record(wrongEvidence.second.copy(secureFillEvidence = SecureFillEvidence("0".repeat(64), "")),
            now.toEpochMilli())
        checkRefusal(mismatched.outcome(fixture.result(StepOutcome.FILLED)))
        check(wrongEvidence.first.frame.bytes.all { it == 0.toByte() })
        val revoked = fixture.receipt()
        val proof = fixture.proof()
        check(revoked.retain(proof.first))
        revoked.record(proof.second, now.toEpochMilli())
        fixture.active.set(false)
        checkRefusal(revoked.outcome(fixture.result(StepOutcome.FILLED)))
        check(proof.first.frame.bytes.all { it == 0.toByte() })
        val cancelled = Fixture(FillKind.PASSWORD)
        val wiped = cancelled.proof()
        cancelled.receipt().use { check(it.retain(wiped.first)) }
        check(wiped.first.frame.bytes.all { it == 0.toByte() })
        cases.put(checkNotNull(exerciseUpload(pauseBeforeUpload = false)))
        cases.put(checkNotNull(exerciseUpload(pauseBeforeUpload = true)))
        cases.put(checkNotNull(exerciseUpload(pauseBeforeUpload = true, clockConflict = true)))
        exerciseUpload(pauseBeforeUpload = true, copy = true)
        exerciseUpload(pauseBeforeUpload = true, stop = true)
        exerciseUpload(pauseBeforeUpload = true, forge = "arbitrary")
        exerciseUpload(pauseBeforeUpload = true, forge = "extra")
        exerciseUpload(pauseBeforeUpload = true, forge = "signature")
        exerciseUpload(pauseBeforeUpload = true, forge = "field")
        Files.writeString(Path.of(args.single()), JSONObject()
            .put("enrollment", enrollment.toString())
            .put("approval_spki", base64(publicKey.public.encoded))
            .put("cases", cases).toString())
        println("A19_BROWSER_ACT_RECEIPT_PASS")
    }

    private fun checkRefusal(outcome: Outcome) {
        check(outcome.status() == "refused" && outcome.payload().opt("code") == "offline" &&
            !outcome.payload().has("audit") && !outcome.payload().has("results"))
    }

    private class Fixture(private val kind: FillKind) {
        val active = AtomicBoolean(true)
        val phone = Phone(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID())
        val permit = Permit(Mode.DRIVE, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 7, now.plusSeconds(60))
        val step = DriveStep.SecureFill(ElementRef("123-456-789:4", "e1"), kind)
        val args = JSONObject().put("snapshot_ref", "snapshot-fixture").put("steps", JSONArray().put(JSONObject()
            .put("kind", "secure_fill").put("target_ref", step.target.ref).put("fill_kind", kind.wireName)))
        val command = Queued(UUID.randomUUID(), phone.owner(), phone.device(), phone.key(), permit.session(), permit.grant(),
            permit.epoch(), 1, 1, Kind.ACT, now.minusMillis(1_500), now.plusSeconds(20), UUID.randomUUID().toString())
        val claim = Claimed(command.id(), phone.device(), command.session(), 1, Kind.ACT, command.issued(),
            command.expires(), command.nonce(), args)

        fun work() = Work(command, claim, permit, BooleanSupplier(active::get))
        fun receipt() = BrowserActReceipt(work(), listOf(step))
        fun result(outcome: StepOutcome) = listOf(StepResult(step.kind, outcome, step.action))

        fun proof(target: String = step.target.ref): Pair<VerifiedSecureFill, DriveAuditEvent> {
            val issued = now.minusMillis(450).toEpochMilli()
            val sender = if (kind == FillKind.CODE) "\"VM-FIXTURE\"" else "null"
            val arrived = if (kind == FillKind.CODE) (issued - 1_000).toString() else "null"
            val origin = "https://example.invalid"
            val json = """{"action":"secret.fill.${kind.wireName}","arrivalMillis":$arrived,"expiresAtMillis":${issued + 60_000},"field":"$target","kind":"${kind.wireName}","origin":"$origin","sender":$sender,"session":"${permit.session()}","snapshot":"${step.target.snapshotId}","step":"${UUID.randomUUID()}","tab":"t1","target":"123/456/7","version":1}"""
            val exact = json.toByteArray(Charsets.UTF_8)
            val frame = checkNotNull(SecureFillFrame.parse(exact, permit.session(), now.toEpochMilli()))
            val der = sign(exact)
            val proof = VerifiedSecureFill(frame, phone.owner(), phone.device(), enrollment, sha256(publicKey.public.encoded), der)
            val evidence = SecureFillEvidence(sha256(exact), base64(der))
            return proof to DriveAuditEvent(step.kind, "t1", null, StepOutcome.FILLED, step.action, secureFillEvidence = evidence)
        }

        fun filled(work: Work): Outcome = BrowserActReceipt(work, listOf(step)).use { receipt ->
            val (proof, event) = proof()
            val exact = proof.frame.bytes.toString(Charsets.UTF_8)
            check(receipt.retain(proof))
            receipt.record(event, now.toEpochMilli())
            val outcome = receipt.outcome(result(StepOutcome.FILLED))
            check(outcome.payload().getJSONArray("audit").getJSONObject(0).getJSONObject("approval").getString("frame_json") == exact)
            check(proof.frame.bytes.all { it == 0.toByte() })
            outcome
        }

        fun wire(name: String, bytes: ByteArray) = JSONObject()
            .put("name", name).put("owner", phone.owner().toString()).put("auth_session", phone.authSession().toString())
            .put("command", JSONObject().put("kind", "act").put("protocol_version", 1)
                .put("command_id", command.id().toString()).put("device_id", phone.device().toString())
                .put("session_id", permit.session().toString()).put("correlation_id", command.nonce())
                .put("issued_at", command.issued().truncatedTo(ChronoUnit.SECONDS).toString())
                .put("expires_at", command.expires().truncatedTo(ChronoUnit.SECONDS).toString()).put("args", args))
            .put("wire", bytes.toString(Charsets.UTF_8))
    }

    private fun exerciseUpload(pauseBeforeUpload: Boolean, copy: Boolean = false, stop: Boolean = false,
                               forge: String? = null, clockConflict: Boolean = false): JSONObject? {
        val fixture = Fixture(FillKind.CODE)
        val opened = AtomicReference<Lease>()
        val installed = CountDownLatch(1)
        val signed = CountDownLatch(1)
        val uploaded = ArrayBlockingQueue<String>(1)
        val firstReceipt = AtomicReference<SignedDeviceResult>()
        val offered = AtomicBoolean()
        val backend = object : Backend {
            override fun signedIn(phone: Phone) = true
            override fun policy(phone: Phone) = Policy(true, fixture.permit.epoch())
            override fun pending(phone: Phone): List<Queued> {
                check(installed.await(3, TimeUnit.SECONDS))
                return if (offered.compareAndSet(false, true)) listOf(fixture.command) else emptyList()
            }
            override fun authority(phone: Phone, command: Queued, local: Permit) = Authority(
                policy(phone), Session(local.session(), phone.device(), phone.key(), local.client(), local.mode(),
                    local.epoch(), "active", local.ends()),
                Grant(local.grant(), local.client(), local.mode().scope, local.epoch(), now.minusSeconds(1), local.ends(), false),
            )
            override fun claim(phone: Phone, command: Queued) = fixture.claim
            // Core claimed in the previous second, before the phone received the claim.
            override fun claimedAt(phone: Phone, command: Queued) = now.minusMillis(1_140)
            override fun upload(phone: Phone, result: SignedDeviceResult) {
                if (clockConflict && firstReceipt.compareAndSet(null, result)) throw CoreAccess.Unavailable(409)
                if (clockConflict) check(result === firstReceipt.get()) { "A parked clock retry changed signed bytes" }
                uploaded.add(result.resultUtf8().toString(Charsets.UTF_8))
            }
            override fun subscribe(phone: Phone, wake: Runnable) = AutoCloseable {}
        }
        CommandGateway(fixture.phone, backend, { context, bytes ->
            val result = SignedDeviceResult(context, bytes, sign(bytes))
            if (stop) opened.get().close() else if (pauseBeforeUpload) opened.get().pause()
            signed.countDown()
            result
        }, Clock.fixed(now, ZoneOffset.UTC), {}, {}, { id, key, frame, der ->
            id == enrollment && key == sha256(publicKey.public.encoded) && Signature.getInstance("SHA256withECDSA").run {
                initVerify(publicKey.public)
                update(frame)
                verify(der)
            }
        }).use { gateway ->
            val approval = gateway.beginAuthorization().complete(fixture.permit)
            gateway.open(approval, object : Recipient {
                override fun run(work: Work): CompletableFuture<Outcome> {
                    val filled = fixture.filled(work)
                    val payload = filled.payload()
                    val approval = payload.getJSONArray("audit").getJSONObject(0).getJSONObject("approval")
                    when (forge) {
                        "arbitrary" -> return CompletableFuture.completedFuture(Outcome.auditedFill(work, "done",
                            JSONObject().put("private", "fixture-page-text")))
                        "extra" -> payload.put("private", "fixture-page-text")
                        "signature" -> approval.put("signature_der_base64", base64(sign("different".toByteArray())))
                        "field" -> {
                            val frame = approval.getString("frame_json").replace("\"field\":\"e1\"", "\"field\":\"e2\"")
                            approval.put("frame_json", frame).put("signature_der_base64", base64(sign(frame.toByteArray())))
                        }
                    }
                    return CompletableFuture.completedFuture(when {
                        copy -> Outcome(filled.status(), payload)
                        forge != null -> Outcome.auditedFill(work, filled.status(), payload)
                        else -> filled
                    })
                }
                override fun stopped() = Unit
            }).use { window ->
                opened.set(window)
                installed.countDown()
                check(signed.await(3, TimeUnit.SECONDS)) { "The real gateway did not sign the active receipt" }
                val output = uploaded.poll(if (copy || stop || forge != null) 300 else 3_000, TimeUnit.MILLISECONDS)
                if (copy || stop || forge != null) {
                    check(output == null) { "A copied or stopped receipt drained" }
                    return null
                }
                val sent = checkNotNull(output)
                val payload = JSONObject(sent).getJSONObject("payload")
                check(payload.has("audit")) { "The gateway upload lost its secure-fill audit" }
                val audit = payload.getJSONArray("audit")
                check(audit.length() == 2
                    && audit.getJSONObject(0).getString("event") == "approved_with_passkey"
                    && audit.getJSONObject(1).getString("event") == "code_filled"
                    && (0 until audit.length()).all { audit.getJSONObject(it).getString("performed_at") == now.toString() }) {
                    "The uploaded receipt changed or omitted the precise secure-fill audit markers"
                }
                val name = if (clockConflict) "parked gateway audit after clock conflict"
                    else if (pauseBeforeUpload) "parked gateway audit after clock rollover"
                    else "gateway audit after clock rollover"
                return fixture.wire(name, sent.toByteArray(Charsets.UTF_8))
            }
        }
    }

    private fun sha256(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data).toHexString()
    private fun base64(data: ByteArray) = Base64.getEncoder().encodeToString(data)
    private fun sign(data: ByteArray) = Signature.getInstance("SHA256withECDSA").run {
        initSign(publicKey.private)
        update(data)
        sign()
    }
}
