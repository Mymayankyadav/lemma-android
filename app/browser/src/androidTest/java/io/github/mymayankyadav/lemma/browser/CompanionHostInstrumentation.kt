package io.github.mymayankyadav.lemma.browser

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.ActivityManager
import android.app.Dialog
import android.app.Instrumentation
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import io.github.mymayankyadav.lemma.browser.features.SearchRunHandoff
import org.lemma.browser.shell.ManualTabView
import org.lemma.browser.shell.MenuAskRequest
import org.lemma.browser.shell.MenuContext
import org.lemma.browser.shell.MenuIds
import org.lemma.browser.shell.MenuTarget
import org.lemma.browser.shell.PrivateTabsActivity
import org.lemma.browser.shell.R as KitR
import org.lemma.browser.shell.SharedPersonalTabs
import org.lemma.browser.shell.companion.CompanionBrowser
import org.lemma.browser.shell.companion.CompanionHost
import org.lemma.browser.shell.companion.companionTabs
import org.lemma.browser.shell.companion.drive.DriveParticipant
import org.lemma.browser.shell.companion.drive.DriveTaskCompanionHost
import org.lemma.browser.shell.companion.drive.DriveTaskHost
import org.lemma.browser.shell.companion.drive.ParticipantRef
import org.lemma.browser.shell.companion.drive.ParticipantRole
import org.lemma.browser.shell.companion.drive.ParticipantsSheet
import org.lemma.browser.shell.omnibox.BrowserChromePreferences
import org.mozilla.geckoview.GeckoView
import java.io.Closeable
import java.io.File
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Exercises the installed host and a repeat mount of the same Gecko session on the device. */
object CompanionHostInstrumentation {
    private const val PRIVATE_MENU_TAG = "A42PrivateMenu"

