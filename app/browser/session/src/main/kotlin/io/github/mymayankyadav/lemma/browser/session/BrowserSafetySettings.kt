package io.github.mymayankyadav.lemma.browser.session

import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Live OS-L28 switches. Missing settings and stale/failed reads withdraw fill authority. */
class BrowserSafetySettings(
    private val context: Context,
    private val binding: BrowserSecureFillBinding,
    private val onChanged: () -> Unit,
) : AutoCloseable {
    private data class Snapshot(val policy: BrowserSafetyPolicy, val received: Long)
    private val worker = Executors.newSingleThreadScheduledExecutor { action ->
        Thread(action, "lemma-browser-safety").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())
    private val state = AtomicReference(Snapshot(BrowserSafetyPolicy.denied(), 0))
    @Volatile private var closed = false

    init {
        if (binding.current() && featureEnabled(context)) worker.scheduleWithFixedDelay(::refresh, 0, 1, TimeUnit.SECONDS)
    }

    fun allowsCode(origin: String): Boolean = current()?.allowsCode(origin) == true
    fun allowsPassword(origin: String): Boolean = current()?.allowsPassword(origin) == true
    fun allowsPasskey(origin: String, action: String): Boolean = current()?.allowsPasskey(origin, action) == true

    private fun current(): BrowserSafetyPolicy? {
        val value = state.get()
        return value.policy.takeIf { !closed && binding.current() && featureEnabled(context) &&
            value.received > 0 && SystemClock.elapsedRealtime() - value.received in 0 until FRESHNESS_MS }
    }

    private fun refresh() {
        if (closed) return
        val next = try {
            check(binding.current() && featureEnabled(context))
            val policy = BrowserSafetyPolicy.parse(binding.gateway.rules(binding.connection).policy(),
                binding.permit.session(), binding.connection.defaultsRevision())
            check(binding.current() && !closed)
            Snapshot(policy, SystemClock.elapsedRealtime())
        } catch (_: Exception) { Snapshot(BrowserSafetyPolicy.denied(), 0) }
        val previous = state.getAndSet(next)
        if (previous.policy.revision() != next.policy.revision() || next.received == 0L) {
            main.post { if (!closed) onChanged() }
        }
    }

    override fun close() {
        closed = true
        state.set(Snapshot(BrowserSafetyPolicy.denied(), 0))
        worker.shutdownNow()
    }

    companion object {
        private const val FRESHNESS_MS = 2_000L
        const val FEATURE_METADATA = "io.github.mymayankyadav.lemma.browser.SECURE_FILL_ENABLED"

        /** An explicit build/Owner opt-in; external intents and page content cannot turn it on. */
        @JvmStatic
        fun featureEnabled(context: Context): Boolean = try {
            context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA)
                .metaData?.getBoolean(FEATURE_METADATA, false) == true
        } catch (_: Exception) { false }
    }
}
