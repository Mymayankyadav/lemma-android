package io.github.mymayankyadav.lemma.browser

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Instrumentation
import android.content.ContentUris
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.lemma.browser.shell.PrivateTabsActivity
import org.lemma.browser.shell.R as KitR
import org.lemma.browser.shell.omnibox.BrowserChromePreferences
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Base64
import java.util.UUID
import kotlin.concurrent.thread

/** The browser fixture runs on narrow phones and tablets, once in each system theme. */
object A37ProfilesInstrumentation {
    private const val PERSONAL = "Personal, switch to Private"
    private const val PRIVATE = "Private, switch to Personal"

    @JvmStatic fun run(test: Instrumentation) {
        val context = test.targetContext
        val prefs = BrowserChromePreferences(context)
        val previous = prefs.privateByDefault
        val automation = test.uiAutomation
        val flags = automation.serviceInfo.flags
        BrowserEntryInstrumentation.resetFixturePersonalTabs(context)
        val html = test.context.assets.open("a37-profiles/index.html").bufferedReader().use { it.readText() }
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val worker = thread(name = "A37 profiles", isDaemon = true) {
                BrowserEntryInstrumentation.serveFixture(server, html)
            }
            val url = "http://127.0.0.1:${server.localPort}/"
            val view = Intent(context, BrowserActivity::class.java).setAction(Intent.ACTION_VIEW)
                .setData(Uri.parse(url + "?read")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            var activity: BrowserActivity? = null
            try {
                prefs.privateByDefault = false
                automation.serviceInfo = automation.serviceInfo.apply {
                    this.flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                        AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                }
                val opened = test.startActivitySync(view) as BrowserActivity
                activity = opened
                val screen = Screen(test, opened)
                screen.visible("A37 signed out")
                check(!PersonalHandoffReceiver.enabled(opened))
                prefs.privateByDefault = true
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    check(!PersonalHandoffReceiver.enabled(opened))
                    test.runOnMainSync { check(BrowserActivity.personalShell()?.openPersonalAddress(url + "?seed") == true) }
                    screen.visible("A37 signed in")
                } else {
                    check(PersonalHandoffReceiver.enabled(opened))
                    screen.profiles(url, view)
                }
            } finally {
                test.runOnMainSync {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) PrivateTabsActivity.stop(context)
                    activity?.finish()
                    prefs.privateByDefault = previous
                }
                automation.serviceInfo = automation.serviceInfo.apply { this.flags = flags }
                test.waitForIdleSync()
                server.close()
                worker.join(3_000L)
                check(!worker.isAlive)
                BrowserEntryInstrumentation.resetFixturePersonalTabs(context)
            }
        }
    }

    private class Screen(val test: Instrumentation, val activity: BrowserActivity) {
        private fun <T> await(label: String, read: () -> T?): T {
            val deadline = SystemClock.elapsedRealtime() + 20_000
            do {
                read()?.let { return it }
                SystemClock.sleep(75)
            } while (SystemClock.elapsedRealtime() < deadline)
            error("A37 did not reach $label")
        }

        private fun find(label: String, matches: (AccessibilityNodeInfo) -> Boolean) = await(label) {
            val automation = test.uiAutomation
            if (Build.VERSION.SDK_INT >= 34) automation.clearCache()
            fun search(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
                if (node.isVisibleToUser && matches(node)) return node
                for (i in 0 until node.childCount) {
                    val child = node.getChild(i) ?: continue
                    search(child)?.let { return it }
                }
                return null
            }
            automation.windows.asSequence().filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                .mapNotNull { it.root }.filter { it.packageName?.toString() == activity.packageName }
                .firstNotNullOfOrNull(::search)
        }

        fun visible(label: String) = find(label) {
            it.text?.toString() == label || it.contentDescription?.toString() == label
        }

        private fun press(label: String, long: Boolean = false) {
            val bounds = Rect().also(visible(label)::getBoundsInScreen)
            check(!bounds.isEmpty)
            val down = SystemClock.uptimeMillis()
            fun touch(action: Int) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                    bounds.exactCenterX(), bounds.exactCenterY(), 0)
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                try { check(test.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
            }
            touch(MotionEvent.ACTION_DOWN)
            try {
                if (long) SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 300L)
            } finally { touch(MotionEvent.ACTION_UP) }
        }

        private fun write(node: AccessibilityNodeInfo, text: String) {
            check(node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }))
        }

        @android.annotation.TargetApi(29)
        fun profiles(url: String, outside: Intent) {
            test.runOnMainSync { check(BrowserActivity.personalShell()?.openPersonalAddress(url + "?seed") == true) }
            visible(PERSONAL)
            visible("A37 signed in")
            press("Open field map")
            visible("Field map")
            visible("A37 signed in")
            test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            visible("Field notebook")
            visible(PERSONAL)
            test.runOnMainSync { checkNotNull(BrowserActivity.personalShell()).openTabSwitcher() }
            test.runOnMainSync { check(activity.findViewById<View>(KitR.id.tab_switcher_add).performClick()) }
            val editor = find("Private address bar") {
                it.isEditable && it.viewIdResourceName == activity.resources.getResourceName(KitR.id.browser_address)
            }
            write(editor, url + "?read")
            test.sendKeyDownUpSync(KeyEvent.KEYCODE_ENTER)
            visible(PRIVATE)
            visible("A37 signed out")
            press("Read my notebook", long = true)
            visible("Open in new tab, Private")
            visible("Open in new tab in group, Private")
            press("Open in Personal tab, Personal")
            visible(PERSONAL)
            visible("A37 signed in")
            visible("A37 no referrer")
            saveImage()
            press("Read my notebook", long = true)
            visible("Open in new tab, Personal")
            visible("Open in new tab in group, Personal")
            press("Open in private tab, Private")
            visible(PRIVATE)
            visible("A37 signed out")
            press("Sign in for this test")
            visible("A37 signed in")
            // A fresh public VIEW gets a new private context even with a signed-in Private child.
            activity.startActivity(outside)
            visible(PRIVATE)
            visible("A37 signed out")
            val notes = find("Field notes") { it.isEditable && it.viewIdResourceName == null }
            write(notes, "Keep my note")
            press(PRIVATE)
            press("Stay")
            find("preserved edit") { it.isEditable && it.text?.toString() == "Keep my note" }
            press(PRIVATE)
            press("Switch to Personal")
            visible(PERSONAL)
            test.runOnMainSync { check(BrowserActivity.personalShell()?.selectedPersonalTab() == null) }
        }

        @android.annotation.TargetApi(29)
        private fun saveImage() {
            val resolver = activity.contentResolver
            val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val name = "notebook-${UUID.randomUUID()}.png"
            val image = Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=")
            val history = File(activity.noBackupFilesDir, "lemma-downloads")
            val before = history.takeIf(File::isFile)?.readBytes()
            test.runOnMainSync { A37PrivateDownload.offer(activity, name, image) }
            visible("Save to this device?")
            find("Downloads destination") { it.text?.contains("Destination: Downloads") == true }
            press("Save image")
            val published = await("saved PNG") {
                resolver.query(collection, arrayOf(MediaStore.Downloads._ID),
                    "${MediaStore.Downloads.DISPLAY_NAME} = ? AND ${MediaStore.Downloads.IS_PENDING} = 0", arrayOf(name), null)?.use { rows ->
                    if (!rows.moveToFirst()) null else {
                        check(rows.count == 1)
                        ContentUris.withAppendedId(collection, rows.getLong(0))
                    }
                }
            }
            try {
                check(resolver.openInputStream(published)?.use { it.readBytes().contentEquals(image) } == true)
                check(before.contentEquals(history.takeIf(File::isFile)?.readBytes()))
            } finally {
                check(resolver.delete(published, null, null) == 1)
            }
        }
    }
}
