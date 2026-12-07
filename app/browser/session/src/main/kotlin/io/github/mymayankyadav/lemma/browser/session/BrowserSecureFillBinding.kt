package io.github.mymayankyadav.lemma.browser.session

import android.content.Context
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.Connection
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.BrowserWindow
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Mode
import java.time.Instant
import java.util.WeakHashMap

/** Process-local authority installed by AF1 after an authenticated phone receipt. */
class BrowserSecureFillBinding private constructor(
    val gateway: AndroidLifeGateway,
    val connection: Connection,
    private val window: BrowserWindow,
    val task: String,
    private val enabled: () -> Boolean,
    private val siteAccessObscuresPage: () -> Boolean,
    private val paymentAudit: (String) -> Unit,
) {
    val permit get() = window.approval().permit()
    @Volatile private var revoked = false

    fun current(): Boolean = !revoked && ownerPaymentCurrent() && !siteAccessObscuresPage()

    // Parking withdraws AI ports, but owner handover keeps this original authorization.
    // AuthorizedPermit.current still observes account Stop epochs, local Stop and sign-out.
    fun ownerPaymentCurrent(): Boolean = enabled() && permit.mode() == Mode.DRIVE &&
        Instant.now().isBefore(permit.ends()) && gateway.current(connection) && window.approval().current()

    fun recordPayment(status: String) {
        require(status in setOf("your_turn_payment", "you finished", "you cancelled"))
        paymentAudit(status)
    }

    companion object {
        private val bindings = WeakHashMap<Context, BrowserSecureFillBinding>()

        @JvmStatic
        @Synchronized
        fun current(context: Context): BrowserSecureFillBinding? = bindings[context]?.takeIf { it.current() }

        @Synchronized
        internal fun install(context: Context, prepared: InstalledBrowserGateway.BrowserBinding): BrowserSecureFillBinding {
            bindings.remove(context)?.revoked = true
            return BrowserSecureFillBinding(prepared.gateway, prepared.connection, prepared.window, prepared.setup.task(),
                { BrowserSafetySettings.featureEnabled(context) }, { prepared.policy.siteAccess?.obscuresPage() == true },
                prepared.policy::recordPayment).also { bindings[context] = it }
        }

        @Synchronized
        internal fun clear(context: Context, expected: BrowserSecureFillBinding? = null) {
            val bound = bindings[context] ?: return
            if (expected != null && bound !== expected) return
            bound.revoked = true
            bindings.remove(context)
        }
    }
}
