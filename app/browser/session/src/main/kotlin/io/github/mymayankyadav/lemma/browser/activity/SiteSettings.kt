package io.github.mymayankyadav.lemma.browser.activity

import android.app.Activity
import android.app.AlertDialog
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.github.mymayankyadav.lemma.browser.activity.ledger.*
import java.security.SecureRandom
import java.time.ZoneId
import java.util.concurrent.CompletableFuture
import org.json.JSONObject

private fun Activity.live(device: SiteDevice, owner: SiteOwner) =
    !isFinishing && !isDestroyed && device.unlocked() && device.active() == owner

private fun Activity.card(device: SiteDevice, dialog: AlertDialog) {
    dialog.setOwnerActivity(this)
    dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    device.show(dialog)
}

internal fun siteSettings(activity: Activity, device: SiteDevice) {
    val user = device.active() ?: return
    val generation = device.readGeneration()
    device.submit(user) { it.status() }.whenComplete { items, _ ->
        activity.runOnUiThread {
            if (items == null || !activity.live(device, user) || !activity.hasWindowFocus() ||
                generation != device.readGeneration()) return@runOnUiThread
            val content = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                val pad = (20 * resources.displayMetrics.density).toInt()
                setPadding(pad, pad, pad, pad)
                isSaveFromParentEnabled = false
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            }
            fun label(words: String) = content.addView(TextView(activity).apply { text = words })
            val dialog = AlertDialog.Builder(activity).setTitle("Website activity")
                .setView(ScrollView(activity).apply { addView(content) })
                .setNegativeButton("Close", null).create()
            fun button(words: String, action: () -> Unit) {
                content.addView(Button(activity).apply {
                    text = words
                    isAllCaps = false
                    filterTouchesWhenObscured = true
                    setOnClickListener {
                        if (dialog.isShowing && dialog.window?.decorView?.hasWindowFocus() == true &&
                            activity.live(device, user)) action()
                    }
                })
            }
            fun update(change: (SiteLedger) -> Boolean) {
                device.invalidateReads()
                device.submit(user, change).whenComplete { saved, _ ->
                    activity.runOnUiThread onSaved@{
                        if (!activity.live(device, user) || !dialog.isShowing) return@onSaved
                        if (saved != true) {
                            Toast.makeText(activity, "Could not change website activity.", Toast.LENGTH_SHORT).show()
                        } else {
                            dialog.dismiss()
                            activity.window.decorView.post { siteSettings(activity, device) }
                        }
                    }
                }
            }
            label("Only sites you choose in Personal tabs count. This phone keeps your selected names and daily totals " +
                "for today and the previous 31 days. A pause stops collection. Removing a site, clearing browser history " +
                "or signing out deletes its totals. Each read and each shared summary needs separate approval.")
            if (!device.enabled()) label("Collection is unavailable on this device.")
            if (items.isEmpty()) label("No sites selected.")
            for (item in items) {
                val summary = item.today
                label(buildString {
                    append(item.selectedHost).append(" · ").append(item.alias)
                    append("\nToday in ").append(item.zone)
                    if (item.paused) append(" · Paused")
                    if (summary.partial) append(" · Partial coverage")
                    if (item.visits && summary.partial && summary.visits == 0L) append("\nNo visits recorded yet")
                    else if (item.visits) append("\nVisits · ").append(summary.visits)
                    if (item.active && summary.partial && summary.activeSeconds == 0L) append("\nNo active time recorded yet")
                    else if (item.active) append("\nActive time · ").append(summary.activeSeconds / 60)
                        .append(" min ").append(summary.activeSeconds % 60).append(" s")
                })
                if (device.enabled() || !item.paused) {
                    button((if (item.paused) "Resume " else "Pause ") + item.alias) {
                        update { it.pause(item.alias, !item.paused) }
                    }
                }
                button("Remove " + item.alias + " and delete totals") { update { it.revoke(item.alias) } }
            }
            if (items.isNotEmpty()) button("Delete all local website totals and selections") {
                update { it.erase(); true }
            }
            if (device.enabled() && items.size < MAX_SITES) {
                val zone = ZoneId.systemDefault()
                label("Add a site · Day boundary in " + zone.id + " · Idle after 60 seconds")
                val field = EditText(activity).apply {
                    hint = "Hostname only"
                    isSaveEnabled = false
                    inputType = android.text.InputType.TYPE_CLASS_TEXT or
                        android.text.InputType.TYPE_TEXT_VARIATION_URI or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                    imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                }
                content.addView(field)
                fun option(words: String) = CheckBox(activity).apply {
                    text = words
                    filterTouchesWhenObscured = true
                    content.addView(this)
                }
                val subdomains = option("Include subdomains")
                val visits = option("Count visits")
                val active = option("Count active time")
                button("Allow selected measures on this phone") {
                    val positive = (SecureRandom().nextLong() and MAX_SAFE).coerceAtLeast(1)
                    val choice = runCatching {
                        Selection(positive, field.text.toString().trim(), zone, subdomains.isChecked, visits.isChecked, active.isChecked)
                    }.getOrNull()
                    if (choice == null) field.error = "Enter a hostname and select at least one measure."
                    else update { it.consent(choice) }
                }
            }
            activity.card(device, dialog)
        }
    }
}

