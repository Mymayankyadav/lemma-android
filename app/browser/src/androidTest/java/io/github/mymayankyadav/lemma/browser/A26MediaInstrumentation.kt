package io.github.mymayankyadav.lemma.browser

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import io.github.mymayankyadav.lemma.browser.features.BrowserFeatureContext
import io.github.mymayankyadav.lemma.browser.features.BrowserProvenanceMount
import io.github.mymayankyadav.lemma.browser.session.SiteAccessBindingInstrumentation
import io.github.mymayankyadav.lemma.gateway.SiteAccessLease
import org.json.JSONArray
import org.json.JSONObject
import java.util.function.BooleanSupplier
import org.lemma.browser.shell.ManualTabView
import org.lemma.browser.shell.MenuContext
import org.lemma.browser.shell.MenuIds
import org.lemma.browser.shell.MenuTarget
import org.lemma.browser.shell.companion.CompanionFilePicker
import org.mozilla.geckoview.GeckoView
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Verifies the installed Activity actually owns the B36 menu on its nested Personal shell. */
object A26MediaInstrumentation {
    @JvmStatic
    fun run(instrumentation: Instrumentation) {
        val launch = Intent(instrumentation.targetContext, BrowserActivity::class.java)
            .setAction(Intent.ACTION_MAIN).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val activity = instrumentation.startActivitySync(launch) as BrowserActivity
        try {
            val shell = await(instrumentation, "Personal media shell") {
                BrowserEntryInstrumentation.find(activity.findViewById(android.R.id.content),
                    ManualTabView::class.java, View::isShown)
            }
            val video = MenuContext(MenuTarget.MEDIA, isPrivate = false, url = "https://example.org/lecture")
            val page = MenuContext(MenuTarget.PAGE, isPrivate = false, url = video.url, mediaPage = true)
            val save = ui(instrumentation) {
                check(shell.menuRegistry.isAvailable(MenuIds.MediaSaveOptions, video))
                check(shell.menuRegistry.isAvailable(MenuIds.PageSaveOptions, page))
                check(!shell.menuRegistry.isAvailable(MenuIds.MediaSaveOptions, video.copy(isPrivate = true)))
                check(!shell.menuRegistry.isAvailable(MenuIds.PageSaveOptions, page.copy(isPrivate = true)))
                // The installed Personal host has no approved provenance audit/rules binding.
                check(shell.menuHost.findImageSource == null)
                checkNotNull(shell.menuHost.saveOptions)
            }
            verifyBoundProvenance(instrumentation, activity, shell)
            verifyLicensedFile(instrumentation, activity, shell)
            // A warm singleTask launch reaches the mounted shell without replacing its handle.
            instrumentation.targetContext.startActivity(launch)
            instrumentation.waitForIdleSync()
            ui(instrumentation) {
                check(shell.isAttachedToWindow && shell.menuHost.saveOptions === save)
            }
            verifyPickers(instrumentation, activity)
            verifyParkedShell(instrumentation, activity, shell)
            ui(instrumentation) { activity.finish() }
            await(instrumentation, "media handle released on Activity destruction") {
                true.takeIf { activity.isDestroyed && shell.menuHost.saveOptions == null }
            }
        } finally {
            ui(instrumentation) { if (!activity.isFinishing && !activity.isDestroyed) activity.finish() }
        }
    }

    private fun verifyBoundProvenance(instrumentation: Instrumentation, activity: BrowserActivity, shell: ManualTabView) {
        ui(instrumentation) {
            val fixture = SiteAccessBindingInstrumentation.Fixture(activity)
            try {
                val revision = "a".repeat(64)
                val policy = JSONObject().put("revision", revision).put("defaultsRevision", fixture.defaults.revision)
                    .put("sessionId", JSONObject.NULL).put("targets", JSONArray())
                val lease = SiteAccessLease { SiteAccessLease.Snapshot(fixture.owner, fixture.phone, 1, revision,
                    SystemClock.elapsedRealtime(), policy.toString(), "[]", "[]") }
                val context = BrowserFeatureContext(activity, shell, activity::pickFile, null)
                BrowserProvenanceMount(context, fixture.account, lease, { BooleanSupplier { true } },
                    shell::selectedPersonalTab).use {
                    checkNotNull(shell.menuHost.findImageSource)
                    val image = MenuContext(MenuTarget.IMAGE, isPrivate = false, url = "https://example.org/photo",
                        imageUrl = "https://example.org/photo.jpg")
                    check(shell.menuRegistry.isAvailable(MenuIds.FindImageSource, image))
                    check(!shell.menuRegistry.isAvailable(MenuIds.FindImageSource, image.copy(isPrivate = true)))
                }
                check(shell.menuHost.findImageSource == null)
            } finally { fixture.close() }
        }
    }

