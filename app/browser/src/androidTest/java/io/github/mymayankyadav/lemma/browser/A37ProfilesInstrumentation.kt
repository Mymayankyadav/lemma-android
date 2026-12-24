package io.github.mymayankyadav.lemma.browser

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.ClipData
import android.content.ContentUris
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.Region
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.text.format.Formatter
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.lemma.browser.shell.MenuContext
import org.lemma.browser.shell.MenuIds
import org.lemma.browser.shell.MenuTarget
import org.lemma.browser.shell.PrivateCompanionEvent
import org.lemma.browser.shell.PrivateCompanionService
import org.lemma.browser.shell.PrivateCompanionTab
import org.lemma.browser.shell.PrivateTabsActivity
import org.lemma.browser.shell.R as KitR
import org.lemma.browser.shell.companion.PrivateCompanionLiveSession
import org.lemma.browser.shell.companion.PrivateCompanionRelay
import org.lemma.browser.shell.features.DownloadController
import org.lemma.browser.shell.omnibox.BrowserChromePreferences
import org.lemma.browser.shell.profiles.PersonalHandoff
import org.lemma.browser.shell.profiles.TabProfileKind
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** The browser fixture runs on narrow phones and tablets, once in each system theme. */
object A37ProfilesInstrumentation {
    private const val PERSONAL = "Personal, switch to Private"
    private const val PRIVATE = "Private, switch to Personal"
    private const val TAG = "A37Profiles"

    private fun handoffEnvelope() {
        fun request(name: String = "org.lemma.browser.personalHandoff") =
            Intent(PersonalHandoff.ACTION).putExtras(Bundle().apply { putBinder(name, Binder()) })
        check(PersonalHandoffReceiver.isSourceRequest(request()))
        check(!PersonalHandoffReceiver.isSourceRequest(Intent(PersonalHandoff.ACTION)))
        check(!PersonalHandoffReceiver.isSourceRequest(request().setAction(Intent.ACTION_VIEW)))
        check(!PersonalHandoffReceiver.isSourceRequest(request("foreign")))
        check(!PersonalHandoffReceiver.isSourceRequest(request().setType("text/plain")))
        check(!PersonalHandoffReceiver.isSourceRequest(request().setData(Uri.parse("https://example.invalid/"))))
        check(!PersonalHandoffReceiver.isSourceRequest(request().apply { selector = Intent(Intent.ACTION_MAIN) }))
        check(!PersonalHandoffReceiver.isSourceRequest(request().apply {
            clipData = ClipData.newPlainText("Title", "Private notebook")
        }))
        check(!PersonalHandoffReceiver.isSourceRequest(request().putExtra(Intent.EXTRA_REFERRER,
            Uri.parse("https://example.invalid/private"))))
        check(!PersonalHandoffReceiver.isSourceRequest(request().putExtra(Intent.EXTRA_REFERRER_NAME,
            "https://example.invalid/private")))
    }

