package io.github.mymayankyadav.lemma.browser.securefill

import android.app.Activity
import android.app.Application
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcelable
import android.os.PowerManager
import android.os.SystemClock
import android.view.View
import com.google.android.gms.auth.api.phone.SmsRetriever
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** One owner-consented SMS for the current supervised step. All Android work runs on main. */
class SmsCodeSource(private val owner: Activity) : AutoCloseable {
    class Code internal constructor(val sender: String, val arrivedAtMillis: Long, digits: CharArray) : AutoCloseable {
        private val value = AtomicReference<CharArray?>(digits)

        fun takeDigits(): CharArray? = value.getAndSet(null)

        override fun close() { value.getAndSet(null)?.fill('\u0000') }
    }

    private class Attempt(val generation: Long, val mayProceed: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + WAIT_MS
        val result = CompletableFuture<Code?>()
        val retired = AtomicBoolean()
        val code = AtomicReference<Code?>()
        var smsReceiver: BroadcastReceiver? = null
        var screenReceiver: BroadcastReceiver? = null
        var lifecycle: Application.ActivityLifecycleCallbacks? = null
        var timeout: Runnable? = null
        var focusCheck: Runnable? = null
        var prompt: SmsConsentActivity.Launch? = null
        var listening = false

        fun retire() {
            retired.set(true)
            code.getAndSet(null)?.close()
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val generation = AtomicLong()
    private val closed = AtomicBoolean()
    private var active: Attempt? = null

    @JvmOverloads
    fun request(finished: CompletionStage<*>, mayProceed: () -> Boolean = { true }): CompletionStage<Code?> {
        val attempt = Attempt(generation.get(), mayProceed)
        finished.whenComplete { _, _ ->
            attempt.retire()
            onMain { complete(attempt) }
        }
        attempt.result.whenComplete { _, _ ->
            if (attempt.result.isCancelled) {
                attempt.retire()
                onMain { complete(attempt) }
            }
        }
        onMain { start(attempt) }
        return attempt.result
    }

    fun trustedPromptHasFocus(): Boolean = Looper.myLooper() == main.looper &&
        active?.prompt?.hasFocus(owner) == true

    fun cancel() {
        generation.incrementAndGet()
        onMain { active?.takeIf { it.generation != generation.get() }?.let { complete(it) } }
    }

    override fun close() {
        closed.set(true)
        cancel()
    }

    private fun start(attempt: Attempt) {
        if (active != null || !current(attempt) || !owner.hasWindowFocus()) {
            complete(attempt)
            return
        }
        active = attempt
        try {
            observeOwner(attempt)
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) { received(attempt, intent) }
            }
            val filter = IntentFilter(SmsRetriever.SMS_RETRIEVED_ACTION)
            if (Build.VERSION.SDK_INT >= 33) {
                owner.registerReceiver(receiver, filter, SmsRetriever.SEND_PERMISSION, main, Context.RECEIVER_EXPORTED)
            } else {
                owner.registerReceiver(receiver, filter, SmsRetriever.SEND_PERMISSION, main)
            }
            attempt.smsReceiver = receiver
            val timeout = Runnable { complete(attempt) }
            attempt.timeout = timeout
            main.postDelayed(timeout, (attempt.deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0))
            SmsRetriever.getClient(owner.applicationContext).startSmsUserConsent(null).addOnCompleteListener { task ->
                if (active === attempt) {
                    if (!task.isSuccessful) complete(attempt)
                    else attempt.listening = true
                }
            }
        } catch (_: RuntimeException) {
            complete(attempt)
        }
    }

