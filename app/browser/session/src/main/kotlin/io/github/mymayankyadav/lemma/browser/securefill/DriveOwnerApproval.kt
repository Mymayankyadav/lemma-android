package io.github.mymayankyadav.lemma.browser.securefill

import android.app.Activity
import android.os.Build
import io.github.mymayankyadav.lemma.browser.drive.OwnerOperationCard
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway
import io.github.mymayankyadav.lemma.gateway.keys.ApprovalSigner
import io.github.mymayankyadav.lemma.gateway.keys.BrowserFillApprovalPrompt
import io.github.mymayankyadav.lemma.gateway.keys.DriveDeviceSigner
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import org.json.JSONObject

/** Keeps a single verified, local permission until the same foreground Owner can receive it. */
internal class PersonalReadCompletion(private val visible: () -> Boolean) {
    private var deliver: (() -> Unit)? = null

    fun cancel() { deliver = null }

    fun verified(current: () -> Boolean, grant: () -> Unit) {
        deliver = { if (current()) grant() }
        onFocus()
    }

    fun onFocus() {
        val ready = deliver ?: return
        if (!visible()) return
        cancel()
        ready()
    }
}

/** The native prompt can outlive the signer callback while focus returns.
 * This guard carries no signature and never extends the original deadline. */
internal class SignedTaskPrompt(
    private val card: OwnerOperationCard, private val expires: Long, private val current: () -> Boolean,
) {
    fun live(task: String, generation: Int, now: Long = System.currentTimeMillis()): Boolean =
        task == card.task && generation == card.generation && now < expires &&
            now < card.expiresAt.toEpochMilli() && current()
}