    @JvmStatic fun run(test: Instrumentation) {
        handoffEnvelope()
        val context = test.targetContext
        val prefs = BrowserChromePreferences(context)
        val previous = prefs.privateByDefault
        val previousLook = prefs.v12Look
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
            val launched = mutableListOf<BrowserActivity>()
            var primary: Throwable? = null
            try {
                prefs.privateByDefault = false
                prefs.v12Look = true
                val evidence = File(context.filesDir, "a37-walk")
                check(!evidence.exists() || evidence.deleteRecursively())
                check(evidence.mkdirs())
                automation.serviceInfo = automation.serviceInfo.apply {
                    this.flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                        AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                }
                val opened = test.startActivitySync(view) as BrowserActivity
                activity = opened
                launched.add(opened)
                val screen = Screen(test, opened)
                screen.visible("A37 signed out")
                check(!PersonalHandoffReceiver.enabled(opened))
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    prefs.privateByDefault = true
                    check(!PersonalHandoffReceiver.enabled(opened))
                    test.runOnMainSync { check(BrowserActivity.personalShell()?.openPersonalAddress(url + "?seed") == true) }
                    screen.visible("A37 signed in")
                } else {
                    screen.linkRowsFollowTheSwitch(prefs, url)
                    // The registered-host journey below starts in a browser that opened with the setting on.
                    val disabledTab = screen.finishDisabledHost(url + "?read")
                    prefs.privateByDefault = true
                    val launcher = Intent(context, BrowserActivity::class.java).setAction(Intent.ACTION_MAIN)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    val enabled = test.startActivitySync(launcher) as BrowserActivity
                    activity = enabled
                    launched.add(enabled)
                    check(enabled !== opened && PersonalHandoffReceiver.enabled(enabled))
                    Screen(test, enabled).profiles(url, view, disabledTab)
                }
            } catch (failure: Throwable) {
                primary = failure
                throw failure
            } finally {
                test.runOnMainSync {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) PrivateTabsActivity.stop(context)
                    activity?.finish()
                    launched.filterNot { it.isFinishing }.forEach(Activity::finish)
                    prefs.privateByDefault = previous
                    prefs.v12Look = previousLook
                }
                automation.serviceInfo = automation.serviceInfo.apply { this.flags = flags }
                // The next step must not inherit this step's Personal shell or its Gecko views, above all
                // after a failure. Reset the tab files only once the shell is gone.
                if (!closed(test, launched)) {
                    Log.e(TAG, "A37 cleanup: the Personal browser was not destroyed within 20000 ms")
                    BrowserIdle.census("A37 cleanup")
                }
                // Stop finishes the Private activity but leaves the :lemma_private process running with its own
                // GeckoRuntime, which keeps Gecko child services the test process's runtime needs later (the
                // Mini steps then flood "different GeckoRuntime owner" and re-create their TextureView surface).
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !BrowserIdle.endProcesses("A37 cleanup", ":lemma_private")) {
                    Log.e(TAG, "A37 cleanup: the Private browser process was still running after 20000 ms")
                }
                // Bounded, and never hiding the step's own failure: the evidence goes to the log.
                val settled = BrowserIdle.tryAwait(test, "A37 cleanup", 20_000L)
                server.close()
                worker.join(3_000L)
                check(!worker.isAlive)
                BrowserEntryInstrumentation.resetFixturePersonalTabs(context)
                check(settled || primary != null) { "A37 cleanup: main thread not idle after 20000 ms" }
            }
        }
    }

    private fun closed(test: Instrumentation, activities: List<BrowserActivity>): Boolean {
        val deadline = SystemClock.elapsedRealtime() + 20_000
        do {
            var closed = false
            test.runOnMainSync {
                closed = activities.all { it.isDestroyed } && BrowserActivity.personalShell() == null
            }
            if (closed) return true
            SystemClock.sleep(75)
        } while (SystemClock.elapsedRealtime() < deadline)
        return false
    }

    private class Screen(val test: Instrumentation, val activity: BrowserActivity) {
        private fun <T> await(label: String, read: () -> T?): T = await(label, { "" }, read)

        private fun <T> await(label: String, details: () -> String, read: () -> T?): T {
            val deadline = SystemClock.elapsedRealtime() + 20_000
            do {
                read()?.let { return it }
                SystemClock.sleep(75)
            } while (SystemClock.elapsedRealtime() < deadline)
            error("A37 did not reach $label${details()}")
        }

        private fun find(label: String, matches: (AccessibilityNodeInfo) -> Boolean) = await(label) { lookup(matches) }

        private fun lookup(matches: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
            val automation = test.uiAutomation
            if (Build.VERSION.SDK_INT >= 34) automation.clearCache()
            // The keyboard can own the active window while a Private editor is visible.
            return automation.windows.asSequence().filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                .sortedByDescending { it.layer }
                .mapNotNull { it.root }.filter { it.packageName?.toString() == activity.packageName }
                .firstNotNullOfOrNull { search(it, matches) }
        }

        private fun search(node: AccessibilityNodeInfo, matches: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
            if (node.isVisibleToUser && matches(node)) return node
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                search(child, matches)?.let { return it }
            }
            return null
        }

        fun visible(label: String) = when (label) {
            PERSONAL, PRIVATE -> toolbarControl(KitR.id.b49_profile_switch, label, label)
            else -> find(label) { it.text?.toString() == label || it.contentDescription?.toString() == label }
        }

        // Only after the toolbar wait fails. A shown view may have a transparent ancestor, or
        // Android may mark its exported node invisible after clipping against higher windows.
        // Compare the snapshots by window ID. Never report page text or window titles.
        private fun toolbarEvidence(id: Int, mode: String?, exported: AccessibilityNodeInfo?): String {
            val remote = exported?.let { Rect().also(it::getBoundsInScreen) }
            var local: AccessibilityNodeInfo? = null
            var transparent = false
            var transition = false
            var personal = "missing"
            var siblingVisible: Boolean? = null
            fun inspectPersonal() {
                val view = activity.findViewById<View>(id) ?: return
                local = view.createAccessibilityNodeInfo()
                var ancestor: View? = view
                while (ancestor != null) {
                    if (ancestor.alpha <= 0f) transparent = true
                    if (Build.VERSION.SDK_INT >= 29 && ancestor.transitionAlpha <= 0f) transition = true
                    ancestor = ancestor.parent as? View
                }
                val bounds = Rect()
                val shown = view.getGlobalVisibleRect(bounds)
                val otherId = if (id == KitR.id.browser_ask) KitR.id.b49_profile_switch else KitR.id.browser_ask
                siblingVisible = activity.findViewById<View>(otherId)?.createAccessibilityNodeInfo()?.isVisibleToUser
                val bars = if (Build.VERSION.SDK_INT >= 30)
                    view.rootWindowInsets?.getInsets(WindowInsets.Type.systemBars()) else null
                fun placement(target: View?): String {
                    if (target == null) return "absent"
                    val position = IntArray(2)
                    target.getLocationInWindow(position)
                    return "y=${position[1]},topPadding=${target.paddingTop}"
                }
                val host = activity.findViewById<android.view.ViewGroup>(android.R.id.content)?.getChildAt(0)
                personal = "focus=${activity.hasWindowFocus()} attached=${view.isAttachedToWindow} " +
                    "shown=${view.isShown} enabled=${view.isEnabled} visible=$shown bounds=$bounds " +
                    "modeMatches=${mode == null || view.contentDescription?.toString() == mode} bars=$bars " +
                    "host=${placement(host)} shell=${placement(BrowserActivity.personalShell())}"
            }
            test.runOnMainSync {
                // A stale view must not raise an exception on the application's main thread.
                try { inspectPersonal() } catch (_: Exception) { personal = "unavailable" }
            }
            val same = local != null && exported != null && local?.windowId == exported.windowId
            var windowDetails = ""
            val region = if (Build.VERSION.SDK_INT >= 30 && exported != null && remote != null) {
                val windows = try { test.uiAutomation.windows } catch (_: Exception) { emptyList() }
                val target = windows.singleOrNull { it.id == exported.windowId }
                target?.let {
                    val remaining = Region().also(it::getRegionInScreen)
                    fun describe(window: AccessibilityWindowInfo, area: Region) =
                        "id=${window.id} type=${window.type} layer=${window.layer} bounds=${area.bounds}"
                    val targetDetails = describe(it, remaining)
                    var count = 0
                    val higher = mutableListOf<String>()
                    for (other in windows) {
                        if (other.displayId == it.displayId && other.layer > it.layer &&
                            other.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) {
                            val area = Region().also(other::getRegionInScreen)
                            if (Region(area).op(remote, Region.Op.INTERSECT)) {
                                count++
                                if (higher.size < 4) higher.add(describe(other, area))
                            }
                            remaining.op(area, Region.Op.DIFFERENCE)
                        }
                    }
                    windowDetails = " target=[$targetDetails] intersecting=$count higher=$higher"
                    "reject=${remaining.quickReject(remote)} center=${remaining.contains(remote.centerX(), remote.centerY())}"
                }
            } else null
            val nativeBounds = local?.let { Rect().also(it::getBoundsInScreen) }
            return "local=${local?.isVisibleToUser} exported=${exported?.isVisibleToUser} sameWindow=$same " +
                "zeroAlpha=$transparent zeroTransition=$transition ${region ?: "region=unknown"} " +
                "siblingVisible=$siblingVisible localRect=$nativeBounds exportedRect=$remote " +
                "modeMatches=${mode == null || exported?.contentDescription?.toString() == mode} PersonalView=[$personal]$windowDetails"
        }

        // The shell replaces the profile button when the selected tab changes. Ask Android for
        // the native ID directly, without enumerating a changing Gecko subtree to reach the row.
        private fun toolbarControl(id: Int, label: String, mode: String? = null): AccessibilityNodeInfo {
            val name = activity.resources.getResourceName(id)
            val started = SystemClock.elapsedRealtime()
            var polls = 0
            var roots = 0
            var found = 0
            var visible = 0
            var lastMatch: AccessibilityNodeInfo? = null
            fun details(): String {
                val elapsed = SystemClock.elapsedRealtime() - started
                val evidence = try { toolbarEvidence(id, mode, lastMatch) } catch (_: Exception) { "probe=unavailable" }
                return " after ${elapsed}ms polls=$polls lastRoots=$roots idMatches=$found visibleNodes=$visible $evidence"
            }
            return await(label, ::details) {
                polls++
                roots = 0
                found = 0
                visible = 0
                lastMatch = null
                val automation = test.uiAutomation
                if (Build.VERSION.SDK_INT >= 34) automation.clearCache()
                val active = automation.rootInActiveWindow?.takeIf {
                    it.window?.type == AccessibilityWindowInfo.TYPE_APPLICATION
                }
                // The keyboard can own the active window during a Private edit.
                val applications = automation.windows.asSequence()
                    .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                    .sortedByDescending { it.layer }.mapNotNull { it.root }
                (sequenceOf(active).filterNotNull() + applications)
                    .filter { it.packageName?.toString() == activity.packageName }
                    .distinctBy { it.windowId }
                    .firstNotNullOfOrNull { root ->
                        roots++
                        root.findAccessibilityNodeInfosByViewId(name).firstOrNull { node ->
                            if (node.viewIdResourceName != name) return@firstOrNull false
                            found++
                            lastMatch = node
                            if (!node.isVisibleToUser) return@firstOrNull false
                            visible++
                            mode == null || node.contentDescription?.toString() == mode
                        }
                    }
            }
        }

        private fun press(label: String, long: Boolean = false) =
            press(Rect().also(visible(label)::getBoundsInScreen), long)

        /**
         * Answers how long the finger was down, and how long the browser took to accept its going down and up. With
         * [until], the one finger stays down until that is true, 5 seconds at most.
         */
        private fun press(bounds: Rect, long: Boolean = false, until: (() -> Boolean)? = null): String {
            check(!bounds.isEmpty) { "The target to press has no size" }
            fun now() = SystemClock.elapsedRealtime()
            val before = now()
            val down = SystemClock.uptimeMillis()
            fun touch(action: Int) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                    bounds.exactCenterX(), bounds.exactCenterY(), 0)
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                try {
                    check(test.uiAutomation.injectInputEvent(event, true)) { "Android refused the touch at $bounds" }
                } finally { event.recycle() }
            }
            touch(MotionEvent.ACTION_DOWN)
            val accepted = now()
            val lifted: Long
            try {
                if (until != null) {
                    while (now() - accepted < 5_000 && !until()) SystemClock.sleep(75)
                } else if (long) SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 300L)
            } finally {
                lifted = now()
                touch(MotionEvent.ACTION_UP)
            }
            return "down=${accepted - before}ms held=${lifted - accepted}ms up=${now() - lifted}ms"
        }

        private data class Rest(val window: Int, val page: Rect?, val target: Rect)

        /**
         * One long press after an address was typed: the keyboard is gone, the window with [label] has the focus, and the
         * page and [label] lie where they lay one reading before. Gecko opens the menu from a timer on the browser's main
         * thread while the finger is down, and a slow device hands the page its touch late, so the finger stays until
         * [menu] shows, as a person's does. A press that comes to nothing fails here and says what was on the screen.
         */
        private fun longPressAtRest(label: String, menu: String) {
            var seen = ""
            fun read(): Rest? {
                val started = SystemClock.elapsedRealtime()
                val automation = test.uiAutomation
                if (Build.VERSION.SDK_INT >= 34) automation.clearCache()
                val windows = automation.windows
                val keyboard = windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                val front = windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused }
                val root = front?.root?.takeIf { it.packageName?.toString() == activity.packageName }
                val node = root?.let { top ->
                    search(top) { it.text?.toString() == label || it.contentDescription?.toString() == label }
                }
                // Gecko names its view and the documents in it WebView. The outermost one is the view.
                val page = generateSequence(node) { it.parent }
                    .lastOrNull { it.className?.toString() == "android.webkit.WebView" }?.let { Rect().also(it::getBoundsInScreen) }
                val target = node?.let { Rect().also(it::getBoundsInScreen) }
                // Only the image page of this test says what became of the press.
                val told = root?.let { top -> search(top) { it.text?.startsWith("A37 press: ") == true } }?.text
                seen = "keyboard=$keyboard focusedWindow=${front?.id} ours=${root != null} target=$target page=$page told=$told " +
                    "windows=${windows.map { "${it.id}/type${it.type}/layer${it.layer}" }} " +
                    "readIn=${SystemClock.elapsedRealtime() - started}ms"
                return if (front == null || target == null || target.isEmpty || keyboard) null else Rest(front.id, page, target)
            }
            var previous: Rest? = null
            val rest = await("$label at rest", { " ($seen)" }) {
                val current = read()
                val settled = current?.takeIf { it == previous }
                previous = current
                settled
            }
            val before = seen
            val shown = { lookup { it.text?.toString() == menu || it.contentDescription?.toString() == menu } }
            val times = press(rest.target, long = true) { shown() != null }
            await(menu, {
                val now = runCatching { read(); seen }.getOrElse { "unavailable" }
                " after one long press ($times); before: $before; now: $now"
            }, shown)
        }

        private data class SignInTarget(val window: Int, val status: Rect, val link: Rect)

        // The original Private tab and the new child both expose the fixture link. Do not
        // take its coordinates from a background window during the Personal hand-off.
        private fun privateRoot(): AccessibilityNodeInfo? {
            val automation = test.uiAutomation
            if (Build.VERSION.SDK_INT >= 34) automation.clearCache()
            val window = automation.windows.firstOrNull {
                it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isActive && it.isFocused
            } ?: return null
            val root = window.root?.takeIf { it.packageName?.toString() == activity.packageName } ?: return null
            val name = activity.resources.getResourceName(KitR.id.b49_profile_switch)
            return root.takeIf {
                it.findAccessibilityNodeInfosByViewId(name).any { node ->
                    node.windowId == window.id && node.isVisibleToUser && node.viewIdResourceName == name &&
                        node.contentDescription?.toString() == PRIVATE
                }
            }
        }

        private fun signInPrivateChild() {
            fun marker(root: AccessibilityNodeInfo, label: String) = search(root) {
                it.windowId == root.windowId && (it.text?.toString() == label || it.contentDescription?.toString() == label)
            }
            var previous: SignInTarget? = null
            var state = ""
            val target = await("Sign in for this test", { " ($state)" }) {
                val root = privateRoot()
                val status = root?.let { marker(it, "A37 signed out") }
                val link = root?.let { marker(it, "Sign in for this test") }
                val current = if (root != null && status != null && link != null && link.isEnabled) {
                    SignInTarget(root.windowId, Rect().also(status::getBoundsInScreen), Rect().also(link::getBoundsInScreen))
                        .takeUnless { it.status.isEmpty || it.link.isEmpty || Rect.intersects(it.status, it.link) }
                } else null
                state = "focusedPrivate=${root != null} signedOut=${status != null} link=${link != null} target=$current"
                val settled = current?.takeIf { it == previous }
                previous = current
                settled
            }
            press(target.link)
            await("A37 signed in on Private child", { " (tap=$target $state)" }) {
                val root = privateRoot()
                val same = root?.takeIf { it.windowId == target.window }
                state = "focusedPrivate=${root != null} sameWindow=${same != null}"
                same?.let {
                    marker(it, "A37 signed in") ?: run {
                        val out = marker(it, "A37 signed out") != null
                        val inconsistent = marker(it, "A37 inconsistent storage") != null
                        state += " signedOut=$out inconsistent=$inconsistent"
                        null
                    }
                }
            }
        }

        private fun write(node: AccessibilityNodeInfo, text: String) {
            check(node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            })) { "The field did not take the text \"$text\"" }
        }

        private fun byId(id: Int, label: String) = find(label) {
            it.viewIdResourceName == activity.resources.getResourceName(id)
        }

        private fun navigate(address: String) {
            if (lookup { it.viewIdResourceName == activity.resources.getResourceName(KitR.id.browser_address) } == null)
                pressById(KitR.id.browser_omnibox, "address field")
            val editor = byId(KitR.id.browser_address, "address editor")
            write(editor, address)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R ||
                !editor.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) {
                test.sendKeyDownUpSync(KeyEvent.KEYCODE_ENTER)
            }
            BrowserIdle.await(test, "A37 navigation")
        }

        private fun pressById(id: Int, label: String) {
            check(byId(id, label).performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "The $label did not take the click" }
        }

        private class StarRow(val mode: AccessibilityNodeInfo, val star: AccessibilityNodeInfo) {
            val modeBounds = Rect().also(mode::getBoundsInScreen)
            val starBounds = Rect().also(star::getBoundsInScreen)
            fun sameGeometry(other: StarRow?) = other != null && other.mode.windowId == mode.windowId &&
                other.star.windowId == star.windowId && other.modeBounds == modeBounds && other.starBounds == starBounds
        }

        private fun starRow(profile: String) = StarRow(
            toolbarControl(KitR.id.b49_profile_switch, "profile switch", profile),
            toolbarControl(KitR.id.browser_ask, "star"))

        private fun checkBesideStar(profile: String, row: StarRow) {
            val mode = row.mode
            val star = row.star
            check(mode.contentDescription?.toString() == profile) {
                "The profile switch says ${mode.contentDescription}, not $profile"
            }
            check(mode.windowId == star.windowId) { "A37 profile switch and star are in different windows" }
            val modeBounds = row.modeBounds
            val starBounds = row.starBounds
            val minimum = (48f * activity.resources.displayMetrics.density).toInt()
            for (bounds in listOf(modeBounds, starBounds)) {
                check(bounds.width() >= minimum && bounds.height() >= minimum) { "A37 chrome target is below 48dp" }
            }
            val tolerance = (8f * activity.resources.displayMetrics.density).toInt()
            check(modeBounds.right <= starBounds.left + 1 && starBounds.left - modeBounds.right <= tolerance &&
                kotlin.math.abs(modeBounds.centerY() - starBounds.centerY()) <= 1) {
                "The profile switch is not immediately beside the star: $modeBounds / $starBounds"
            }
        }

        // The Kit rebuilds this row when the selected tab changes (setProfileSwitch), and the Private
        // star goes from GONE to VISIBLE when the Companion host binds. Until the next layout pass the
        // star keeps the slot the switch used while the star was gone, so both nodes report the same
        // bounds. Measure a finished layout: the same geometry in two samples in a row, passing the
        // unchanged checks. A layout that never settles fails at the usual deadline with the samples.
        private fun besideStar(profile: String) {
            visible(profile)
            val deadline = SystemClock.elapsedRealtime() + 20_000
            val seen = LinkedHashSet<String>()
            var samples = 0
            var previous: StarRow? = null
            while (true) {
                val row = starRow(profile)
                samples++
                if (seen.size < 6) seen.add("${row.modeBounds}/${row.starBounds}")
                val passes = runCatching { checkBesideStar(profile, row) }.isSuccess
                if (passes && row.sameGeometry(previous)) {
                    if (samples > 2) {
                        Log.w(TAG, "besideStar $profile settled after $samples samples ${row.modeBounds}/${row.starBounds} " +
                            "seen=$seen")
                    }
                    return
                }
                previous = if (passes) row else null
                if (SystemClock.elapsedRealtime() >= deadline) {
                    Log.e(TAG, "besideStar $profile did not settle: samples=$samples seen=$seen")
                    checkBesideStar(profile, row)
                    error("A37 profile switch and star did not hold one layout for two samples: " +
                        "samples=$samples seen=$seen")
                }
                SystemClock.sleep(75)
            }
        }

        private fun picture(name: String) {
            val bitmap = checkNotNull(test.uiAutomation.takeScreenshot()) { "No A37 device screenshot" }
            try {
                File(activity.filesDir, "a37-walk/$name.png").outputStream().use {
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) { "The picture $name was not written" }
                }
            } finally { bitmap.recycle() }
        }

        private fun done(scene: String) {
            picture("a37-$scene")
            test.sendStatus(0, Bundle().apply {
                putString(Instrumentation.REPORT_KEY_STREAMRESULT, "A37-DONE-$scene\n")
            })
        }

        private fun editedNote(value: String) {
            // Gecko exposes the fixture input's DOM id through viewIdResourceName.
            val notes = find("Field notes") { it.isEditable && it.viewIdResourceName == "notes" }
            write(notes, value)
            visible("A37 note edited")
        }

        private fun openPersonal(address: String, label: String) {
            var opened: Boolean? = null
            test.runOnMainSync { opened = BrowserActivity.personalShell()?.openPersonalAddress(address) }
            check(opened == true) { "Personal did not open $label: ${if (opened == null) "no browser" else "refused"}" }
        }

        private fun selectedPersonalId(address: String): String = await("selected Personal notebook") {
            var id: String? = null
            test.runOnMainSync {
                val selected = BrowserActivity.personalShell()?.selectedPersonalTab()
                if (activity.hasWindowFocus() && selected?.address == address) id = selected.id
            }
            id
        }

        /** A52: the switch changes the link rows and the Menu of this open browser and leaves its page alone. */
        fun linkRowsFollowTheSwitch(prefs: BrowserChromePreferences, url: String) {
            val before = selectedPersonalId(url + "?read")
            val shell = checkNotNull(BrowserActivity.personalShell())
            val link = MenuContext(MenuTarget.LINK, isPrivate = false, linkUrl = url)
            for (on in listOf(true, false, true, false)) {
                prefs.privateByDefault = on
                await("link rows with new tabs in Private ${if (on) "on" else "off"}") {
                    var kinds = emptySet<TabProfileKind?>()
                    test.runOnMainSync {
                        kinds = shell.menuRegistry.actions(link).filter { it.id == MenuIds.OpenLinkNewTab ||
                            it.id == MenuIds.OpenLinkPrivateTab }.map { it.destination }.toSet()
                    }
                    true.takeIf { kinds == if (on) setOf(TabProfileKind.PERSONAL, TabProfileKind.PRIVATE) else setOf(null) }
                }
            }
            check(BrowserActivity.personalShell() === shell && selectedPersonalId(url + "?read") == before) {
                "The switch replaced the open browser or its page"
            }
            visible("A37 signed out")
        }

        /** A52: with the switch on, a link on Lemma's own screens still opens Personal, and Android keeps no address. */
        private fun ownLink(address: String) {
            check(BrowserEntry.open(test.targetContext, address)) { "Lemma's own link did not start the browser" }
            selectedPersonalId(address)
            visible(PERSONAL)
            visible("A37 signed in")
            test.runOnMainSync {
                check(activity.intent.action == Intent.ACTION_MAIN && activity.intent.data == null &&
                    activity.intent.extras?.isEmpty != false) { "The Intent kept the address of an own link" }
            }
        }

        fun finishDisabledHost(address: String): String {
            val id = selectedPersonalId(address)
            test.runOnMainSync { activity.finish() }
            await("disabled Personal browser to close") {
                var closed = false
                test.runOnMainSync { closed = activity.isDestroyed && BrowserActivity.personalShell() == null }
                true.takeIf { closed }
            }
            return id
        }

        /** The selected Personal tab: its id, and whether it shows a page. Null without a browser or a tab. */
        private fun selectedTab(): Pair<String, Boolean>? {
            var tab: Pair<String, Boolean>? = null
            test.runOnMainSync {
                val shell = BrowserActivity.personalShell()
                tab = shell?.selectedOrdinaryTabId()?.let { it to (shell.selectedPersonalTab() != null) }
            }
            return tab
        }

        private fun blankPersonalId(label: String, known: Set<String>): String {
            // The host can regain focus before the Private source confirms the reserved blank. Until then an
            // older blank can still be selected, so wait for one that this step has not seen.
            var seen: Pair<String, Boolean>? = null
            fun selected() = seen?.let { (id, page) ->
                "${if (id in known) "the earlier" else "the new"} tab $id with ${if (page) "a page" else "no page"}"
            } ?: "no tab"
            val id = await(label, { ": Personal selected ${selected()}" }) {
                seen = selectedTab()
                seen?.takeUnless { (id, page) -> page || id in known }?.first
            }
            visible(PERSONAL)
            byId(KitR.id.new_tab_search, label)
            seen = selectedTab()
            check(seen == id to false) { "At $label Personal left the new blank $id and selected ${selected()}" }
            return id
        }

        /** A37 checks the registered-host layout. Only the self-targeting test APK owns this
         * process. Keep real foreground admission and only count session lifetimes and sends. */
        @android.annotation.TargetApi(29)
        private fun withPrivateProfileHost(observe: () -> Unit) {
            val context = test.targetContext
            check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) { "The profile host needs Android 10" }
            check(context.packageName == "io.github.mymayankyadav.lemma.browser.test" &&
                Application.getProcessName() == context.packageName) {
                "The profile host runs in ${Application.getProcessName()} of ${context.packageName}"
            }
            val opened = AtomicInteger()
            val closed = AtomicInteger()
            val sends = AtomicInteger()
            val host = object : PrivateCompanionRelay {
                override fun open(tab: PrivateCompanionTab, receive: (String) -> Unit): PrivateCompanionLiveSession {
                    opened.incrementAndGet()
                    return object : PrivateCompanionLiveSession {
                        override val canStartTask = false
                        override fun canReadPage(origin: String) = false
                        override fun send(event: PrivateCompanionEvent): Boolean {
                            sends.incrementAndGet()
                            return false
                        }
                        override fun close() { closed.incrementAndGet() }
                    }
                }
            }
            try {
                PrivateCompanionService.installRelay(context, host, askOffForSite = { true }).use {
                    observe()
                }
            } finally {
                check(sends.get() == 0) { "Profile layout attempted a Private Companion send" }
                check(closed.get() == opened.get()) { "Profile layout kept a Private Companion session" }
            }
            check(opened.get() > 0) { "No visible Private tab reached the profile host" }
        }

        @android.annotation.TargetApi(29)
        fun profiles(url: String, outside: Intent, disabledTab: String) {
            // An enabled external VIEW belongs to Private. Keep that intent for the later
            // isolation check and seed the two Personal witnesses through the native shell.
            await("enabled Personal browser") {
                var ready = false
                test.runOnMainSync {
                    ready = activity.hasWindowFocus() && BrowserActivity.personalShell()?.isAttachedToWindow == true
                }
                true.takeIf { ready }
            }
            openPersonal(url + "?read", "the first Personal page")
            val initial = selectedPersonalId(url + "?read")
            check(initial != disabledTab) { "The first Personal page reused the tab of the earlier browser" }
            visible("A37 signed out")
            openPersonal(url + "?seed", "the signed-in Personal page")
            visible(PERSONAL)
            visible("A37 signed in")
            val seeded = selectedPersonalId(url + "?seed")
            check(seeded != initial && seeded != disabledTab) { "The signed-in page reused an earlier tab: $seeded" }
            besideStar(PERSONAL)
            picture("a37-switch-personal")
            press("Open field map")
            visible("Field map")
            visible("A37 signed in")
            visible("A37 popup opener")
            done("popup")
            test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            visible("Field notebook")
            visible(PERSONAL)
            var listed = false
            test.runOnMainSync { listed = BrowserActivity.personalShell()?.openTabSwitcher() != null }
            check(listed) { "No Personal browser for its tab list" }
            withPrivateProfileHost {
                var pressed: Boolean? = null
                test.runOnMainSync { pressed = activity.findViewById<View>(KitR.id.tab_switcher_add)?.performClick() }
                check(pressed == true) { "The plus of the tab list: ${if (pressed == null) "missing" else "no click"}" }
                visible(PRIVATE)
                byId(KitR.id.new_tab_search, "blank Private tab from Personal plus")
                navigate(url + "?read")
                visible(PRIVATE)
                visible("A37 signed out")
                besideStar(PRIVATE)
                picture("a37-switch-private")
            }
            done("plus")
            longPressAtRest("Read my notebook", menu = "Open in new tab, Private")
            visible("Open in new tab in group, Private")
            press("Open in Personal tab, Personal")
            visible(PERSONAL)
            // The seed already says signed in with no referrer. Returning to it, or
            // reusing the first read tab, must not count as a successful transfer.
            val transferred = selectedPersonalId(url + "?read")
            check(transferred != seeded && transferred != initial && transferred != disabledTab) {
                "The hand-off reused a Personal tab"
            }
            visible("A37 signed in")
            visible("A37 no referrer")
            done("transfer")
            // Retain the original isolated writer regression in addition to the real Private network journey below.
            writerRegression()
            val kept = selectedPersonalId(url + "?read")
            check(kept == transferred) { "Saving an image changed the Personal tab from $transferred to $kept" }
            press("Read my notebook", long = true)
            visible("Open in new tab, Personal")
            visible("Open in new tab in group, Personal")
            done("badges")
            press("Open in private tab, Private")
            visible(PRIVATE)
            visible("A37 signed out")
            signInPrivateChild()
            // A fresh public VIEW gets a new private context even with a signed-in Private child.
            activity.startActivity(outside)
            visible(PRIVATE)
            visible("A37 signed out")
            editedNote("Keep my note")
            press(PRIVATE)
            press("Stay")
            find("preserved edit") { it.isEditable && it.text?.toString() == "Keep my note" }
            press(PRIVATE)
            press("Switch to Personal")
            val before = setOf(disabledTab, initial, seeded, transferred)
            val replacement = blankPersonalId("blank Personal replacement", before)
            check(replacement !in before) { "The switch to Personal reused the tab $replacement" }

            openPersonal(url + "?read", "the Personal page to edit")
            visible("A37 signed in")
            val edited = selectedPersonalId(url + "?read")
            editedNote("Keep my Personal note")
            press(PERSONAL)
            press("Stay")
            find("preserved Personal edit") { it.isEditable && it.text?.toString() == "Keep my Personal note" }
            press(PERSONAL)
            withPrivateProfileHost {
                press("Switch to Private")
                visible(PRIVATE)
                byId(KitR.id.new_tab_search, "blank Private replacement")
                besideStar(PRIVATE)
            }
            press(PRIVATE)
            // The page has moved to Private, so Personal shows the replacement, a blank, until the new one comes.
            val used = before + replacement + edited
            val fresh = blankPersonalId("fresh Personal after replacement", used)
            check(fresh !in used) { "The second switch to Personal reused the tab $fresh" }
            done("switch")
            savePrivateImage(url)
            ownLink(url + "?read&own")
        }

        @android.annotation.TargetApi(29)
        private fun writerRegression() {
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

        @android.annotation.TargetApi(29)
        private fun savePrivateImage(url: String) {
            A37ImageLoopback().use { image ->
                val resolver = activity.contentResolver
                val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
                val history = File(activity.noBackupFilesDir, "lemma-downloads")
                val before = history.takeIf(File::isFile)?.readBytes()
                val downloads = DownloadController.forContext(activity)
                fun published(): Uri? = resolver.query(collection,
                    arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.MIME_TYPE),
                    "${MediaStore.Downloads.DISPLAY_NAME} = ? AND ${MediaStore.Downloads.IS_PENDING} = 0",
                    arrayOf(image.name), null)?.use { rows ->
                    if (!rows.moveToFirst()) null else {
                        check(rows.count == 1 && rows.getString(1) == "image/png")
                        ContentUris.withAppendedId(collection, rows.getLong(0))
                    }
                }
                check(published() == null)
                try {
                    test.runOnMainSync { PersonalHandoffReceiver.openPrivate(activity, url + "?read") }
                    visible(PRIVATE)
                    visible("A37 signed out")
                    val pinned = CompletableFuture<Boolean>()
                    val receipt = A37PrivatePinReceipt(Handler(Looper.getMainLooper())) {
                        pinned.complete(it == Activity.RESULT_OK)
                    }
                    activity.sendBroadcast(Intent("io.github.mymayankyadav.lemma.browser.test.A37_PIN_PRIVATE_FIXTURE")
                        .setClassName(activity.packageName, A37PrivateFixtureReceiver::class.java.name)
                        .putExtra("page", image.address).putExtra("certificate", image.certificateEncoding())
                        .putExtra("receipt", receipt))
                    check(pinned.get(10, TimeUnit.SECONDS)) { "The real Private session did not accept its exact fixture leaf" }
                    navigate(image.address)
                    visible("A37 HTTPS image loaded")
                    check(image.imageRequests.get() > 0) { "The Private page did not fetch its HTTPS image" }
                    longPressAtRest("A37 notebook image", menu = "Image options")
                    visible("Open image in new tab, Private")
                    press("Download image")
                    visible("Save to this device?")
                    visible(activity.getString(KitR.string.b49_save_details, image.name,
                        Formatter.formatFileSize(activity, image.image.size.toLong())))
                    picture("a37-save-prompt")
                    press("Save image")
                    val saved = await("actual Private HTTPS image in Downloads", ::published)
                    check(resolver.openInputStream(saved)?.use { it.readBytes().contentEquals(image.image) } == true)
                    test.runOnMainSync { PrivateTabsActivity.stop(activity) }
                    await("closed Private window") {
                        var focused = false
                        test.runOnMainSync { focused = activity.hasWindowFocus() }
                        true.takeIf { focused }
                    }
                    check(published() == saved) { "Closing Private removed the saved image" }
                    check(resolver.openInputStream(saved)?.use { it.readBytes().contentEquals(image.image) } == true)
                    check(downloads.records().none { it.name == image.name }) { "Private save entered Personal Downloads" }
                    check(before.contentEquals(history.takeIf(File::isFile)?.readBytes()))
                    done("save")
                } finally {
                    test.runOnMainSync { PrivateTabsActivity.stop(activity) }
                    published()?.let { check(resolver.delete(it, null, null) == 1) }
                }
            }
        }
    }
}