    @JvmStatic fun run(instrumentation: Instrumentation) {
        io.github.mymayankyadav.lemma.browser.features.CompanionWireChecks.run()
        io.github.mymayankyadav.lemma.browser.features.CompanionLiveChecks.run()
        Log.w("A41Companion", "C1")
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            val address = "http://127.0.0.1:${server.localPort}/a26-companion"
            Thread({
                BrowserEntryInstrumentation.serveFixture(server, "<title>Companion fixture</title><p>Local quote</p>")
            }, "a26-companion-page").apply { isDaemon = true; start() }

            val intent = Intent(instrumentation.targetContext, BrowserActivity::class.java)
                .setAction(Intent.ACTION_VIEW).setData(Uri.parse(address)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val activity = instrumentation.startActivitySync(intent) as BrowserActivity
            try {
                Log.w("A41Companion", "C2")
                val wrapper = await(instrumentation, "Companion did not mount on the selected personal page") {
                    BrowserEntryInstrumentation.find(activity.findViewById(android.R.id.content), CompanionBrowser::class.java) {
                        it.browser.selectedPersonalTab()?.address == address
                    }
                }
                Log.w("A41Companion", "C3")
                onUi(instrumentation) {
                    // A48: a Personal page alone is never a selected, authorized Drive task.
                    check(!SearchRunHandoff.open(activity, "fixture-owner", "test-task",
                        "aabbccdd-0000-4000-8000-000000000001"))
                    val shell = wrapper.browser
                    val panel = wrapper.findViewById<View>(KitR.id.companion_panel)
                    check(shell.findViewById<View>(KitR.id.browser_ask).performClick())
                    check(panel.isShown) { "Toolbar Ask must open the installed Companion" }
                    // A34 mounts HandOffTransport even without a relay, so Ask never dead-ends, and B45 shows Send to
                    // Claude with or without a transport (it hands the question off). B47 Part D: disabled while empty.
                    val send = panel.findViewById<View>(KitR.id.companion_send)
                    check(send.isShown) { "Toolbar Ask must offer Send to Claude without an attached chat (A34, B45)" }
                    check(!send.isEnabled) { "Send must stay disabled while there is nothing to send (B47 Part D)" }
                    check(wrapper.back() && !panel.isShown)
                    Log.w("A41Companion", "C4")

                    val selection = MenuContext(MenuTarget.SELECTION, isPrivate = false, url = address, quote = "Local quote")
                    check(!shell.menuRegistry.perform(MenuIds.SelectionAsk, selection.copy(isPrivate = true)))
                    check(!panel.isShown)
                    check(shell.menuRegistry.perform(MenuIds.SelectionAsk, selection))
                    check(panel.isShown) { "The selection Ask action must open the same Companion" }
                    check(wrapper.back())
                    Log.w("A41Companion", "C5")
                    borrowedShellRestoresItsSlot(activity, wrapper)
                    Log.w("A41Companion", "C6")
                    coldPersonalTabKeepsItsIdentity(activity, address)
                    Log.w("A41Companion", "C7")
                }
                driveTasksOpenTheSetup(instrumentation, activity)
                Log.w("A41Companion", "C7D")
                revokeStartsWithItsSheetClosed(instrumentation, activity)
                Log.w("A41Companion", "C7R")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    PrivatePage().use { privatePageOffersNoCompanion(instrumentation, activity, it) }
                    Log.w("A41Companion", "C8")
                }
            } finally {
                onUi(instrumentation) { activity.finish() }
                instrumentation.waitForIdleSync()
            }
        }
    }

    private fun borrowedShellRestoresItsSlot(activity: BrowserActivity, wrapper: CompanionBrowser) {
        val shell = wrapper.browser
        val view = checkNotNull(BrowserEntryInstrumentation.find(shell, GeckoView::class.java) { it.session != null })
        val session = checkNotNull(view.session)
        val page = wrapper.parent as ViewGroup
        val slot = page.indexOfChild(wrapper)
        val pageLayout = wrapper.layoutParams
        wrapper.close()
        check(page.getChildAt(slot) === shell && shell.layoutParams === pageLayout && shell.menuHost.askAbout == null)

        val column = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val before = View(activity)
        val after = View(activity)
        val weighted = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        page.removeView(shell)
        page.addView(column, slot, pageLayout)
        column.addView(before)
        column.addView(shell, weighted)
        column.addView(after)
        try {
            val handle = CompanionBrowser.mountExisting(activity, shell, CompanionHost())
            val mounted = shell.parent as CompanionBrowser
            check(column.getChildAt(1) === mounted && mounted.layoutParams === weighted)
            val ask = checkNotNull(shell.menuHost.askAbout)
            CompanionBrowser.mountExisting(activity, shell, CompanionHost()).close()
            check(shell.parent === mounted && shell.menuHost.askAbout === ask)
            handle.close()
            handle.close()
            check(column.getChildAt(0) === before && column.getChildAt(1) === shell && column.getChildAt(2) === after)
            check(shell.layoutParams === weighted && shell.menuHost.askAbout == null && session.isOpen)

            val injected = IllegalStateException("Companion fixture rejected the initial tab")
            val failure = runCatching {
                CompanionBrowser.mountExisting(activity, shell, CompanionHost(groupForTab = { throw injected }))
            }.exceptionOrNull()
            check(failure === injected)
            check(column.getChildAt(1) === shell && shell.layoutParams === weighted)
            check(shell.menuHost.askAbout == null && session.isOpen)

            val remount = CompanionBrowser.mountExisting(activity, shell, CompanionHost())
            check(column.getChildAt(1) === shell.parent && shell.parent is CompanionBrowser)
            check(BrowserEntryInstrumentation.find(shell, GeckoView::class.java) { it.session === session } != null)
            val replacement: (MenuAskRequest) -> Unit = {}
            shell.menuHost.askAbout = replacement
            remount.close()
            check(shell.menuHost.askAbout === replacement)
            CompanionBrowser.mountExisting(activity, shell, CompanionHost()).close()
            check(shell.parent === column && shell.menuHost.askAbout === replacement)
            shell.menuHost.askAbout = null

            // Closing after replacement must release the borrowed shell without covering the replacement.
            val detached = CompanionBrowser.mountExisting(activity, shell, CompanionHost())
            column.removeView(shell.parent as CompanionBrowser)
            detached.close()
            check(column.childCount == 2 && shell.parent == null && session.isOpen)
        } finally {
            (shell.parent as? CompanionBrowser)?.close()
            (shell.parent as? ViewGroup)?.removeView(shell)
            page.removeView(column)
            page.addView(shell, slot, pageLayout)
        }
    }

    /** The host's Drive tasks row reaches the setup without the + menu. A star without Drive tasks refuses. */
    private fun driveTasksOpenTheSetup(test: Instrumentation, activity: BrowserActivity) {
        val chrome = BrowserChromePreferences(activity)
        val look = chrome.v12Look
        val shell = onUi(test) {
            chrome.v12Look = true
            checkNotNull(BrowserEntryInstrumentation.find(activity.findViewById(android.R.id.content),
                ManualTabView::class.java) { it.isShown })
        }
        fun star(host: CompanionHost) = onUi(test) {
            CompanionBrowser.mountExisting(activity, shell, host)
            shell.parent as CompanionBrowser
        }
        try {
            val plain = star(CompanionHost())
            onUi(test) {
                check(!plain.openDriveTasks()) { "A star without Drive tasks opened them" }
                plain.close()
            }
            val operations = Proxy.newProxyInstance(DriveTaskHost::class.java.classLoader,
                arrayOf(DriveTaskHost::class.java)) { _, method, _ -> error("The setup called " + method.name) } as DriveTaskHost
            val drive = star(CompanionHost(driveTasks = DriveTaskCompanionHost(operations, { null }, {}, {}, {}, enabled = true)))
            await(test, "The browser window has no focus") { true.takeIf { activity.hasWindowFocus() } }
            onUi(test) { check(drive.openDriveTasks()) { "Drive tasks did not open" } }
            await(test, "The setup did not open over the browser") { true.takeIf { !activity.hasWindowFocus() } }
            onUi(test) { check(drive.hide()) }
            await(test, "The setup stayed after the star closed") { true.takeIf { activity.hasWindowFocus() } }
        } finally {
            onUi(test) {
                (shell.parent as? CompanionBrowser)?.close()
                chrome.v12Look = look
            }
        }
    }

    /** The screen lock of a Revoke needs this window's focus, so its sheet must be gone when the action starts. */
    private fun revokeStartsWithItsSheetClosed(test: Instrumentation, activity: BrowserActivity) {
        val worker = DriveParticipant(ParticipantRef("fixture-worker"), "Fixture", ParticipantRole.WORKER, emptyList(), null)
        val revoked = mutableListOf<Pair<ParticipantRef, Boolean>>()
        val sheet = onUi(test) {
            lateinit var shown: Dialog
            shown = ParticipantsSheet.show(activity, listOf(worker), Instant::now, { it == worker },
                { revoked += it to shown.isShowing }, null)
            shown
        }
        try {
            val button = await(test, "The Participants sheet did not take the focus") {
                sheet.window?.decorView?.takeIf { it.hasWindowFocus() }
                    ?.let { BrowserEntryInstrumentation.find(it, Button::class.java) { button -> button.text == "Revoke" } }
            }
            onUi(test) {
                check(!activity.hasWindowFocus() && button.performClick())
                button.performClick()
            }
            check(revoked == listOf(worker.ref to false)) { "Revoke must start once, with its sheet closed" }
            await(test, "The browser window did not get its focus back") { true.takeIf { activity.hasWindowFocus() } }
        } finally {
            onUi(test) { sheet.dismiss() }
        }
    }

    // #144: the Kit closes an open menu when a document starts. The menu button exists before that, so a click could come
    // too early and lose its menu. This page asks for an image as soon as its document is there, and the click waits for
    // that request. If it never comes, the click happens as before and the log says so. The checks and the 20 s waits
    // are unchanged.
    private class PrivatePage : Closeable {
        private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        private val started = CountDownLatch(1)
        val address = "http://127.0.0.1:${server.localPort}/a26-private"

        init {
            background("a26-private-page") {
                while (true) {
                    val socket = runCatching { server.accept() }.getOrNull() ?: break
                    background("a26-private-request") { runCatching { socket.use(::answer) } }
                }
            }
        }

        private fun background(name: String, work: () -> Unit) = Thread(work, name).apply { isDaemon = true }.start()

        private fun answer(socket: Socket) {
            socket.soTimeout = 10_000
            val lines = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
            val path = lines.readLine()?.split(' ')?.getOrNull(1) ?: return
            while (!lines.readLine().isNullOrEmpty()) Unit
            val image = path == "/a26-private-started"
            val page = if (image) "" else
                "<title>Private fixture</title><p>Local quote</p><img src=\"/a26-private-started\" alt=\"\">"
            val status = if (image) "204 No Content" else "200 OK"
            socket.getOutputStream().write(("HTTP/1.1 $status\r\nContent-Type: text/html\r\nCache-Control: no-store\r\n" +
                "Content-Length: ${page.length}\r\nConnection: close\r\n\r\n$page").toByteArray(Charsets.US_ASCII))
            if (image) started.countDown()
        }

        fun awaitStart(test: Instrumentation) {
            val seen = started.await(20, TimeUnit.SECONDS)
            Log.w(PRIVATE_MENU_TAG, if (seen) "private document started" else "no private document seen")
            runCatching { test.uiAutomation.waitForIdle(500, 5_000) }
        }

        override fun close() = server.close()
    }

    private fun privatePageOffersNoCompanion(test: Instrumentation, activity: BrowserActivity, page: PrivatePage) {
        // The actual private Activity owns a separate process. Interact with its public UI there.
        val privateTab = activity.getString(KitR.string.browser_new_private_tab)
        val menu = activity.getString(KitR.string.page_menu)
        val menuTitle = activity.getString(KitR.string.browser_menu_title)
        onUi(test) { PrivateTabsActivity.open(activity, page.address) }
        var failure: Throwable? = null
        try {
            awaitNode(test, privateTab)
            page.awaitStart(test)
            var menuOpened = false
            try {
                val menuButton = awaitNode(test, menu)
                Log.w(PRIVATE_MENU_TAG, "menu click on window ${menuButton.windowId}")
                check(menuButton.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                awaitMenuTitle(test, menuTitle, menu, privateTab, menuButton.windowId)
                menuOpened = true
                checkPrivateMenu(test)
            } finally {
                if (menuOpened || node(test, menuTitle) != null) {
                    check(test.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
                    awaitNode(test, privateTab)
                }
                check(test.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
            }
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            closePrivateTask(test, activity, failure)
        }
    }

    // A42-12 (joint decision with dot-control, 21 Dec 2026; diagnostics only): at 0a6221c3 (tablet night) the menu click
    // was accepted and the menu title still never appeared. The logs could not show why. The click, the same 20 s wait
    // and the failure are unchanged. When the wait fails, this logs what the test can see at that moment, before any
    // Back or cleanup, and rethrows the original failure untouched, also when a diagnostic call itself fails. It logs
    // only window facts and whether the app's own three labels are shown: no page text, address or raw window title.
    private fun awaitMenuTitle(
        test: Instrumentation,
        menuTitle: String,
        menu: String,
        privateTab: String,
        clickedWindow: Int,
    ) {
        try {
            val title = awaitNode(test, menuTitle)
            Log.w(PRIVATE_MENU_TAG, "menu title shown on window ${title.windowId}")
        } catch (missing: AssertionError) {
            runCatching {
                privateMenuReport(test, menuTitle, menu, privateTab, clickedWindow).forEach { line ->
                    Log.e(PRIVATE_MENU_TAG, line)
                }
            }.onFailure { Log.e(PRIVATE_MENU_TAG, "diagnostics failed: ${it.javaClass.simpleName}") }
            throw missing
        }
    }

    private fun privateMenuReport(
        test: Instrumentation,
        menuTitle: String,
        menu: String,
        privateTab: String,
        clickedWindow: Int,
    ): List<String> {
        val automation = test.uiAutomation
        val target = test.targetContext.packageName
        fun owner(node: AccessibilityNodeInfo?): String = when (node?.packageName?.toString()) {
            null -> "none"
            target -> "app"
            else -> "other"
        }
        fun shows(node: AccessibilityNodeInfo?, label: String): Boolean = node != null &&
            node.findAccessibilityNodeInfosByText(label).any {
                it.text?.toString() == label || it.contentDescription?.toString() == label
            }
        fun labels(node: AccessibilityNodeInfo?): String = runCatching {
            "menuTitle=${shows(node, menuTitle)} menuButton=${shows(node, menu)} privateTab=${shows(node, privateTab)}"
        }.getOrElse { "labels unavailable (${it.javaClass.simpleName})" }
        fun unavailable(cause: Throwable): String = "unavailable (${cause.javaClass.simpleName})"

        val lines = mutableListOf("menu title absent after the click on window $clickedWindow")
        lines += "active root: " + runCatching {
            val root = automation.rootInActiveWindow
            "window=${root?.windowId ?: "none"} owner=${owner(root)} ${labels(root)}"
        }.getOrElse { unavailable(it) }
        val manager = test.targetContext.getSystemService(ActivityManager::class.java)
        // The Private activity runs in its own process, so its lifecycle state cannot be read from here.
        lines += "Private tasks (lifecycle state unknown): " + runCatching {
            privateTasks(checkNotNull(manager)).joinToString(" | ") { task ->
                val info = task.taskInfo
                val top = when (info.topActivity?.className) {
                    null -> "none"
                    PrivateTabsActivity::class.java.name -> "PrivateTabsActivity"
                    BrowserActivity::class.java.name -> "BrowserActivity"
                    else -> "other"
                }
                val running = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) info.isRunning.toString() else "unknown"
                "top=$top activities=${info.numActivities} running=$running"
            }.ifEmpty { "none" }
        }.getOrElse { unavailable(it) }
        lines += "Private process: " + runCatching {
            checkNotNull(manager).runningAppProcesses.orEmpty()
                .filter { it.processName.endsWith(":lemma_private") }
                .joinToString(" | ") { "pid=${it.pid} importance=${it.importance}" }
                .ifEmpty { "none" }
        }.getOrElse { unavailable(it) }
        lines += "windows: " + runCatching {
            val flags = automation.serviceInfo.flags
            automation.serviceInfo = automation.serviceInfo.apply {
                this.flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            try {
                val deadline = SystemClock.uptimeMillis() + 2_000
                var windows = automation.windows
                while (windows.isEmpty() && SystemClock.uptimeMillis() < deadline) {
                    SystemClock.sleep(100)
                    windows = automation.windows
                }
                windows.joinToString(" | ") { window ->
                    val windowRoot = runCatching { window.root }.getOrNull()
                    "id=${window.id} type=${window.type} layer=${window.layer} active=${window.isActive} " +
                        "focused=${window.isFocused} owner=${owner(windowRoot)} ${labels(windowRoot)}"
                }.ifEmpty { "none reported" }
            } finally {
                automation.serviceInfo = automation.serviceInfo.apply { this.flags = flags }
            }
        }.getOrElse { unavailable(it) }
        return lines
    }

    // A42-11 (joint decision with dot-control, 21 Dec 2026): Back leaves the Private page, but at d94f7df7 (phone day)
    // the separate Private process's PrivateTabsActivity window was still being disposed, with no window holding focus,
    // when the next suite step started. Finish only the Private task this check opened, then wait within the same 20 s
    // until the app has no Private task left and the browser it came from has focus again. If the check itself failed,
    // that failure is reported and a cleanup failure is attached to it, never put in its place.
    private fun closePrivateTask(test: Instrumentation, activity: BrowserActivity, failure: Throwable?) {
        try {
            val manager = checkNotNull(test.targetContext.getSystemService(ActivityManager::class.java))
            val deadline = SystemClock.uptimeMillis() + 20_000
            while (true) {
                val open = privateTasks(manager)
                if (open.isEmpty()) break
                if (SystemClock.uptimeMillis() >= deadline) {
                    throw AssertionError("The Private task was still open 20000 ms after the Private menu check")
                }
                open.forEach { task -> runCatching { task.finishAndRemoveTask() } }
                SystemClock.sleep(100)
            }
            while (!onUi(test) { activity.hasWindowFocus() }) {
                if (SystemClock.uptimeMillis() >= deadline) {
                    throw AssertionError("The browser did not get focus back within 20000 ms after the Private page")
                }
                SystemClock.sleep(100)
            }
            test.waitForIdleSync()
        } catch (cleanup: Throwable) {
            if (failure == null) throw cleanup
            failure.addSuppressed(cleanup)
        }
    }

    private fun privateTasks(manager: ActivityManager): List<ActivityManager.AppTask> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return emptyList()
        val name = PrivateTabsActivity::class.java.name
        return manager.appTasks.filter { task ->
            val info = runCatching { task.taskInfo }.getOrNull() ?: return@filter false
            listOf(info.baseActivity, info.topActivity, info.baseIntent?.component).any { it?.className == name }
        }
    }

    private fun checkPrivateMenu(test: Instrumentation) {
        fun scrollable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (node.isScrollable) return node
            for (index in 0 until node.childCount) {
                node.getChild(index)?.let { scrollable(it) }?.let { return it }
            }
            return null
        }
        repeat(20) {
            val sheet = privateRoot(test)
            for (label in listOf("Ask about this page", "Draw to ask")) {
                check(sheet.findAccessibilityNodeInfosByText(label).none {
                    it.text?.toString() == label || it.contentDescription?.toString() == label
                }) { "Private menu exposed $label" }
            }
            if (scrollable(sheet)?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) != true) return
            test.uiAutomation.waitForIdle(150, 3_000)
        }
        error("Could not inspect the end of the Private menu")
    }

    // rootInActiveWindow is null while the active window's accessibility connection is not ready, as it was at
    // ac9e81c2 (tablet day) while the Private process's Gecko content process was still starting. node() treats that
    // as "not yet" and waits; the menu check now waits the same 20 s for the app's own window instead of failing on
    // the first null. A root from another package never counts, so the check is no weaker than before.
    private fun privateRoot(test: Instrumentation): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + 20_000
        do {
            test.uiAutomation.rootInActiveWindow
                ?.takeIf { it.packageName?.toString() == test.targetContext.packageName }
                ?.let { return it }
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("The Private menu's window had no accessibility root for 20000 ms")
    }

    private fun node(test: Instrumentation, label: String): AccessibilityNodeInfo? {
        val root = test.uiAutomation.rootInActiveWindow ?: return null
        if (root.packageName?.toString() != test.targetContext.packageName) return null
        return root.findAccessibilityNodeInfosByText(label).firstOrNull {
            it.isVisibleToUser && (it.text?.toString() == label || it.contentDescription?.toString() == label)
        }
    }

    private fun awaitNode(test: Instrumentation, label: String): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + 20_000
        do {
            node(test, label)?.let { return it }
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("Private browser did not show $label")
    }

    private fun coldPersonalTabKeepsItsIdentity(activity: BrowserActivity, address: String) {
        val store = File.createTempFile("a26-cold-tab-", ".tabs", activity.cacheDir)
        try {
            val registry = SharedPersonalTabs(activity, "about:blank", storage = store)
            check(registry.openHostTab(address, background = true))
            val choice = registry.companionTabs().single { it.address == address }
            check(choice.id.isNotBlank() && choice.group == "ungrouped")
            check(registry.knownPage(choice.id) == null) { "Opening the chooser loaded a cold tab" }
            check(registry.companionTabs().single { it.address == address }.id == choice.id)
        } finally {
            store.delete()
        }
    }

    private fun <T : Any> await(test: Instrumentation, message: String, read: () -> T?): T {
        val deadline = SystemClock.uptimeMillis() + 25_000
        do {
            onUi(test, read)?.let { return it }
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError(message)
    }

    private fun <T> onUi(test: Instrumentation, block: () -> T): T {
        val result = FutureTask(Callable { block() })
        test.runOnMainSync(result)
        return result.get()
    }
}