    private fun verifyPickers(instrumentation: Instrumentation, activity: BrowserActivity) {
        val launches = LinkedBlockingQueue<Intent>()
        val content = Uri.parse("content://a26.fixture/selected")
        val answer = AtomicReference(Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(content)))
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_OPEN_DOCUMENT && intent.action != MediaStore.ACTION_PICK_IMAGES) return null
                launches.add(intent)
                return answer.get()
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            for (kind in CompanionFilePicker.entries) {
                val received = CompletableFuture<Uri?>()
                ui(instrumentation) { activity.pickFile(kind) { received.complete(it) } }
                val request = checkNotNull(launches.poll(5, TimeUnit.SECONDS))
                if (kind == CompanionFilePicker.PHOTO) {
                    check(request.type == "image/*")
                    check(!request.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
                } else {
                    check(request.action == Intent.ACTION_OPEN_DOCUMENT && request.type == "application/pdf")
                    check(request.hasCategory(Intent.CATEGORY_OPENABLE))
                }
                check(received.get(5, TimeUnit.SECONDS) == content)
            }
            answer.set(Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null))
            val canceled = CompletableFuture<Uri?>()
            ui(instrumentation) { activity.pickFile(CompanionFilePicker.PDF) { canceled.complete(it) } }
            check(canceled.get(5, TimeUnit.SECONDS) == null)
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    private fun verifyParkedShell(instrumentation: Instrumentation, activity: BrowserActivity, shell: ManualTabView) {
        val previous = ui(instrumentation) { checkNotNull(shell.menuHost.saveOptions) }
        val parked = ui(instrumentation) {
            activity.closeFeatures()
            check(shell.menuHost.saveOptions == null)
            shell.suspendForSession()
        }
        parked.get(10, TimeUnit.SECONDS)
        ui(instrumentation) {
            val page = shell.parent as ViewGroup
            val layout = shell.layoutParams
            page.removeView(shell)
            shell.resumeAfterSession()
            page.addView(shell, layout)
            activity.attachFeatures(shell)
            val restored = checkNotNull(shell.menuHost.saveOptions)
            check(restored !== previous)
            activity.attachFeatures(shell)
            check(shell.menuHost.saveOptions === restored)
        }
    }

    private fun verifyLicensedFile(instrumentation: Instrumentation, activity: BrowserActivity, shell: ManualTabView) {
        val bytes = instrumentation.context.assets.open("a26/lecture.mp4").use { it.readBytes() }
        A26MediaLoopback(bytes).use { fixture ->
            ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
                val bootstrap = "http://127.0.0.1:${server.localPort}/start"
                Thread({ BrowserEntryInstrumentation.serveFixture(server) }, "A26 media bootstrap")
                    .apply { isDaemon = true; start() }
                ui(instrumentation) { shell.openExternalAddress(bootstrap) }
                val session = await(instrumentation, "fixture Gecko session") {
                    if (shell.selectedPersonalTab()?.address != bootstrap) null else {
                        BrowserEntryInstrumentation.find(shell, GeckoView::class.java, View::isShown)?.session
                    }
                }
                val restoration = ui(instrumentation) { fixture.load(session) }
                try {
                    val context = MenuContext(MenuTarget.PAGE, isPrivate = false, url = fixture.address)
                    val options = await(instrumentation, "visible licensed video's Save options") {
                        if (activity.title.toString() != "A26 media ready" || shell.selectedPersonalTab()?.address != fixture.address) {
                            null
                        } else shell.menuRegistry.actions(context).singleOrNull { it.id == "media.page-options" }
                    }
                    // A platform list sheet gives each row its accessibility click only if accessibility
                    // was already on when the row was created (AbsListView.obtainView). Connect first.
                    checkNotNull(instrumentation.uiAutomation)
                    await(instrumentation, "accessibility on before the media sheet opens") {
                        true.takeIf { activity.getSystemService(AccessibilityManager::class.java).isEnabled }
                    }
                    ui(instrumentation) { options.handler(context) }
                    val save = awaitNode(instrumentation,
                        activity.getString(org.lemma.browser.shell.R.string.browser_media_save_video_file),
                        requireClickableOwner = true)
                    click(save)
                    awaitNode(instrumentation, activity.getString(org.lemma.browser.shell.R.string.browser_media_confirm_save))
                    click(awaitNode(instrumentation, activity.getString(android.R.string.cancel)))
                } finally {
                    ui(instrumentation) { restoration.close() }
                }
            }
        }
    }

    private fun awaitNode(
        instrumentation: Instrumentation, label: String, requireClickableOwner: Boolean = false
    ): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + 20_000
        var matches = 0
        var lastOwner = ""
        do {
            val nodes = ArrayDeque<AccessibilityNodeInfo>()
            instrumentation.uiAutomation.rootInActiveWindow?.let(nodes::addLast)
            while (nodes.isNotEmpty()) {
                val node = nodes.removeFirst()
                if (node.isVisibleToUser && node.text?.toString().equals(label, ignoreCase = true)) {
                    if (!requireClickableOwner) return node
                    matches++
                    // The Save label can be a text child of the clickable row.
                    var owner: AccessibilityNodeInfo? = node
                    var depth = 0
                    while (owner != null && !owner.isClickable) {
                        owner = owner.parent
                        depth++
                    }
                    val click = owner?.actionList?.any { it.id == AccessibilityNodeInfo.ACTION_CLICK } == true
                    if (owner != null && owner.isVisibleToUser && owner.isEnabled && click) return owner
                    lastOwner = if (owner == null) "no clickable node in $depth nodes"
                        else "depth=$depth visible=${owner.isVisibleToUser} enabled=${owner.isEnabled} clickAction=$click"
                    break // Preserve the first matching label and read a fresh root on the next poll.
                }
                for (index in 0 until node.childCount) node.getChild(index)?.let(nodes::addLast)
            }
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < deadline)
        if (matches > 0) error("The media sheet showed $label in $matches samples without an actionable owner ($lastOwner)")
        error("The media sheet did not show $label")
    }

    private fun click(node: AccessibilityNodeInfo) {
        val target = generateSequence(node) { it.parent }.first { it.isClickable }
        check(target.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun <T : Any> await(instrumentation: Instrumentation, description: String, read: () -> T?): T {
        val deadline = SystemClock.uptimeMillis() + 20_000
        do {
            ui(instrumentation, read)?.let { return it }
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Timed out waiting for $description")
    }

    private fun <T> ui(instrumentation: Instrumentation, action: () -> T): T {
        val task = FutureTask(Callable { action() })
        instrumentation.runOnMainSync(task)
        return task.get()
    }
}
