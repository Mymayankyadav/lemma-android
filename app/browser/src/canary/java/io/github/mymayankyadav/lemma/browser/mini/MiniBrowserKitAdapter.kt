package io.github.mymayankyadav.lemma.browser.mini

import android.app.Activity
import android.app.KeyguardManager
import android.view.KeyEvent
import android.view.View
import io.github.mymayankyadav.lemma.browser.BrowserEntry
import io.github.mymayankyadav.lemma.browser.mini.MiniBrowserKit.Frame
import io.github.mymayankyadav.lemma.browser.mini.MiniBrowserKit.Layout
import io.github.mymayankyadav.lemma.browser.mini.MiniBrowserKit.Mode
import io.github.mymayankyadav.lemma.browser.mini.MiniBrowserKit.Size
import io.github.mymayankyadav.lemma.browser.mini.MiniBrowserKit.Snapshot
import org.json.JSONObject
import org.lemma.browser.core.InstalledDriveRuntime
import org.lemma.browser.shell.PersonalAddressOverlay
import org.lemma.browser.shell.PrivateTabsActivity
import org.lemma.browser.shell.SharedPersonalTabs
import org.mozilla.geckoview.GeckoView
import java.lang.reflect.InvocationHandler
import java.util.UUID
import java.util.concurrent.CompletionStage
import java.util.function.Consumer