/** Same enrolled A18 approval key as AndroidDriveApproval. Never falls back to the device transport key. */
internal class DriveOwnerApproval(
    private val activity: Activity,
    private val gateway: AndroidLifeGateway,
    private val connection: () -> AndroidLifeGateway.Connection,
    private val worker: Executor,
    private val main: Executor,
    private val summary: (OwnerOperationCard) -> String?,
) {
    private var pending: CompletableFuture<ApprovalSigner.Result>? = null
    @Volatile var promptShowing = false
        private set
    private var signedPrompt: SignedTaskPrompt? = null
    @Volatile private var epoch = 0L
    private var preparing = false

    fun authenticating(task: String, generation: Int): Boolean =
        promptShowing && signedPrompt?.live(task, generation) == true

    fun cancel() {
        epoch++
        preparing = false
        pending?.cancel(false)
        pending = null
        signedPrompt = null
        promptShowing = false
    }

    /** A local B52 challenge. This has no Core statement or transport signature. */
    fun verifyPersonalRead(site: String, allowed: () -> Boolean, verified: () -> Unit) {
        if (Build.VERSION.SDK_INT < 30 || pending != null || preparing || !allowed() || !activity.hasWindowFocus()) return
        val start = epoch
        val expires = System.currentTimeMillis() + 60_000
        val challenge = ("a38.local-read\u0000" + site + "\u0000" + UUID.randomUUID()).toByteArray()
        fun current() = start == epoch && allowed() && System.currentTimeMillis() < expires
        preparing = true
        worker.execute {
            val registration = runCatching {
                check(current())
                val account = connection()
                gateway.registerDriveApprovalKey(account, false, ::current).also {
                    check(it.accountId() == account.phone().owner() && it.deviceId() == account.phone().device())
                }
            }.getOrNull()
            main.execute begin@{
                if (start != epoch) return@begin
                preparing = false
                if (registration == null || !current() || !activity.hasWindowFocus()) return@begin
                val signed = runCatching {
                    BrowserFillApprovalPrompt.sign(activity, registration, worker, challenge, expires,
                        "Unlock to allow read", site, ::current) { visible ->
                        if (start == epoch && visible) promptShowing = true
                    }
                }.getOrNull() ?: return@begin
                pending = signed
                signed.whenComplete { result, error ->
                    main.execute finish@{
                        if (pending !== signed || start != epoch) return@finish
                        pending = null
                        promptShowing = false
                        if (error == null && result is ApprovalSigner.Signed && current() &&
                            result.keyId() == registration.keyId() &&
                            BrowserFillApprovalPrompt.verifies(registration, challenge, result.signatureDer())) verified()
                    }
                }
            }
        }
    }

    fun sign(card: OwnerOperationCard, action: String, allowed: () -> Boolean, done: (JSONObject?) -> Unit) {
        if (Build.VERSION.SDK_INT < 30 || pending != null || preparing || !allowed() || !activity.hasWindowFocus())
            return done(null)
        val context = summary(card) ?: return done(null)
        val start = epoch
        fun current() = start == epoch && allowed()
        preparing = true
        worker.execute {
            val parts = runCatching {
                check(current())
                val account = connection()
                val registration = gateway.registerDriveApprovalKey(account, false, ::current)
                check(registration.accountId() == account.phone().owner() && registration.deviceId() == account.phone().device())
                val id = UUID.randomUUID()
                val expires = minOf(card.expiresAt.toEpochMilli(), System.currentTimeMillis() + 60_000)
                val exact = statement(card, action, registration.deviceId(), registration.approvalRegistrationId(),
                    registration.keyId(), id, expires)
                val frame = DriveDeviceSigner.approvalFrame(card.domain, registration.accountId(),
                    registration.deviceId(), id, exact)
                check(current())
                val launch = {
                    val title = if (action == "approve") "Unlock to send" else "Unlock to " + action.replace('_', ' ')
                    BrowserFillApprovalPrompt.sign(activity, registration, worker, frame, expires,
                        title, context, ::current) { visible ->
                        if (start == epoch && visible) {
                            signedPrompt = SignedTaskPrompt(card, expires, ::current)
                            promptShowing = true
                        }
                    }
                }
                val accept = { result: ApprovalSigner.Result? ->
                    val signed = result as? ApprovalSigner.Signed
                    if (signed == null || signed.keyId() != registration.keyId() || !current() ||
                        System.currentTimeMillis() >= expires ||
                        !BrowserFillApprovalPrompt.verifies(registration, frame, signed.signatureDer())) null
                    else JSONObject().put("statement_json", exact)
                        .put("signature_der_base64", Base64.getEncoder().encodeToString(signed.signatureDer()))
                }
                Triple(launch, accept, expires)
            }.getOrNull()
            main.execute begin@{
                if (start != epoch) return@begin done(null)
                preparing = false
                if (parts == null || !current() || !activity.hasWindowFocus() || context != summary(card))
                    return@begin done(null)
                val result = runCatching { parts.first() }.getOrNull() ?: run {
                    signedPrompt = null
                    promptShowing = false
                    return@begin done(null)
                }
                pending = result
                result.whenComplete { signed, error ->
                    main.execute {
                        afterPrompt(activity, parts.third, {
                            pending === result && error == null && signed is ApprovalSigner.Signed && current()
                        }) { focused ->
                            if (pending === result) pending = null
                            if (start == epoch) {
                                signedPrompt = null
                                promptShowing = false
                            }
                            done(runCatching {
                                if (focused && current() && activity.hasWindowFocus() && summary(card) == context)
                                    parts.second(signed) else null
                            }.getOrNull())
                        }
                    }
                }
            }
        }
    }

    companion object {
        /** The credential callback may arrive before the app has focus again.
         * Never start another prompt or extend the original signed deadline. */
        fun afterPrompt(activity: Activity, expires: Long, live: () -> Boolean, deliver: (Boolean) -> Unit) {
            val handler = android.os.Handler(activity.mainLooper)
            awaitFocus({ !activity.isDestroyed && !activity.isFinishing &&
                System.currentTimeMillis() < expires && live() }, activity::hasWindowFocus,
                { handler.postDelayed(it, 20L) }, deliver)
        }

        internal fun awaitFocus(live: () -> Boolean, focused: () -> Boolean,
                                schedule: (Runnable) -> Boolean, deliver: (Boolean) -> Unit) {
            object : Runnable {
                override fun run() {
                    when {
                        !live() -> deliver(false)
                        focused() -> deliver(true)
                        !schedule(this) -> deliver(false)
                    }
                }
            }.run()
        }

        fun statement(card: OwnerOperationCard, action: String, device: UUID, enrollment: UUID, key: String,
                      id: UUID, expires: Long): String {
            require(expires <= card.expiresAt.toEpochMilli() && (action == "grant_scope") == (card.scope != null))
            val value = JSONObject().put("domain", card.domain).put("device_id", device.toString())
                .put("enrollment_id", enrollment.toString()).put("key_id", key).put("statement_id", id.toString())
                .put("task", card.task).put("ref", card.ref).put("revision", card.revision)
                .put("digest", card.digest).put("generation", card.generation)
                .put("expires_at", Instant.ofEpochMilli(expires).toString()).put("action", action)
            if (card.scope != null) value.put("scope", JSONObject(card.scope))
            return value.toString()
        }
    }
}
