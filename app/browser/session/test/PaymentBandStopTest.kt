package io.github.mymayankyadav.lemma.browser.session

import io.github.mymayankyadav.lemma.gateway.CommandGateway.Mode
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Permit
import io.github.mymayankyadav.lemma.gateway.OwnerIntentFence
import org.lemma.browser.agent.payment.PaymentHandover
import org.lemma.browser.agent.payment.PaymentNotice
import org.lemma.browser.agent.payment.PaymentStatus
import java.io.IOException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.BooleanSupplier

internal class PaymentBandRunner(private val onStop: () -> Unit) {
    var driving = false
        private set
    val state get() = driving

    fun giveBack(): Boolean {
        if (driving) return false
        driving = true
        return true
    }

    fun park() { driving = false }

    fun stop() = onStop()
}

internal class PaymentBandCheckoutFixture(
    events: MutableList<String>,
    audit: CompletableFuture<Unit> = CompletableFuture.completedFuture(Unit),
    private val onRevoke: () -> Unit = {},
) {
    class Document(var handedBack: Boolean = false)
    class Tab(val document: Document = Document())
    class Checkout(val tab: Tab, val notice: PaymentNotice)

    val tab = Tab()
    var checkout: Checkout? = Checkout(tab, PaymentNotice(audit, PaymentHandover { events.add(it.wireValue) }))
    var prompt: Any? = Any()
    val publishedStatus get() = PaymentStatus.YOUR_TURN.takeIf { checkout?.notice?.published == true }

    fun publish(isCurrent: () -> Boolean) {
        checkNotNull(checkout).notice.publish({ prompt != null && isCurrent() }) {}
    }

    fun revokeTouch() = onRevoke()
    fun updateMode() = Unit
}

internal class PaymentBandStopFixture(
    val hostStopRequest: (() -> Unit)?,
    val runner: PaymentBandRunner,
    val hostPaymentCurrent: () -> Boolean = { true },
) {
    class Scheduler {
        fun nowMillis() = 0L
    }

    var payment: PaymentBandCheckoutFixture? = null
    var hostPaused = true
    val closed = false
    val started = true
    val endAt = 60_000L
    val scheduler = Scheduler()
    val hasOwnerPayment get() = payment?.prompt != null && hostPaymentCurrent()
    var paintedDriving = false
        private set

    fun updatePaymentWindow() = Unit
    fun renderState(driving: Boolean) { paintedDriving = driving }
}

internal class PaymentBandProof(current: () -> Boolean = { true }) : AutoCloseable, BooleanSupplier {
    private val available = AtomicBoolean(true)
    private val monitor = OwnerPaymentStopMonitor({
        if (!available.get()) throw IOException("Core policy temporarily unavailable")
        true
    }, current, ::elapsed)

    fun fail() { available.set(false) }
    fun recover() { available.set(true) }
    override fun getAsBoolean() = monitor.asBoolean
    override fun close() = monitor.close()
}

internal class PaymentBandBinding(val connection: Any, val permit: Permit, private val intent: BooleanSupplier) {
    fun current() = intent.asBoolean
}

/** Replaces only the Activity, port and Core I/O dependencies of the installed host callback. */
internal class PaymentBandHostFixture(initial: PaymentBandBinding) : AutoCloseable {
    val closed = false
    var paymentBinding: PaymentBandBinding? = initial
    var selectedBinding: PaymentBandBinding? = initial
    var ports: PaymentBandBinding? = initial
    var proof = PaymentBandProof(initial::current)
        private set
    var paymentWatch: PaymentBandProof? = proof
    val seat = PaymentBandStopFixture(null, PaymentBandRunner { error("Give back must keep the seat") },
        { paymentWatch?.asBoolean == true })

    fun currentBinding() = selectedBinding?.takeIf { it.current() }
    fun openPorts(binding: PaymentBandBinding) = binding
    fun closePorts() { ports = null }

    fun watchPayments(binding: PaymentBandBinding): PaymentBandProof {
        check(seat.payment?.prompt == null && paymentWatch?.asBoolean == false) {
            "A new payment proof was installed before the previous checkout retired"
        }
        proof = PaymentBandProof(binding::current)
        return proof
    }

    override fun close() { paymentWatch?.close() }
}

object PaymentBandStopTest {
    @JvmStatic fun main(args: Array<String>) {
        cancelsPublishedCheckoutAfterProofFails()
        stopsHostEvenIfCancellationFails()
        stopsStandaloneSeatAfterCancellation()
        stopsUnpublishedCheckoutWithoutAReceipt()
        twoFreshGiveBacksRetireOldCheckout()
        println("PaymentBandStopTest passed")
    }

    private fun cancelsPublishedCheckoutAfterProofFails() {
        PaymentBandProof().use { proof ->
            val events = mutableListOf<String>()
            val seat = PaymentBandStopFixture({ events += "account stop" },
                PaymentBandRunner { error("The installed band must call the account-wide Stop") },
                proof::getAsBoolean)
            awaitProof(proof, true)
            val checkout = PaymentBandCheckoutFixture(events)
            seat.payment = checkout
            checkout.publish(proof::getAsBoolean)
            check(events == listOf("your_turn_payment"))
            proof.fail()
            awaitProof(proof, false)

            seat.stopFromOwner()
            check(events == listOf("your_turn_payment", "you cancelled", "account stop")) { events }
            check(checkout.prompt == null && checkout.tab.document.handedBack)
            seat.stopFromOwner()
            check(events.count { it == "you cancelled" } == 1)
        }
    }

