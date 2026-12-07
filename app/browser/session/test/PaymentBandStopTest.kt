package io.github.mymayankyadav.lemma.browser.session

import org.lemma.browser.agent.payment.PaymentHandover
import org.lemma.browser.agent.payment.PaymentNotice
import org.lemma.browser.agent.payment.PaymentStatus
import java.util.concurrent.CompletableFuture

internal fun interface SeatStop {
    fun stop()
}

internal class PaymentBandStopFixture(
    val cancelPaymentFromOwner: () -> Unit,
    val hostStopRequest: (() -> Unit)?,
    val runner: SeatStop,
)

object PaymentBandStopTest {
    @JvmStatic fun main(args: Array<String>) {
        cancelsPublishedCheckoutBeforeStoppingHost()
        stopsHostEvenIfCancellationFails()
        stopsStandaloneSeatAfterCancellation()
        println("PaymentBandStopTest passed")
    }

    private fun cancelsPublishedCheckoutBeforeStoppingHost() {
        val events = mutableListOf<String>()
        var authorized = true
        val notice = PaymentNotice(CompletableFuture.completedFuture(Unit), PaymentHandover { events.add(it.wireValue) })
        notice.publish({ authorized }) {}
        check(notice.published)

        val seat = PaymentBandStopFixture(
            cancelPaymentFromOwner = { if (authorized) notice.resolve(PaymentStatus.CANCELLED) },
            hostStopRequest = {
                authorized = false
                events.add("account stop")
            },
            runner = { error("The installed band must call the account-wide Stop") },
        )
        seat.stopFromOwner()
        check(!authorized && events == listOf("your_turn_payment", "you cancelled", "account stop")) { events }
    }

    private fun stopsHostEvenIfCancellationFails() {
        val failure = IllegalStateException("Payment audit unavailable")
        var stopped = false
        val seat = PaymentBandStopFixture({ throw failure }, { stopped = true }, { error("Unexpected local Stop") })
        check(runCatching(seat::stopFromOwner).exceptionOrNull() === failure && stopped)
    }

    private fun stopsStandaloneSeatAfterCancellation() {
        var cancelled = false
        var stopped = false
        val seat = PaymentBandStopFixture({ cancelled = true }, null) {
            check(cancelled)
            stopped = true
        }
        seat.stopFromOwner()
        check(stopped)
    }
}
