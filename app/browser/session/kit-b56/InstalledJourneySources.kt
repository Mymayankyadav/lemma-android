package io.github.mymayankyadav.lemma.browser.journey

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.Toast
import io.github.mymayankyadav.lemma.browser.BrowserActivity
import io.github.mymayankyadav.lemma.browser.activity.LocalSites
import io.github.mymayankyadav.lemma.browser.activity.installSiteActivityKit
import io.github.mymayankyadav.lemma.browser.features.BrowserFeatureContext
import io.github.mymayankyadav.lemma.browser.local.AndroidLocalFiles
import io.github.mymayankyadav.lemma.browser.local.LocalTabAdapter
import io.github.mymayankyadav.lemma.browser.local.resource.*
import java.util.concurrent.Executors
import org.lemma.browser.shell.resources.WebResourceTabs

/** Register history erasure even when collection is off. Personal viewing has its own grant. */
object InstalledJourneySources {
    /** Build-time: the journey gates apply with this adapter set, whatever its runtime check says. */
    const val LEGACY_KIT = false

    private fun active(): JourneyAccess.Grant? {
        val session = LocalSites.installed?.active() ?: return null
        return JourneyAccess.active(session.owner, session.session, SystemClock.elapsedRealtime())
    }

    @Volatile private var verified = false

    @JvmStatic fun ready() = verified && LocalSites.installed?.kit != null

    // Erasure remains active even when the owner or an individual capability is unavailable.
    @JvmStatic fun install() = installSiteActivityKit {
        active()?.sites(SystemClock.elapsedRealtime()) == true && ready()
    }.also {
        verified = JourneyKitCheck.linked(LocalSites.installed?.kit != null)
    }

    internal fun mount(
        activity: BrowserActivity, context: BrowserFeatureContext, root: LinearLayout,
        page: FrameLayout, retired: () -> Unit, covered: (Boolean) -> Unit,
    ): AutoCloseable? {
        val grant = active() ?: return null
        if (!grant.files(SystemClock.elapsedRealtime()) || activity.companionPage(context) == null) return null
        val switcher = PersonalFiles(activity, context, root, page, retired, covered, grant)
        return try {
            if (switcher.attach()) switcher else {
                switcher.close()
                null
            }
        } catch (_: RuntimeException) {
            switcher.close()
            null
        }
    }

    /** One revocable local tab beside the selected ordinary Personal tab. No web navigation uses its ID. */
    private class PersonalFiles(
        val activity: BrowserActivity, val context: BrowserFeatureContext, val root: LinearLayout,
        val page: FrameLayout, val retired: () -> Unit, val covered: (Boolean) -> Unit, val grant: JourneyAccess.Grant,
    ) : AutoCloseable, WebResourceTabs, Runnable {
        private val main = Handler(Looper.getMainLooper())
        private val worker = Executors.newSingleThreadExecutor()
        private val tabs = LocalTabAdapter(this, worker, PickerAdmission(
            grant.source::workflows, grant.source::localFilesAvailable, ::admitted))
        private val row = LinearLayout(activity)
        private val controls = HorizontalScrollView(activity).apply { addView(row) }
        private val viewer = FrameLayout(activity).apply {
            isClickable = true
            isSaveFromParentEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            val colors = activity.obtainStyledAttributes(intArrayOf(android.R.attr.colorBackground))
            try { setBackgroundColor(colors.getColor(0, android.graphics.Color.BLACK)) } finally { colors.recycle() }
        }
        private var files: AndroidLocalFiles? = null
        private var selected: MediaHandle? = null
        private var original: String? = null
        private var accessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        @Volatile private var closed = false

        private fun admitted() = !closed && active() === grant && grant.files(SystemClock.elapsedRealtime())

        override fun selectedTabRef(): String? =
            context.shell.selectedPersonalTab()?.id?.takeIf { it == context.shell.selectedOrdinaryTabId() }
        override fun tabRefs() = listOfNotNull(selectedTabRef())
        override fun select(tabRef: String) = tabRef == selectedTabRef()
        override fun close(tabRef: String) = false // Web tab closing stays in the ordinary browser.
        override fun back() = false

        fun attach(): Boolean {
            files = activity.bindLocalFiles(tabs, grant.source::workflows, ::admitted, grant.until) ?: return false
            root.addView(controls, 1)
            chooser()
            run()
            return !closed
        }

        private fun button(label: String, action: () -> Unit) {
            row.addView(Button(activity).apply {
                text = label
                isAllCaps = false
                setOnClickListener { if (admitted() && activity.hasWindowFocus()) action() }
            })
        }

        private fun chooser() {
            row.removeAllViews()
            button("Choose a local file") {
                val before = activity.companionPage(context)?.first ?: return@button
                val host = files ?: return@button
                host.choose { handle, issue ->
                    if (handle == null) {
                        if (issue != MediaFailure.CANCELLED && admitted()) {
                            Toast.makeText(activity, "This local file is unavailable.", Toast.LENGTH_SHORT).show()
                        }
                    } else if (!admitted() || before != activity.companionPage(context)?.first || selected != null) {
                        host.close(handle)
                    } else {
                        original = before
                        selected = handle
                        covered(true)
                        accessibility = context.shell.importantForAccessibility
                        context.shell.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                        page.addView(viewer)
                        row.removeAllViews()
                        button("Close local tab") { release() }
                        button("Show original") { host.show(handle, handle.info.first(), viewer) }
                        val targets = sampleTargets(handle.info)
                        if (targets.size > 1) button("Sample " + targets.size + " positions") {
                            host.capture(handle, targets, true, viewer) { _, _ -> }
                        }
                        host.show(handle, handle.info.first(), viewer)
                    }
                }
            }
        }

        private fun release() {
            val current = selected ?: return
            selected = null
            original = null
            files?.close(current)
            page.removeView(viewer)
            context.shell.importantForAccessibility = accessibility
            covered(false)
            if (!closed) chooser()
        }

        override fun run() {
            if (!admitted()) return close()
            val handle = selected
            if (handle != null && (original != selectedTabRef() || !handle.available())) release()
            controls.visibility = if (selected != null || activity.companionPage(context) != null) View.VISIBLE else View.GONE
            main.postDelayed(this, 250L)
        }

        override fun close() {
            if (closed) return
            closed = true
            main.removeCallbacks(this)
            release()
            root.removeView(controls)
            files?.close() ?: tabs.close()
            files = null
            worker.shutdown()
            retired()
        }
    }
}