/** The Android host owns the tab list, the Activity transitions, and the authorized Watch attachment. */
internal class MiniBrowserKitAdapter private constructor(
    private val activity: Activity,
    private val host: MiniBrowserKit.Host,
) : MiniBrowserKit {
    /** B34's relay boundary for owner messages, audited replies, and OS-L46 uploads. */
    internal interface CompanionTransport {
        fun sendOwnerMessage(session: UUID, question: String, captures: List<UUID>): CompletionStage<Unit>
        fun observeSay(session: UUID, receive: (JSONObject) -> Unit): AutoCloseable
        fun uploadCapture(capture: JSONObject, jpeg: ByteArray?): CompletionStage<UUID>
        fun createTurn(turn: JSONObject): CompletionStage<String>
    }

    private val tabs = PersonalBrowserSession.registry(activity)
    private var selectedPageId: String? = null
    private var page: Any? = null
    private var selectedSnapshot: Any? = null
    private var fullId: String? = null
    private var returnMode = Mode.DOCK_BOTTOM
    private var adjacent = false
    private var fullLaunchOk = false
    private var visible = false
    private var focused = false
    private var locked = false
    private var obscured = false
    private var closed = false
    private var rebuilding = false
    private data class Parked(val ids: List<String>, val active: String?, val closed: Boolean)
    private var parked: Parked? = null
    private var membershipBeforeFull: List<String>? = null
    private var previousMembers = emptyList<String>()
    private val selectionReader = MiniSelection()
    private val watch: MiniWatchConnection = MiniWatchConnection(
        activity, ::watchWorkspacePresent, ::watchMayRead, ::selectedAddress,
        ::bindWatch, ::resumeKitWatch, ::pauseKitWatch, ::detachKitWatch,
    )
    private val drive: MiniDriveHandoff = MiniDriveHandoff(
        activity, ::selectedAddress, ::watchVisible, ::currentMiniId,
    ) { watch.end() }
    private val kitHost = InvocationHandler { proxy, method, raw ->
        val args = raw ?: emptyArray()
        when (method.name) {
            "equals" -> proxy === args.firstOrNull()
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> "Android Personal browser host"
            "createPersonalTab" -> tabs.create(args[0] as String)?.let(::handle)
            "openPrivateLink" -> PrivateTabsActivity.open(activity, args[0] as String)
            "openInFull" -> openFull(tabId(args[0]))
            "onMiniPageChanged" -> {
                val nextId = args[0] as String?
                invalidateSelectionOnPageChange(nextId, args[1])
                selectedPageId = nextId
                page = args[1]
                publish()
            }
            "onMiniTabEvicted" -> Unit // B39 has already returned it to the ordinary full view.
            "onMiniLayoutChanged" -> Unit // The controller snapshot includes the same layout.
            "onMiniPictureInPictureChanged" -> host.onPictureInPictureChanged(args[0] as Boolean)
            "focusWorkspace" -> host.focusWorkspace()
            "presentationFor" -> presentation(tabs.page(tabId(args[0])))
            "playbackFor" -> playback(tabs.page(tabId(args[0])))
            "getAskTutor" -> if (host.canFocusTutor()) host::focusTutor else null
            "getOpenFullDrive" -> { handoff: Any -> drive.open(B39.call(handoff, "getTaskId") as String) }
            "driveTaskFor" -> tabs.page(tabId(args[0]))?.let { entry ->
                entry.id.takeIf { entry.address?.startsWith("https://") == true }
            }
            else -> error("Unknown B39 host callback ${method.name}")
        }
    }
    private val kit: View = B39.view(activity, kitHost, { parent, request ->
        B39.sharedOmnibox(activity, parent, request) {
            members().mapNotNull { id -> tabs.knownPage(id)?.let { B39.OmniboxTab(id, it.address.orEmpty(), it.title) } }
        } ?: run {
            @Suppress("UNCHECKED_CAST")
            val navigate = B39.call(request, "getNavigate") as (String) -> Boolean
            PersonalAddressOverlay.open(activity, parent, B39.call(request, "getAddress") as String, navigate)
        }
    }, { request ->
        @Suppress("UNCHECKED_CAST")
        val close = B39.call(request, "getClose") as () -> Unit
        val id = tabId(checkNotNull(B39.call(request, "getTab")))
        watch.companion(id, close)
    })
    private val controller = checkNotNull(B39.call(kit, "getController"))
    private val subscription: AutoCloseable
    private val playbackSubscription = tabs.observePlayback { page ->
        if (!closed) B39.updatePlayback(kit, page.id, page.media, page.playing, page.video)
    }

    init {
        call("setAppVisible", false)
        tabs.setMiniHooks(::removeMiniMember, ::hasMiniBadge)
        PersonalBrowserSession.register(this, activity)
        subscription = B39.observe(controller) { snapshot ->
            val lastMode = mode()
            selectedSnapshot = snapshot
            if (!rebuilding && lastMode != Mode.FULL && mode() == Mode.FULL) membershipBeforeFull = previousMembers
            if (!rebuilding && (mode() == Mode.FLOAT || mode() == Mode.DOCK_BOTTOM || mode() == Mode.DOCK_SIDE)) rememberReturnMode()
            previousMembers = members()
            watch.tabChanged(currentMiniId())
            if (mode() == Mode.BUBBLE || mode() == Mode.FULL) {
                drive.cancelPending()
                watch.pause()
            }
            publish()
        }
    }

    override fun view() = kit

    override fun open(address: String, mode: Mode): String? {
        // The bridge accepts IDNA addresses; B39 requires an already canonical ASCII URI.
        val target = BrowserEntry.canonicalWebAddress(address) ?: return null
        fullLaunchOk = false
        if (mode != Mode.FULL) {
            fullId = null
            membershipBeforeFull = null
            if (!restoreParkedMembers()) return null
        } else {
            rememberReturnMode()
        }
        val id = B39.personalId(call("openLink", target, B39.mode(mode), B39.origin())) ?: return null
        return id.takeIf { mode != Mode.FULL || fullLaunchOk }
    }

    override fun show(mode: Mode, size: Size?): Boolean {
        if (mode == Mode.FULL) {
            fullLaunchOk = false
            if (fullId != null) return true
            rememberReturnMode()
            call("show", B39.mode(mode))
            return fullLaunchOk
        }
        if (!restoreParkedMembers()) return false
        val returned = fullId
        fullId = null
        membershipBeforeFull = null
        if (returned == null) call("show", B39.mode(mode))
        else if (!mount(returned, mode)) call("show", B39.mode(mode))
        if (size != null) B39.call(controller, "perform", B39.action("SIZE_${size.name}"))
        return currentMiniId() != null
    }

    override fun closeBrowser() {
        drive.cancelPending()
        fullId = null
        membershipBeforeFull = null
        if (mode() == Mode.FULL) {
            // B39's CLOSE only applies to a local window. Reset its Full state without
            // reacquiring the session that is already displayed in the ordinary browser.
            val ids = parked?.ids ?: members()
            val active = (parked?.active ?: currentMiniId())?.takeIf { it in ids } ?: ids.lastOrNull()
            parked = ids.takeIf { it.isNotEmpty() }?.let { Parked(it, active, closed = true) }
            B39.call(controller, "returnTabsToFull")
        } else {
            parked = parked?.copy(closed = true)
            B39.call(controller, "perform", B39.action("CLOSE"))
        }
        watch.end()
        publish()
    }

    override fun restore(tabId: String) = mount(tabId, Mode.BUBBLE)
    override fun select(tabId: String) = B39.call(controller, "selectTab", tabId) == true

    override fun takeReturnedTab(): Boolean {
        if (!tabs.canDisplay) return false
        val id = PersonalBrowserSession.takeReturned()
        if (id == null) {
            if (fullId == null) restoreParkedMembers()
            return false
        }
        if (!restoreParkedMembers()) return false
        val previous = fullId
        fullId = null
        membershipBeforeFull = null
        val opened = mount(id, returnMode)
        if (!opened) fullId = previous
        return opened
    }

    override fun openInSeparateWindow(): Boolean {
        if (currentMiniId() == null) return false
        adjacent = true
        return try { show(Mode.FULL, null) } finally { adjacent = false }
    }

    override fun watchPageVisible() = watchVisible()
    override fun attachWatchFromOwner() = watch.start(currentMiniId())
    override fun resumeWatchFromOwner() = watch.resume()
    override fun requestWatchAttachment(request: UUID) = watch.requestAttachment(request)

    internal fun ownsMiniWatchSession(session: UUID?) = watch.ownsSession(session)

    override fun selection(tabId: String): String? {
        if (!watchVisible()) return null
        val tab = B39.call(controller, "getSelectedTab") ?: return null
        val session = geckoView().session ?: return null
        if (this.tabId(tab) != tabId || B39.call(tab, "getSession") !== session) return null
        return selectionReader.read(session)
    }

    override fun setObscured(obscured: Boolean) {
        this.obscured = obscured
        call("setObscured", obscured)
        if (obscured) {
            drive.cancelPending()
            watch.pause()
        } else watch.visibilityChanged()
    }

    override fun setWorkspaceKeyboardVisible(visible: Boolean) { call("setWorkspaceKeyboardVisible", visible) }

    override fun setAppVisible(visible: Boolean) {
        this.visible = visible
        if (!visible) selectionReader.invalidate(geckoView().session)
        if (!visible) drive.cancelPending()
        call("setAppVisible", visible)
        if (!visible) watch.pause()
        else watch.visibilityChanged()
    }

    override fun setPhoneLocked(locked: Boolean) {
        this.locked = locked
        if (locked) selectionReader.invalidate(geckoView().session)
        if (locked) drive.cancelPending()
        call("setPhoneLocked", locked)
        if (locked) watch.pause(locked = true)
        else watch.visibilityChanged()
    }

    override fun setOwnerFocused(focused: Boolean) {
        this.focused = focused
        watch.ownerFocusChanged(focused)
    }

    override fun setWideLayout(wide: Boolean) { call("setWideLayout", wide) }
    override fun onOwnerInput() { watch.ownerInput() }
    override fun onHostUserLeaveHint() {
        selectionReader.invalidate(geckoView().session)
        call("onHostUserLeaveHint")
        watch.pause()
    }
    override fun onPictureInPictureModeChanged(enabled: Boolean) { call("onPictureInPictureModeChanged", enabled) }
    override fun handleKeyEvent(event: KeyEvent): Boolean = call("handleKeyEvent", event) == true

    /** Ordinary launcher/start routes also park the selected mini surface before attaching a full view. */
    fun parkForOrdinaryBrowser() {
        if (parked == null && members().isNotEmpty()) {
            parked = Parked(members(), currentMiniId(), selectedSnapshot?.let { B39.call(it, "getClosed") == true } ?: true)
            B39.call(controller, "returnTabsToFull")
        }
        watch.pause()
    }

    fun releaseForFullGuard() {
        watch.end()
        parkForOrdinaryBrowser()
    }

    override fun close() {
        if (closed) return
        closed = true
        if (PersonalBrowserSession.unregister(this)) tabs.setMiniHooks({}, { false })
        try {
            drive.close()
            watch.close()
        } finally {
            playbackSubscription.close()
            subscription.close()
            call("close")
        }
    }

    private fun rememberReturnMode() {
        returnMode = when (mode()) {
            Mode.FLOAT -> Mode.FLOAT
            Mode.DOCK_SIDE -> Mode.DOCK_SIDE
            else -> Mode.DOCK_BOTTOM
        }
    }

    private fun openFull(id: String) {
        watch.pause()
        if (fullId == null && mode() != Mode.FULL) rememberReturnMode()
        fullLaunchOk = PersonalBrowserSession.openFull(activity, id, adjacent)
        if (fullLaunchOk) {
            fullId = id
            publish()
        } else if (mode() == Mode.FULL) mount(id, returnMode)
    }

    private fun mount(id: String, mode: Mode): Boolean {
        val tab = tabs.page(id) ?: return false
        return B39.miniOpened(call("openTab", handle(tab), B39.mode(mode)))
    }

    private fun handle(tab: SharedPersonalTabs.Page): Any {
        val member = kitMembers().firstOrNull { tabId(it) == tab.id }
        return member ?: B39.tab(tab.id, tab.browserPage)
    }

    private fun restoreParkedMembers(): Boolean {
        if (!tabs.canDisplay) return false
        val restore = parked ?: return true
        parked = null
        rebuildMembership(restore.ids, restore.active, opened = !restore.closed)
        return true
    }

    private fun removeMiniMember(id: String) {
        parked = parked?.let { previous -> previous.copy(ids = previous.ids - id, active = previous.active?.takeUnless { it == id }) }
        membershipBeforeFull = membershipBeforeFull?.minus(id)
        val current = members()
        if (id !in current) {
            if (fullId == id) fullId = null
            return
        }
        rebuildMembership(current - id, currentMiniId()?.takeUnless { it == id }, opened = fullId == null)
    }

    private fun rebuildMembership(ids: List<String>, active: String?, opened: Boolean) {
        rebuilding = true
        try {
            B39.call(controller, "returnTabsToFull")
            ids.forEach { mount(it, Mode.BUBBLE) }
            if (active != null) select(active)
            if (!opened) B39.call(controller, "perform", B39.action("CLOSE"))
        } finally {
            rebuilding = false
            publish()
        }
    }

    private fun hasMiniBadge(id: String) = id in (parked?.ids ?: members())
    private fun members() = kitMembers().map(::tabId)

    private fun kitMembers(): List<Any> {
        @Suppress("UNCHECKED_CAST")
        return B39.call(controller, "getMiniTabs") as List<Any>
    }

    private fun tabId(tab: Any) = B39.call(tab, "getId") as String
    private fun currentMiniId() = selectedSnapshot?.let { B39.call(it, "getSelectedTabId") as String? }
    private fun mode() = selectedSnapshot?.let { Mode.valueOf((B39.call(it, "getState") as Enum<*>).name) } ?: Mode.BUBBLE

    private fun selectedAddress(): String? = currentMiniId()?.let { tabs.knownPage(it)?.address }

    private fun watchWorkspacePresent(): Boolean = !closed && visible && !locked && !obscured && fullId == null &&
        !activity.isFinishing && !activity.isDestroyed && activity.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != true

    private fun watchVisible(): Boolean = watchWorkspacePresent() && focused && activity.hasWindowFocus() &&
        (mode() == Mode.FLOAT || mode() == Mode.DOCK_BOTTOM || mode() == Mode.DOCK_SIDE) &&
        selectedSnapshot?.let { B39.call(it, "getPageVisible") == true } == true

    private fun watchMayRead(): Boolean = !drive.takingOver() && watchVisible()

    private fun bindWatch(binding: MiniWatchConnection.Binding): Any {
        return B39.attachWatch(controller, geckoView(), binding.extension, binding.audit, binding.policy, ::watchMayRead)
    }

    private fun geckoView() = B39.call(kit, "getGeckoView") as GeckoView

    private fun invalidateSelectionOnPageChange(tabId: String?, next: Any?) {
        if (selectedSnapshot == null) return
        if (tabId != selectedPageId) {
            selectionReader.invalidate(geckoView().session)
            return
        }
        val previous = page ?: return
        if (next == null) return
        val loadingStarted = B39.call(next, "getLoading") == true && B39.call(previous, "getLoading") != true
        if (loadingStarted || B39.call(next, "getAddress") != B39.call(previous, "getAddress")) {
            selectionReader.invalidate(geckoView().session)
        }
    }

    private fun pauseKitWatch() { B39.call(controller, "pauseWatch") }
    private fun resumeKitWatch() = B39.call(controller, "resumeWatchFromOwner") == true
    private fun detachKitWatch() { B39.call(controller, "detachWatch") }

    private fun publish() {
        val state = selectedSnapshot ?: return
        if (closed || rebuilding) return
        val layout = checkNotNull(B39.call(state, "getLayout"))
        val id = fullId ?: currentMiniId() ?: parked?.active
        val info = if (id != null && id == selectedPageId) page else null
        val known = id?.let(tabs::knownPage)
        val tabIds = if (fullId != null) membershipBeforeFull ?: parked?.ids ?: members() else parked?.ids ?: members()
        host.onSnapshot(Snapshot(fullId?.let { Mode.FULL } ?: mode(),
            fullId == null && (parked?.closed ?: (B39.call(state, "getClosed") == true)), id,
            info?.let { B39.call(it, "getTitle") as String } ?: known?.title.orEmpty(),
            info?.let { B39.call(it, "getAddress") as String } ?: known?.address.orEmpty(),
            info?.let { B39.call(it, "getLoading") == true } ?: known?.loading ?: false,
            B39.call(state, "getWatchAttached") == true, tabIds, Layout(
                frame(B39.call(layout, "getBounds")), frame(B39.call(layout, "getWorkspaceBounds")),
                B39.call(layout, "getDockCollapsed") == true, B39.call(layout, "getOmniboxOverWorkspace") == true,
            )))
    }

    private fun frame(bounds: Any?): Frame? = bounds?.let { Frame(
        B39.call(it, "getLeft") as Float, B39.call(it, "getTop") as Float,
        B39.call(it, "getWidth") as Float, B39.call(it, "getHeight") as Float,
    ) }

    private fun presentation(tab: SharedPersonalTabs.Page?) = B39.presentation(tab?.title.orEmpty(), tab?.address.orEmpty(), tab?.loading ?: false)
    private fun playback(tab: SharedPersonalTabs.Page?) = B39.playback(tab?.media, tab?.playing ?: false, tab?.video)
    private fun call(name: String, vararg args: Any?) = B39.call(kit, name, *args)

    companion object {
        internal fun available() = B39.available()

        @JvmStatic fun ownsWatchSession(session: UUID?) = PersonalBrowserSession.ownsWatchSession(session)

        @JvmStatic fun prepare(activity: Activity, ready: Consumer<Boolean>) {
            if (!PersonalBrowserSession.enabled(activity)) {
                ready.accept(false)
                return
            }
            InstalledDriveRuntime.enableManualBrowsing(activity).whenComplete { _, failure ->
                activity.runOnUiThread {
                    if (failure != null || activity.isFinishing || activity.isDestroyed) ready.accept(false)
                    else {
                        val media = runCatching { PersonalBrowserSession.registry(activity).mediaReady }.getOrNull()
                        if (media == null) ready.accept(false)
                        else media.whenComplete { _, mediaFailure ->
                            activity.runOnUiThread { ready.accept(mediaFailure == null) }
                        }
                    }
                }
            }
        }

        @JvmStatic fun create(activity: Activity, host: MiniBrowserKit.Host): MiniBrowserKit? {
            if (!PersonalBrowserSession.enabled(activity)) return null
            return MiniBrowserKitAdapter(activity, host)
        }
    }
}
