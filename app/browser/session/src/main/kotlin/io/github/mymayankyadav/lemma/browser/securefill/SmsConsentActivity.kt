package io.github.mymayankyadav.lemma.browser.securefill

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import java.util.UUID

/** Owns the result from Google Play services and can dismiss that exact prompt on cancellation. */
internal class SmsConsentActivity : Activity() {
    private var launch: Launch? = null
    private var promptStarted = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val token = intent.getStringExtra(EXTRA_LAUNCH)
        intent.removeExtra(EXTRA_LAUNCH)
        val started = pending?.takeIf { it.token == token && it.taskId == taskId && state == null }
        if (started == null) {
            finish()
            return
        }
        pending = null
        launch = started
        started.relay = this
        val prompt = started.takePrompt()
        if (prompt == null || !started.current()) {
            cancelPrompt()
            return
        }
        try {
            promptStarted = true
            @Suppress("DEPRECATION")
            startActivityForResult(prompt, CONSENT_REQUEST)
        } catch (_: RuntimeException) {
            cancelPrompt()
        }
    }

    @Deprecated("The Activity owns the platform consent result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != CONSENT_REQUEST) return
        val started = launch ?: return
        launch = null
        promptStarted = false
        started.relay = null
        if (resultCode == RESULT_OK) started.returnDeadline = SystemClock.elapsedRealtime() + RETURN_MS
        finish()
        started.result(resultCode, data)
    }

    override fun onStop() {
        cancelPrompt()
        super.onStop()
    }

    override fun onDestroy() {
        cancelPrompt()
        super.onDestroy()
    }

    private fun cancelPrompt() {
        val started = launch ?: return
        started.cancel()
        started.result(RESULT_CANCELED, null)
    }

    private fun dismiss() {
        launch = null
        if (promptStarted) {
            promptStarted = false
            runCatching { finishActivity(CONSENT_REQUEST) }
        }
        finish()
    }

    internal class Launch(
        val taskId: Int,
        private var prompt: Intent?,
        private val promptComponent: ComponentName,
        val current: () -> Boolean,
        val result: (Int, Intent?) -> Unit,
    ) {
        val token: String = UUID.randomUUID().toString()
        var relay: SmsConsentActivity? = null
        var returnDeadline = 0L

        fun show(owner: Activity): Boolean {
            if (pending != null) return false
            pending = this
            return try {
                owner.startActivity(Intent(owner, SmsConsentActivity::class.java).putExtra(EXTRA_LAUNCH, token))
                true
            } catch (_: RuntimeException) {
                cancel()
                false
            }
        }

        fun takePrompt(): Intent? = prompt.also { prompt = null }

        fun hasFocus(owner: Activity): Boolean {
            val returning = SystemClock.elapsedRealtime() < returnDeadline
            if (pending !== this && relay == null && !returning) return false
            if (!current()) return false
            val top = runCatching { SmsConsentTask.topActivity(owner) }.getOrNull()
            return top == ComponentName(owner, SmsConsentActivity::class.java) || relay != null && top == promptComponent ||
                returning && top == owner.componentName
        }

        fun cancel() {
            if (pending === this) pending = null
            prompt = null
            returnDeadline = 0L
            val currentRelay = relay
            relay = null
            currentRelay?.dismiss()
        }
    }

    companion object {
        private const val EXTRA_LAUNCH = "io.github.mymayankyadav.lemma.browser.securefill.SMS_CONSENT_LAUNCH"
        private const val CONSENT_REQUEST = 1
        private const val RETURN_MS = 1_000L

        // Main-thread only and consumed by the relay's first onCreate. Process recreation drops it.
        private var pending: Launch? = null
    }
}
