package io.github.mymayankyadav.lemma.browser

import android.app.Instrumentation
import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import org.lemma.browser.shell.ManualTabView
import org.lemma.browser.shell.MenuContext
import org.lemma.browser.shell.MenuIds
import org.lemma.browser.shell.MenuTarget
import org.mozilla.geckoview.GeckoView
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask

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
                checkNotNull(shell.menuHost.saveOptions)
            }
            verifyLicensedFile(instrumentation, activity, shell)
            // A warm singleTask launch reaches the mounted shell without replacing its handle.
            instrumentation.targetContext.startActivity(launch)
            instrumentation.waitForIdleSync()
            ui(instrumentation) {
                check(shell.isAttachedToWindow && shell.menuHost.saveOptions === save)
                activity.finish()
            }
            await(instrumentation, "media handle released on Activity destruction") {
                true.takeIf { activity.isDestroyed && shell.menuHost.saveOptions == null }
            }
        } finally {
            ui(instrumentation) { if (!activity.isFinishing && !activity.isDestroyed) activity.finish() }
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
                    ui(instrumentation) { options.handler(context) }
                    val save = awaitNode(instrumentation, activity.getString(org.lemma.browser.shell.R.string.browser_media_save_video_file))
                    click(save)
                    awaitNode(instrumentation, activity.getString(org.lemma.browser.shell.R.string.browser_media_confirm_save))
                    click(awaitNode(instrumentation, activity.getString(android.R.string.cancel)))
                } finally {
                    ui(instrumentation) { restoration.close() }
                }
            }
        }
    }

    private fun awaitNode(instrumentation: Instrumentation, label: String): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + 20_000
        do {
            val nodes = ArrayDeque<AccessibilityNodeInfo>()
            instrumentation.uiAutomation.rootInActiveWindow?.let(nodes::addLast)
            while (nodes.isNotEmpty()) {
                val node = nodes.removeFirst()
                if (node.isVisibleToUser && node.text?.toString().equals(label, ignoreCase = true)) return node
                for (index in 0 until node.childCount) node.getChild(index)?.let(nodes::addLast)
            }
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < deadline)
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
