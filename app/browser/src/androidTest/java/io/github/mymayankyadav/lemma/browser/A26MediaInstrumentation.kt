package io.github.mymayankyadav.lemma.browser

import android.app.Instrumentation
import android.content.Intent
import android.os.SystemClock
import android.view.View
import org.lemma.browser.shell.ManualTabView
import org.lemma.browser.shell.MenuContext
import org.lemma.browser.shell.MenuIds
import org.lemma.browser.shell.MenuTarget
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
