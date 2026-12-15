package io.github.mymayankyadav.lemma.browser

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import org.lemma.browser.shell.PrivateTabsActivity
import org.lemma.browser.shell.omnibox.BrowserChromePreferences
import org.lemma.browser.shell.profiles.PersonalHandoff
import org.lemma.browser.shell.profiles.TabTransferOrigin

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
            val request = if (enabled(this)) runCatching { PersonalHandoff.receiveRequest(launch) }.getOrNull() else null
            if (request == null) {
                rejected()
                return
            }
            val transfer = PersonalOpen(request.url, request.origin, now, request::complete)
            // Reuse the single Personal task. It is exported, so pass only the identity
            // of an in-process Binder. An arbitrary caller cannot supply its own URL.
            val key = Binder()
            pending[key] = transfer
            Handler(Looper.getMainLooper()).postDelayed({
                pending.remove(key)
                transfer.cancel()
            }, PersonalOpen.TIMEOUT)
            try {
                startActivity(Intent(this, BrowserActivity::class.java).setAction(PersonalHandoff.ACTION)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtras(Bundle().apply { putBinder(TICKET, key) }))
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
        private const val TICKET = "io.github.mymayankyadav.lemma.browser.PERSONAL_TICKET"
        private val pending = mutableMapOf<Binder, PersonalOpen<TabTransferOrigin>>()

        internal fun component(activity: Activity) = ComponentName(activity, PersonalHandoffReceiver::class.java)

        internal fun enabled(activity: Activity) = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            BrowserChromePreferences(activity).privateByDefault

        internal fun openPrivate(activity: Activity, url: String) {
            PrivateTabsActivity.open(activity, url, personalHost = component(activity))
        }

        internal fun take(intent: Intent): PersonalOpen<TabTransferOrigin>? {
            val key = runCatching {
                if (intent.action != PersonalHandoff.ACTION || intent.data != null || intent.clipData != null ||
                    intent.selector != null || intent.extras?.keySet() != setOf(TICKET)) return@runCatching null
                intent.extras?.getBinder(TICKET) as? Binder
            }.getOrNull()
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