/** Trusted local OS-L75 provider. The ordinary grant cannot be redeemed for an exported summary. */
object SiteMeasures {
    @JvmStatic fun available(id: String): Boolean =
        Measure.entries.any { it.id == id } && LocalSites.installed?.enabled() == true

    /** A rule alias is independent of the phone's site names. Always let the owner select a source. */
    @JvmStatic fun choose(
        activity: Activity, owner: String, sessionId: String, requested: JSONObject,
    ): CompletableFuture<JSONObject?> {
        val result = CompletableFuture<JSONObject?>()
        val device = LocalSites.installed
        val user = device?.active()
        if (device == null || user == null || user.owner != owner || user.session != sessionId ||
            !device.enabled()) return result.apply { complete(null) }
        val generation = device.readGeneration()
        fun current() = generation == device.readGeneration() && activity.live(device, user) && device.enabled()
        device.submit(user) { it.status() }.whenComplete { items, _ ->
            activity.runOnUiThread {
                if (items == null || !current() || !activity.hasWindowFocus()) {
                    result.complete(null)
                    return@runOnUiThread
                }
                val eligible = items.filter { item ->
                    !item.paused && item.zone == requested.opt("zone") && when (requested.opt("measure_id")) {
                        Measure.VISITS.id -> item.visits
                        Measure.ACTIVE.id -> item.active
                        else -> false
                    }
                }
                if (eligible.isEmpty()) {
                    Toast.makeText(activity, "Choose a site and time zone in Website activity first.", Toast.LENGTH_LONG).show()
                    result.complete(null)
                    return@runOnUiThread
                }
                var choice: LocalStatus? = null
                var submitted = false
                val dialog = AlertDialog.Builder(activity).setTitle("Choose a site for " + requested.opt("alias"))
                    .setSingleChoiceItems(eligible.map { it.selectedHost + " · " + it.alias }.toTypedArray(), -1) {
                        _, index -> choice = eligible[index]
                    }
                    .setNegativeButton("Cancel", null).setPositiveButton("Continue", null).create()
                dialog.setOwnerActivity(activity)
                dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                dialog.setOnShowListener {
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
                        filterTouchesWhenObscured = true
                        setOnClickListener {
                            val selected = choice ?: return@setOnClickListener
                            if (submitted || !current() || !hasWindowFocus()) return@setOnClickListener
                            submitted = true
                            dialog.dismiss()
                            val local = JSONObject(requested.toString()).put("alias", selected.alias)
                            fun afterFocus(left: Int) {
                                if (!current() || left == 0) result.complete(null)
                                else if (activity.hasWindowFocus()) result.complete(local)
                                else activity.window.decorView.postDelayed({ afterFocus(left - 1) }, 50L)
                            }
                            activity.window.decorView.post { afterFocus(20) }
                        }
                    }
                }
                device.show(dialog) { if (!submitted) result.complete(null) }
            }
        }
        return result
    }

    @JvmStatic fun approve(
        activity: Activity, owner: String, sessionId: String, requested: JSONObject, expiresAt: Long,
    ) = confirm(activity, owner, sessionId, requested, expiresAt, false)

    private fun confirm(
        activity: Activity, owner: String, sessionId: String, requested: JSONObject, expiresAt: Long, share: Boolean,
    ): CompletableFuture<String?> {
        val result = CompletableFuture<String?>()
        val device = LocalSites.installed
        val user = device?.active()
        val scope = runCatching { SiteScope.parse(requested) }.getOrNull()
        if (device == null || user == null || scope == null || user.owner != owner ||
            user.session != sessionId || !device.enabled()) return result.apply { complete(null) }
        val generation = device.readGeneration()
        // The alias alone tells the owner nothing. Name the chosen site in this local dialog, and nowhere else.
        device.submit(user) { ledger -> ledger.status().firstOrNull { it.alias == scope.alias }?.selectedHost ?: "" }
            .whenComplete { chosen, _ -> activity.runOnUiThread {
            if (chosen == null || generation != device.readGeneration() || !activity.live(device, user) ||
                !activity.hasWindowFocus()) {
                result.complete(null)
                return@runOnUiThread
            }
            val action = if (share) "Share summary once" else "Allow local read"
            val site = if (chosen.isEmpty()) scope.alias else chosen + " · " + scope.alias
            val message = site + " · " + scope.measure.id + " (" + scope.measure.unit + ")\n" +
                scope.start + " to " + scope.end + " exclusive · " + scope.zone.id + " · " + scope.window +
                "\n" + scope.purpose + " · " + scope.placement + "\nBinding " + scope.binding +
                "\nExpires " + java.util.Date(expiresAt)
            var submitted = false
            val dialog = AlertDialog.Builder(activity).setTitle(action).setMessage(message)
                .setNegativeButton("Deny") { _, _ -> result.complete(null) }
                .setPositiveButton(action, null).create()
            dialog.setOnShowListener {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
                    filterTouchesWhenObscured = true
                    setOnClickListener {
                        if (submitted || generation != device.readGeneration() || !activity.live(device, user) ||
                            !hasWindowFocus() || !device.enabled()) return@setOnClickListener
                        submitted = true
                        dialog.dismiss()
                        device.submit(user) { it.approve(user, scope, expiresAt, true, share) }
                            .whenComplete { grant, _ -> result.complete(grant) }
                    }
                }
            }
            dialog.setOwnerActivity(activity)
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            device.show(dialog) { if (!submitted) result.complete(null) }
        } }
        return result
    }

    @JvmStatic fun read(
        activity: Activity, owner: String, sessionId: String, requested: JSONObject, grant: String,
    ) = project(activity, owner, sessionId, requested, grant, false)

    /** A named shared placement always requires its own native consent and single-use grant. */
    @JvmStatic fun approveShare(
        activity: Activity, owner: String, sessionId: String, requested: JSONObject, expiresAt: Long,
    ) = confirm(activity, owner, sessionId, requested, expiresAt, true)

    @JvmStatic fun readShare(
        activity: Activity, owner: String, sessionId: String, requested: JSONObject, grant: String,
    ) = project(activity, owner, sessionId, requested, grant, true)

    @JvmStatic fun share(
        activity: Activity, owner: String, sessionId: String, requested: JSONObject, expiresAt: Long,
    ): CompletableFuture<JSONObject> = confirm(activity, owner, sessionId, requested, expiresAt, true).thenCompose {
        if (it == null) CompletableFuture.completedFuture(blocked("denied"))
        else project(activity, owner, sessionId, requested, it, true)
    }

    private fun project(
        activity: Activity, owner: String, sessionId: String, requested: JSONObject, grant: String, share: Boolean,
    ): CompletableFuture<JSONObject> {
        val result = CompletableFuture<JSONObject>()
        val device = LocalSites.installed
        val user = device?.active()
        val scope = runCatching { SiteScope.parse(requested) }.getOrNull()
        if (device == null || user == null || scope == null || user.owner != owner || user.session != sessionId)
            return result.apply { complete(blocked("denied")) }
        val revision = device.readGeneration()
        activity.runOnUiThread {
            fun current() = revision == device.readGeneration() && activity.live(device, user) &&
                activity.hasWindowFocus() && device.enabled()
            fun deliver() {
                if (!current()) result.complete(blocked("hidden"))
                else device.submit(user) { it.read(user, scope, grant, share) }.whenComplete { data, _ ->
                    activity.runOnUiThread {
                        result.complete(if (data != null && current()) data else blocked("denied"))
                    }
                }
            }
            // The consent dialog may still own focus as the native grant completes.
            if (activity.hasWindowFocus()) deliver()
            else {
                val view = activity.window.decorView
                val observer = view.viewTreeObserver
                if (!observer.isAlive) { result.complete(blocked("hidden")); return@runOnUiThread }
                val listener = object : android.view.ViewTreeObserver.OnWindowFocusChangeListener {
                    override fun onWindowFocusChanged(focused: Boolean) {
                        if (!focused || result.isDone) return
                        if (observer.isAlive) observer.removeOnWindowFocusChangeListener(this)
                        deliver()
                    }
                }
                observer.addOnWindowFocusChangeListener(listener)
                view.postDelayed({
                    if (observer.isAlive) observer.removeOnWindowFocusChangeListener(listener)
                    result.complete(blocked("hidden"))
                }, 1000L)
            }
        }
        return result
    }

    @JvmStatic fun remove(
        owner: String, sessionId: String, requested: JSONObject, grant: String, erase: Boolean,
    ): CompletableFuture<Boolean> {
        val device = LocalSites.installed
        val user = device?.active()
        val scope = runCatching { SiteScope.parse(requested) }.getOrNull()
        if (device == null || user == null || scope == null || user.owner != owner || user.session != sessionId)
            return CompletableFuture.completedFuture(false)
        device.invalidateReads()
        return device.submit(user) { it.remove(user, scope, grant, erase) }.exceptionally { false }
    }
}
