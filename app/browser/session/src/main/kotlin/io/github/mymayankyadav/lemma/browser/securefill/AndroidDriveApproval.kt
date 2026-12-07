package io.github.mymayankyadav.lemma.browser.securefill

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.app.KeyguardManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.ViewTreeObserver
import android.view.WindowManager
import io.github.mymayankyadav.lemma.browser.session.BrowserSecureFillBinding
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.Connection
import io.github.mymayankyadav.lemma.gateway.CoreAccess
import io.github.mymayankyadav.lemma.gateway.keys.ApprovalEnrollmentRequiredException
import io.github.mymayankyadav.lemma.gateway.keys.ApprovalFrame
import io.github.mymayankyadav.lemma.gateway.keys.ApprovalKeyGateway
import io.github.mymayankyadav.lemma.gateway.keys.ApprovalSigner
import io.github.mymayankyadav.lemma.gateway.keys.BrowserFillApprovalPrompt
import io.github.mymayankyadav.lemma.gateway.keys.DeviceKeyGateway
import org.json.JSONObject
import java.security.KeyFactory
import java.security.PublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.Executors

/** Owns only the in-memory approval handle. A18 owns enrollment, its aliases and per-use authentication. */
internal class AndroidDriveApproval(
    private val activity: Activity,
    private val binding: BrowserSecureFillBinding,
    private val current: () -> Boolean,
) : AutoCloseable {
    private data class Enrollment(
        val registration: ApprovalKeyGateway.Registration,
        val publicKey: PublicKey,
    )

    private class Attempt(val allowed: () -> Boolean) {
        val reply = CompletableFuture<ByteArray?>()
        var native: CompletableFuture<ApprovalSigner.Result>? = null
        var reEnrollment: AlertDialog? = null
        var reEnrollmentFocusUntil = 0L
        var reEnrollmentFocused = false
        var reEnrollmentReturning = false
        var nativeWindowUntil = 0L
        var nativeFocusTaken = false
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "lemma-browser-approval") }
    private val keyguard = activity.getSystemService(KeyguardManager::class.java)
    private val power = activity.getSystemService(PowerManager::class.java)
    @Volatile private var resumed = activity.hasWindowFocus()
    private var pending: Attempt? = null
    private var needsReEnrollment = false
    @Volatile private var closed = false

    private val onWindowFocus = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
        val attempt = pending
        if (focused && attempt?.nativeFocusTaken == true) nativeWindowChanged(attempt, false)
    }

    private val lifecycle = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(owner: Activity) { if (owner === activity) resumed = true }
        override fun onActivityPaused(owner: Activity) { if (owner === activity) leave() }
        override fun onActivityStopped(owner: Activity) { if (owner === activity) leave() }
        override fun onActivityDestroyed(owner: Activity) { if (owner === activity) close() }
        override fun onActivityCreated(owner: Activity, state: Bundle?) = Unit
        override fun onActivityStarted(owner: Activity) = Unit
        override fun onActivitySaveInstanceState(owner: Activity, outState: Bundle) = Unit
    }

    init {
        activity.application.registerActivityLifecycleCallbacks(lifecycle)
        activity.window.decorView.viewTreeObserver.addOnWindowFocusChangeListener(onWindowFocus)
    }

    fun signStep(bytes: ByteArray, allowed: (String, String) -> Boolean): CompletableFuture<ByteArray?> {
        if (!available()) return CompletableFuture.completedFuture(null)
        val checked = runCatching {
            val frame = ApprovalFrame.parse(bytes)
            val summary = JSONObject(frame.signingBytes().toString(Charsets.UTF_8)).getJSONObject("summary")
            check(summary.getString("sessionId") == binding.permit.session().toString())
            Triple(frame, summary.getString("origin"), summary.getString("action"))
        }.getOrNull() ?: return CompletableFuture.completedFuture(null)
        val (frame, origin, action) = checked
        val enabled = { BrowserFillApprovalPrompt.isCurrent(frame) && allowed(origin, action) }
        return sign(null, enabled) { enrollment, attempt ->
            BrowserFillApprovalPrompt.signStep(activity, enrollment.registration, worker, frame, { live(attempt) }) { showing ->
                nativeWindowChanged(attempt, showing)
            }
        }
    }

    fun signFill(frame: SecureFillFrame, finished: CompletionStage<Unit>, enabled: () -> Boolean) =
        sign(finished, { enabled() && System.currentTimeMillis() < frame.expiresAtMillis }) { enrollment, attempt ->
            BrowserFillApprovalPrompt.sign(activity, enrollment.registration, worker, frame.bytes,
                frame.expiresAtMillis, frame.title, frame.site, { live(attempt) }) { showing ->
                nativeWindowChanged(attempt, showing)
            }
        }

    fun enrolledPublicKey(): PublicKey? = enrolled()?.takeIf { available() }?.publicKey

    fun verifies(ownerId: String, phoneId: String, bytes: ByteArray, signature: ByteArray): Boolean {
        val enrollment = enrolled()?.takeIf { available() } ?: return false
        return ownerId == enrollment.registration.accountId().toString() &&
            phoneId == enrollment.registration.deviceId().toString() &&
            signature.size in 8..72 &&
            BrowserFillApprovalPrompt.verifies(enrollment.registration, bytes, signature) &&
            enrolled() === enrollment && available()
    }

    fun trustedPromptHasFocus(): Boolean {
        val attempt = pending?.takeIf(::live) ?: return false
        val now = SystemClock.uptimeMillis()
        val dialog = attempt.reEnrollment
        if (dialog?.window?.decorView?.hasWindowFocus() == true) {
            attempt.reEnrollmentFocused = true
            return true
        }
        if (attempt.reEnrollmentReturning && now < attempt.reEnrollmentFocusUntil) return true
        if (dialog?.isShowing == true && !attempt.reEnrollmentFocused && now < attempt.reEnrollmentFocusUntil) return true
        if (activity.hasWindowFocus() || attempt.nativeWindowUntil == 0L) return false
        if (now < attempt.nativeWindowUntil) attempt.nativeFocusTaken = true
        return attempt.nativeFocusTaken
    }

    private fun nativeWindowChanged(attempt: Attempt, showing: Boolean) {
        if (pending !== attempt) return
        attempt.nativeWindowUntil = if (showing) SystemClock.uptimeMillis() + 1_000 else 0L
        attempt.nativeFocusTaken = false
    }

    private fun sign(
        finished: CompletionStage<Unit>?,
        allowed: () -> Boolean,
        use: (Enrollment, Attempt) -> CompletableFuture<ApprovalSigner.Result>,
    ): CompletableFuture<ByteArray?> {
        check(Looper.myLooper() == Looper.getMainLooper())
        val attempt = Attempt(allowed)
        if (pending != null || !available() || !allowed() || !activity.hasWindowFocus()) {
            return CompletableFuture.completedFuture(null)
        }
        if (finished?.toCompletableFuture()?.isDone == true) return CompletableFuture.completedFuture(null)
        pending = attempt
        attempt.reply.whenComplete { _, _ ->
            if (attempt.reply.isCancelled) main.post { retire(attempt, null) }
        }
        finished?.whenComplete { _, _ ->
            if (Looper.myLooper() == Looper.getMainLooper()) retire(attempt, null)
            else main.post { retire(attempt, null) }
        }
        if (live(attempt)) {
            val enrollment = enrolled()
            when {
                needsReEnrollment -> askToReEnroll(attempt, use)
                enrollment != null -> launch(attempt, enrollment, use)
                else -> enroll(attempt, false, use)
            }
        }
        return attempt.reply
    }

    private fun enroll(
        attempt: Attempt,
        replace: Boolean,
        use: (Enrollment, Attempt) -> CompletableFuture<ApprovalSigner.Result>,
    ) {
        val connection = binding.connection
        val credentials = connection.binding()
        worker.execute {
            val result = runCatching {
                check(!attempt.reply.isDone && binding.current())
                val devices = DeviceKeyGateway.create(activity, CoreAccess.ORIGIN, credentials.key(), true)
                val phone = connection.phone()
                val device = devices.register(phone.owner(), credentials.token(), "Lemma Android")
                check(device.deviceId() == phone.device() && device.deviceKey() == connection.keys().appDeviceKey())
                check(!attempt.reply.isDone && binding.current())
                val gateway = ApprovalKeyGateway(activity, devices, true)
                val registration = if (replace) gateway.reenroll(device, credentials.token())
                    else gateway.enroll(device, credentials.token())
                check(registration.accountId() == phone.owner() && registration.deviceId() == phone.device())
                val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(registration.publicKeySpki()))
                Enrollment(registration, key)
            }
            main.post {
                if (!live(attempt)) {
                    retire(attempt, null)
                } else {
                    val enrollment = result.getOrNull()
                    if (enrollment != null) {
                        needsReEnrollment = false
                        enrollments[binding.connection] = enrollment
                        launch(attempt, enrollment, use)
                    } else if (!replace && result.exceptionOrNull() is ApprovalEnrollmentRequiredException) {
                        invalidateEnrollment()
                        askToReEnroll(attempt, use)
                    } else {
                        retire(attempt, null)
                    }
                }
            }
        }
    }

    private fun launch(
        attempt: Attempt,
        enrollment: Enrollment,
        use: (Enrollment, Attempt) -> CompletableFuture<ApprovalSigner.Result>,
    ) {
        if (!live(attempt) || !activity.hasWindowFocus()) {
            retire(attempt, null)
            return
        }
        val native = runCatching { use(enrollment, attempt) }.getOrNull()
        if (native == null) {
            retire(attempt, null)
            return
        }
        attempt.native = native
        native.whenComplete { result, failure ->
            main.post {
                if (pending === attempt && attempt.native === native) {
                    nativeWindowChanged(attempt, false)
                    val stillUsable = live(attempt) && enrolled() === enrollment && failure == null
                    if (stillUsable && result == ApprovalSigner.Refusal.REENROLLMENT_REQUIRED) invalidateEnrollment()
                    val signed = result as? ApprovalSigner.Signed
                    retire(attempt, signed?.signatureDer()?.takeIf {
                        stillUsable && signed.keyId() == enrollment.registration.keyId()
                    })
                }
            }
        }
    }

    private fun askToReEnroll(
        attempt: Attempt,
        use: (Enrollment, Attempt) -> CompletableFuture<ApprovalSigner.Result>,
    ) {
        if (!live(attempt) || !activity.hasWindowFocus()) {
            retire(attempt, null)
            return
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Set up the browser approval key again")
            .setMessage("Your phone’s lock or biometric enrollment changed. Set up the key again to approve this step.")
            .setPositiveButton("Set up key", null)
            .setNegativeButton("Cancel", null)
            .create()
        attempt.reEnrollment = dialog
        attempt.reEnrollmentFocusUntil = SystemClock.uptimeMillis() + 400
        dialog.setOnDismissListener {
            if (attempt.reEnrollment === dialog) retire(attempt, null)
        }
        try {
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            dialog.show()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
                filterTouchesWhenObscured = true
                setOnClickListener {
                    if (live(attempt) && dialog.window?.decorView?.hasWindowFocus() == true) {
                        attempt.reEnrollment = null
                        attempt.reEnrollmentReturning = true
                        attempt.reEnrollmentFocusUntil = SystemClock.uptimeMillis() + 1_000
                        dialog.dismiss()
                        afterDialog(attempt, use, attempt.reEnrollmentFocusUntil)
                    }
                }
            }
        } catch (_: RuntimeException) {
            retire(attempt, null)
        }
    }

    private fun afterDialog(
        attempt: Attempt,
        use: (Enrollment, Attempt) -> CompletableFuture<ApprovalSigner.Result>,
        deadline: Long,
    ) {
        if (!live(attempt) || SystemClock.uptimeMillis() >= deadline) retire(attempt, null)
        else if (activity.hasWindowFocus()) {
            attempt.reEnrollmentReturning = false
            enroll(attempt, true, use)
        }
        else main.postDelayed({ afterDialog(attempt, use, deadline) }, 20)
    }

    private fun invalidateEnrollment() {
        enrollments.remove(binding.connection)
        needsReEnrollment = true
    }

    private fun available() = Build.VERSION.SDK_INT >= 30 && !closed && resumed && !activity.isFinishing &&
        !activity.isDestroyed && !activity.isInPictureInPictureMode && power?.isInteractive == true &&
        keyguard?.isKeyguardLocked == false && current()

    private fun live(attempt: Attempt) = pending === attempt && !attempt.reply.isDone &&
        available() && attempt.allowed()

    private fun retire(attempt: Attempt, signature: ByteArray?) {
        if (pending !== attempt) return
        pending = null
        attempt.native?.cancel(false)
        runCatching { attempt.reEnrollment?.dismiss() }
        attempt.reply.complete(signature)
    }

    fun cancel() { pending?.let { retire(it, null) } }

    private fun leave() {
        resumed = false
        cancel()
    }

    override fun close() {
        if (closed) return
        closed = true
        cancel()
        activity.application.unregisterActivityLifecycleCallbacks(lifecycle)
        val observer = activity.window.decorView.viewTreeObserver
        if (observer.isAlive) observer.removeOnWindowFocusChangeListener(onWindowFocus)
        worker.shutdownNow()
    }

    private fun enrolled() = enrollments[binding.connection]

    private companion object {
        // Parked seats may discard the prompt host. The authenticated A5 connection still owns its pin.
        val enrollments = Collections.synchronizedMap(WeakHashMap<Connection, Enrollment>())
    }
}