    private fun stopsHostEvenIfCancellationFails() {
        val failure = IllegalStateException("Payment audit unavailable")
        var stopped = false
        val seat = PaymentBandStopFixture({ stopped = true }, PaymentBandRunner { error("Unexpected local Stop") })
        seat.payment = PaymentBandCheckoutFixture(mutableListOf(), onRevoke = { throw failure })
        check(runCatching(seat::stopFromOwner).exceptionOrNull() === failure && stopped)
    }

    private fun stopsStandaloneSeatAfterCancellation() {
        val events = mutableListOf<String>()
        val checkout = PaymentBandCheckoutFixture(events)
        val seat = PaymentBandStopFixture(null, PaymentBandRunner { events += "local stop" })
        seat.payment = checkout
        checkout.publish { true }
        seat.stopFromOwner()
        check(events == listOf("your_turn_payment", "you cancelled", "local stop"))
    }

    private fun stopsUnpublishedCheckoutWithoutAReceipt() {
        val audit = CompletableFuture<Unit>()
        val events = mutableListOf<String>()
        val checkout = PaymentBandCheckoutFixture(events, audit)
        val seat = PaymentBandStopFixture({ events += "account stop" }, PaymentBandRunner { error("Unexpected local Stop") })
        seat.payment = checkout
        checkout.publish { true }
        check(checkout.publishedStatus == null)
        seat.stopFromOwner()
        audit.complete(Unit)
        check(events == listOf("account stop")) { events }
    }

    private fun twoFreshGiveBacksRetireOldCheckout() {
        val intent = OwnerIntentFence()
        val events = mutableListOf<String>()
        val connection = Any()
        val permit = Permit(Mode.DRIVE, UUID.randomUUID(), null, null, 7, Instant.now().plusSeconds(900))
        PaymentBandHostFixture(PaymentBandBinding(connection, permit, intent.capture())).use { host ->
            val seat = host.seat
            val retained = RetainedSessionSeat(host, {
                it.seat.hostPaused = true
                it.seat.runner.park()
            }, {})
            repeat(2) {
                val retiring = host.proof
                awaitProof(retiring, true)
                val checkout = PaymentBandCheckoutFixture(events)
                seat.payment = checkout
                checkout.publish(retiring::getAsBoolean)
                retained.pause()
                val atHandoff = events.toList()
                retiring.fail()
                awaitProof(retiring, false)
                retiring.recover()
                check(!seat.resumeToDrive() && !seat.runner.driving) { "A direct Give back bypassed retired authority" }
                check(!host.resumeRetainedPage()) { "The same AF1 binding reopened the parked checkout" }
                host.selectedBinding = PaymentBandBinding(Any(), permit, intent.capture())
                check(!host.resumeRetainedPage()) { "A different phone connection reopened the retained page" }
                val otherPermit = Permit(Mode.DRIVE, UUID.randomUUID(), null, null, permit.epoch(), permit.ends())
                host.selectedBinding = PaymentBandBinding(connection, otherPermit, intent.capture())
                check(!host.resumeRetainedPage()) { "A different Core session reopened the retained page" }
                check(events == atHandoff && checkout.prompt != null && !retiring.asBoolean)

                val expiredIntent = OwnerIntentFence()
                val stoppedIntent = expiredIntent.capture()
                expiredIntent.revoke()
                val denied = retained.resume(stoppedIntent::getAsBoolean, { error("An ended owner request read the guard") },
                    PaymentBandHostFixture::resumeRetainedPage)
                check(denied.isCompletedExceptionally && checkout.prompt != null && events == atHandoff)

                val freshIntent = intent.capture()
                val fresh = PaymentBandBinding(connection, permit, freshIntent)
                host.selectedBinding = fresh
                val guardReady = CompletableFuture<Unit>()
                val resumed = retained.resume(freshIntent::getAsBoolean, { guardReady }, PaymentBandHostFixture::resumeRetainedPage)
                check(!resumed.isDone && checkout.prompt != null && events == atHandoff)
                guardReady.complete(Unit)
                resumed.join()
                check(seat.runner.driving && seat.paintedDriving && !seat.hostPaused)
                check(host.paymentBinding === fresh && host.ports === fresh && host.proof !== retiring)
                check(events == atHandoff + "you finished" && checkout.tab.document.handedBack)
                awaitProof(host.proof, true)
                check(!retiring.asBoolean && checkout.prompt == null)
                check(!seat.resumeFromHost() && events == atHandoff + "you finished")
            }
            check(events == listOf("your_turn_payment", "you finished", "your_turn_payment", "you finished"))
            retained.close()
        }
    }

    private fun awaitProof(proof: PaymentBandProof, current: Boolean) {
        val deadline = elapsed() + 4_000
        while (proof.asBoolean != current && elapsed() < deadline) Thread.sleep(10)
        check(proof.asBoolean == current) { "The parked checkout proof did not reach $current" }
    }
}

private fun elapsed() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())
