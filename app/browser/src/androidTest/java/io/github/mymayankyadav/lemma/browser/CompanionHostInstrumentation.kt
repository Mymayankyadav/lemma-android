package io.github.mymayankyadav.lemma.browser

import android.accessibilityservice.AccessibilityService
import android.app.Instrumentation
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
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
import org.mozilla.geckoview.GeckoView
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask

/** Exercises the installed host and a repeat mount of the same Gecko session on the device. */
object CompanionHostInstrumentation {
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
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    privatePageOffersNoCompanion(instrumentation, activity, address)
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

    private fun privatePageOffersNoCompanion(test: Instrumentation, activity: BrowserActivity, address: String) {
        // The actual private Activity owns a separate process. Interact with its public UI there.
        val privateTab = activity.getString(KitR.string.browser_new_private_tab)
        val menu = activity.getString(KitR.string.page_menu)
        val menuTitle = activity.getString(KitR.string.browser_menu_title)
        try {
            onUi(test) { PrivateTabsActivity.open(activity, address) }
            awaitNode(test, privateTab)
            var menuOpened = false
            try {
                check(awaitNode(test, menu).performAction(AccessibilityNodeInfo.ACTION_CLICK))
                awaitNode(test, menuTitle)
                menuOpened = true
                checkPrivateMenu(test)
            } finally {
                if (menuOpened || node(test, menuTitle) != null) {
                    check(test.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
                    awaitNode(test, privateTab)
                }
                check(test.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
            }
        } finally {
            endPrivateProcess(test)
        }
    }

    // BACK closes the Private window but leaves the :lemma_private process running with its own GeckoRuntime.
    // GeckoView has one app-wide service for each non-content child process (the GPU process among them); a
    // second runtime that asks for one is answered busy and retries without a pause, so the later steps of the
    // shard (A37Profiles, MiniKit, A35MiniV12) ran beside that flood. End the process as A37's cleanup does,
    // also after a failure, and log rather than hide the step's own failure if it does not go.
    private fun endPrivateProcess(test: Instrumentation) {
        onUi(test) { PrivateTabsActivity.stop(test.targetContext) }
        test.waitForIdleSync()
        // The stop broadcast runs in another process. Confirm its activity has left the stack,
        // including finishing records. Never log the activity list.
        test.uiAutomation.waitForIdle(150, 3_000)
        val target = test.targetContext.packageName
        val records = ParcelFileDescriptor.AutoCloseInputStream(test.uiAutomation.executeShellCommand(
            "dumpsys activity activities $target")).bufferedReader().useLines { lines ->
            lines.filter { "ActivityRecord{" in it && target in it }.toList()
        }
        check(records.any { BrowserActivity::class.java.name in it }) {
            "Could not confirm the host activity before Private cleanup"
        }
        check(records.none { PrivateTabsActivity::class.java.name in it }) {
            "The Private activity is still finishing"
        }
        if (!BrowserIdle.endProcesses("CompanionHost cleanup", ":lemma_private")) {
            Log.e("A41Companion", "CompanionHost cleanup: the Private browser process was still running after 20000 ms")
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
            val sheet = checkNotNull(test.uiAutomation.rootInActiveWindow)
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