    private fun observeOwner(attempt: Attempt) {
        val screen = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (Intent.ACTION_SCREEN_OFF == intent.action) complete(attempt)
            }
        }
        val off = IntentFilter(Intent.ACTION_SCREEN_OFF)
        if (Build.VERSION.SDK_INT >= 33) owner.registerReceiver(screen, off, Context.RECEIVER_NOT_EXPORTED)
        else owner.registerReceiver(screen, off)
        attempt.screenReceiver = screen

        val lifecycle = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStopped(activity: Activity) { if (activity === owner) complete(attempt) }
            override fun onActivityDestroyed(activity: Activity) { if (activity === owner) complete(attempt) }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        }
        owner.application.registerActivityLifecycleCallbacks(lifecycle)
        attempt.lifecycle = lifecycle
    }

    private fun received(attempt: Attempt, intent: Intent) {
        if (active !== attempt || !attempt.listening || intent.action != SmsRetriever.SMS_RETRIEVED_ACTION) return
        try {
            val status = parcelable(intent, SmsRetriever.EXTRA_STATUS, Status::class.java)
            if (status?.statusCode != CommonStatusCodes.SUCCESS || !current(attempt) || !owner.hasWindowFocus()) {
                complete(attempt)
                return
            }
            val prompt = parcelable(intent, SmsRetriever.EXTRA_CONSENT_INTENT, Intent::class.java)
            val component = prompt?.component ?: prompt?.setPackage(PLAY_SERVICES)?.resolveActivity(owner.packageManager)
            if (prompt == null || component == null || component.packageName != PLAY_SERVICES) {
                complete(attempt)
                return
            }
            val sender = intent.getStringExtra(SMS_ORIGINATING_ADDRESS) ?: prompt.getStringExtra(SMS_ORIGINATING_ADDRESS)
            val arrivedAt = System.currentTimeMillis()
            prompt.component = component
            prompt.flags = prompt.flags and SEPARATE_TASK_FLAGS.inv()
            unregisterSms(attempt)
            val launch = SmsConsentActivity.Launch(owner.taskId, prompt, component,
                { active === attempt && current(attempt) },
                { resultCode, data -> accept(attempt, sender, arrivedAt, resultCode, data) })
            attempt.prompt = launch
            if (!launch.show(owner)) complete(attempt)
        } catch (_: RuntimeException) {
            complete(attempt)
        }
    }

    private fun accept(attempt: Attempt, sender: String?, arrivedAt: Long, resultCode: Int, data: Intent?) {
        val code = if (active === attempt && current(attempt) && resultCode == Activity.RESULT_OK && data != null) {
            try {
                extract(sender, arrivedAt, data)
            } catch (_: RuntimeException) {
                null
            }
        } else null
        if (code == null) complete(attempt)
        else {
            attempt.code.set(code)
            deliverInForeground(attempt)
        }
    }

    private fun deliverInForeground(attempt: Attempt) {
        if (active !== attempt || !current(attempt)) {
            complete(attempt)
        } else if (owner.hasWindowFocus()) {
            complete(attempt, deliver = true)
        } else if (SystemClock.elapsedRealtime() >= (attempt.prompt?.returnDeadline ?: 0L)) {
            complete(attempt)
        } else {
            val check = Runnable { deliverInForeground(attempt) }
            attempt.focusCheck = check
            main.postDelayed(check, 25)
        }
    }

    private fun extract(sender: String?, arrivedAt: Long, data: Intent): Code? {
        val resultSender = data.getStringExtra(SMS_ORIGINATING_ADDRESS)
        val originatingAddress = sender ?: resultSender ?: return null
        if (resultSender != null && resultSender != originatingAddress || originatingAddress.length !in 1..80 ||
            originatingAddress.isBlank() || originatingAddress.any { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }
        ) return null
        val message = data.getStringExtra(SmsRetriever.EXTRA_SMS_MESSAGE)
        data.removeExtra(SmsRetriever.EXTRA_SMS_MESSAGE)
        val digits = SmsCodeExtractor.extract(message) ?: return null
        if ((0..originatingAddress.length - digits.size).any { start ->
                digits.indices.all { originatingAddress[start + it] == digits[it] }
            }) {
            digits.fill('\u0000')
            return null
        }
        return Code(originatingAddress, arrivedAt, digits)
    }

    private fun current(attempt: Attempt): Boolean {
        if (closed.get() || attempt.retired.get() || generation.get() != attempt.generation ||
            SystemClock.elapsedRealtime() >= attempt.deadline || owner.isFinishing || owner.isDestroyed ||
            owner.isInPictureInPictureMode || owner.window?.decorView?.windowVisibility != View.VISIBLE
        ) return false
        val keyguard = owner.getSystemService(KeyguardManager::class.java) ?: return false
        val power = owner.getSystemService(PowerManager::class.java) ?: return false
        return power.isInteractive && !keyguard.isDeviceLocked && !keyguard.isKeyguardLocked &&
            runCatching(attempt.mayProceed).getOrDefault(false)
    }

    private fun complete(attempt: Attempt, deliver: Boolean = false) {
        if (active === attempt) {
            active = null
            attempt.timeout?.let(main::removeCallbacks)
            attempt.focusCheck?.let(main::removeCallbacks)
            unregisterSms(attempt)
            attempt.screenReceiver?.let { runCatching { owner.unregisterReceiver(it) } }
            attempt.lifecycle?.let(owner.application::unregisterActivityLifecycleCallbacks)
            attempt.prompt?.cancel()
            attempt.timeout = null
            attempt.focusCheck = null
            attempt.screenReceiver = null
            attempt.lifecycle = null
            attempt.prompt = null
        }
        val code = if (deliver && current(attempt) && owner.hasWindowFocus()) attempt.code.get() else null
        if (code == null || !attempt.result.complete(code)) {
            attempt.retire()
            attempt.result.complete(null)
        }
    }

    private fun unregisterSms(attempt: Attempt) {
        attempt.listening = false
        attempt.smsReceiver?.let { runCatching { owner.unregisterReceiver(it) } }
        attempt.smsReceiver = null
    }

    private fun onMain(run: () -> Unit) {
        if (Looper.myLooper() == main.looper) run() else main.post { run() }
    }

    private fun <T : Parcelable> parcelable(intent: Intent, key: String, type: Class<T>): T? {
        if (Build.VERSION.SDK_INT >= 33) return intent.getParcelableExtra(key, type)
        @Suppress("DEPRECATION")
        return intent.getParcelableExtra<Parcelable>(key)?.takeIf(type::isInstance)?.let(type::cast)
    }

    private companion object {
        const val PLAY_SERVICES = "com.google.android.gms"
        // SmsRetriever.EXTRA_SMS_ORIGINATING_ADDRESS is the Play services wire key.
        const val SMS_ORIGINATING_ADDRESS = "com.google.android.gms.auth.api.phone.EXTRA_SMS_ORIGINATING_ADDRESS"
        const val WAIT_MS = 5 * 60_000L
        val SEPARATE_TASK_FLAGS = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
            Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_FORWARD_RESULT or Intent.FLAG_ACTIVITY_NO_HISTORY
    }
}
