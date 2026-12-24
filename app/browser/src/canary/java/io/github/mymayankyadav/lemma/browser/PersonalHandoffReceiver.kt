package io.github.mymayankyadav.lemma.browser

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import io.github.mymayankyadav.lemma.browser.PersonalHandoffPayload.SOURCE
import io.github.mymayankyadav.lemma.browser.PersonalHandoffPayload.TICKET
import org.lemma.browser.shell.PrivateTabsActivity
import org.lemma.browser.shell.omnibox.BrowserChromePreferences
import org.lemma.browser.shell.profiles.PersonalHandoff

/** Only this non-exported Activity can consume the private process's one-use Binder. */
class PersonalHandoffReceiver : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        forward(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        forward(intent)
    }

    private fun forward(launch: Intent) {
        try {
            val now = SystemClock.elapsedRealtime()
            if (!accepts(this) || !isSourceRequest(launch)) {
                rejected()
                return
            }
            // Keep only the opaque source request. The Kit checks its original deadline
            // when the foreground shell performs READ, even after a slow cold start.
            val transfer = PersonalOpen(now, { PersonalHandoff.receiveRequest(launch) }) { request, selected ->
                request?.complete(selected)
            }
            // Reuse the single Personal task. It is exported, so pass only the identity
            // of an in-process Binder. An arbitrary caller cannot supply its own URL.
            val key = Binder()
            pending[key] = transfer
            Handler(Looper.getMainLooper()).postDelayed({
                pending.remove(key)
                transfer.cancel()
            }, PersonalOpen.TIMEOUT)
            try {
                val request = Intent(this, BrowserActivity::class.java).setAction(PersonalHandoff.ACTION)
                    .putExtras(Bundle().apply { putBinder(TICKET.key, key) })
                val oneWindow = PersonalHandoff.oneWindowFlags(this, ComponentName(this, BrowserActivity::class.java))
                // With one window for both profiles this is a change inside the browser, so nothing moves.
                BrowserEntry.start(this, BrowserRequest.keep(this, request, false).addFlags(oneWindow ?: 0))
            } catch (_: RuntimeException) {
                pending.remove(key)
                transfer.cancel()
                rejected()
            }
        } finally {
            finish()
        }
    }

    companion object {
        private val pending = mutableMapOf<Binder, PersonalOpen<PersonalHandoff.ReceivedPersonalOpen>>()

        internal fun component(activity: Activity) = ComponentName(activity, PersonalHandoffReceiver::class.java)

        internal fun enabled(activity: Activity) = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            BrowserChromePreferences(activity).privateByDefault

        /** A54: also from a Private window that is still open in this browser after its setting was turned off. */
        internal fun accepts(activity: Activity) = enabled(activity) || Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            PersonalHandoff.oneWindowFlags(activity, ComponentName(activity, BrowserActivity::class.java)) != null

        internal fun openPrivate(activity: Activity, url: String) {
            PrivateTabsActivity.open(activity, url, personalHost = component(activity))
        }

        private fun onlyBinder(intent: Intent, payload: PersonalHandoffPayload): IBinder? = runCatching {
            if (intent.action != PersonalHandoff.ACTION || intent.data != null || intent.type != null ||
                intent.clipData != null || intent.selector != null) return@runCatching null
            val extras = intent.extras ?: return@runCatching null
            if (!payload.accepts(extras.keySet())) return@runCatching null
            extras.getBinder(payload.key)
        }.getOrNull()

        internal fun isSourceRequest(intent: Intent): Boolean = onlyBinder(intent, SOURCE) != null

        internal fun take(intent: Intent): PersonalOpen<PersonalHandoff.ReceivedPersonalOpen>? {
            val key = onlyBinder(intent, TICKET) as? Binder
            val transfer = key?.let(pending::remove)
            if (transfer == null || !transfer.valid(SystemClock.elapsedRealtime())) {
                transfer?.cancel()
                rejected()
                return null
            }
            return transfer
        }

        internal fun rejected() { Log.w("LemmaBrowser", "OPEN_PERSONAL") }
    }
}
