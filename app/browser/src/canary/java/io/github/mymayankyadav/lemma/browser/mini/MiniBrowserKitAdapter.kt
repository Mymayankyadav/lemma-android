package io.github.mymayankyadav.lemma.browser.mini

import android.app.Activity
import android.app.KeyguardManager
import android.view.KeyEvent
import io.github.mymayankyadav.lemma.browser.BrowserEntry
import io.github.mymayankyadav.lemma.browser.PersonalHandoffReceiver
import io.github.mymayankyadav.lemma.browser.RunningBrowser
import io.github.mymayankyadav.lemma.browser.MiniFlight
import io.github.mymayankyadav.lemma.browser.RunningSeat
import io.github.mymayankyadav.lemma.browser.RunningHooks
import io.github.mymayankyadav.lemma.browser.RunningHost
import io.github.mymayankyadav.lemma.browser.mini.MiniBrowserKit.Frame
import io.github.mymayankyadav.lemma.browser.mini.MiniBrowserKit.Layout
import io.github.mymayankyadav.lemma.browser.mini.MiniBrowserKit.Mode
import io.github.mymayankyadav.lemma.browser.mini.MiniBrowserKit.Size
import io.github.mymayankyadav.lemma.browser.mini.MiniBrowserKit.Snapshot
import io.github.mymayankyadav.lemma.browser.session.V12DriveSpec
import org.lemma.browser.agent.watch.WatchSession
import org.lemma.browser.core.InstalledDriveRuntime
import org.lemma.browser.shell.PersonalAddressOverlay
import org.lemma.browser.shell.SharedPersonalTabs
import org.lemma.browser.shell.mini.HandOffToFullDrive
import org.lemma.browser.shell.mini.MiniAction
import org.lemma.browser.shell.mini.MiniBounds
import org.lemma.browser.shell.mini.MiniBrowserController
import org.lemma.browser.shell.mini.MiniBrowserHost
import org.lemma.browser.shell.mini.MiniBrowserSnapshot
import org.lemma.browser.shell.mini.MiniBrowserView
import org.lemma.browser.shell.mini.MiniHostRow
import org.lemma.browser.shell.mini.MiniLinkResult
import org.lemma.browser.shell.mini.MiniPlaybackState
import org.lemma.browser.shell.mini.MiniState
import org.lemma.browser.shell.mini.MiniTabPlayback
import org.lemma.browser.shell.mini.MiniTabPresentation
import org.lemma.browser.shell.mini.attachGeckoWatch
import org.lemma.browser.shell.omnibox.OmniboxTab
import org.lemma.browser.shell.tabs.MiniPersonalTab
import org.lemma.browser.shell.tabs.MiniTabOpenResult
import org.lemma.browser.shell.tabs.geckoPersonalTab
import org.mozilla.geckoview.GeckoSession
import java.util.UUID
import java.util.function.Consumer

/** The Android host owns the tab list, the Activity transitions, and the authorized Watch attachment. */
internal class MiniBrowserKitAdapter private constructor(
    private val activity: Activity,
    private val host: MiniBrowserKit.Host,
) : MiniBrowserKit {
    private val tabs = PersonalBrowserSession.registry(activity)
    private var selectedPageId: String? = null
    private var page: MiniTabPresentation? = null
    private var selectedSnapshot: MiniBrowserSnapshot? = null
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
    private val kitHost = object : MiniBrowserHost {
        override fun createPersonalTab(address: String) = tabs.create(address)?.let(::handle)
        override fun openPrivateLink(address: String) { PersonalHandoffReceiver.openPrivate(activity, address) }
        override fun openInFull(tab: MiniPersonalTab<GeckoSession>) = openFull(tab.id)
        override fun onMiniPageChanged(tabId: String?, page: MiniTabPresentation?) {
            invalidateSelectionOnPageChange(tabId, page)
            selectedPageId = tabId
            this@MiniBrowserKitAdapter.page = page
            publish()
        }
        override fun onMiniPictureInPictureChanged(inPictureInPicture: Boolean) = host.onPictureInPictureChanged(inPictureInPicture)
        override fun focusWorkspace() = host.focusWorkspace()
        override fun miniMenuRows(tab: MiniPersonalTab<GeckoSession>) =
            host.menuRows(tab.id).map { MiniHostRow(it.label(), it.enabled()) { it.run().run() } }
        override fun onMiniMenuShown(shown: Boolean) = host.onMenuShown(shown)
        override fun presentationFor(tab: MiniPersonalTab<GeckoSession>) = presentation(tabs.page(tab.id))
        override fun playbackFor(tab: MiniPersonalTab<GeckoSession>) = playback(tabs.page(tab.id))
        override val askTutor: (() -> Unit)? get() = if (host.canFocusTutor()) host::focusTutor else null
        override val openFullDrive: (HandOffToFullDrive) -> Unit = { handoff -> drive.open(handoff.taskId) }
        override fun driveTaskFor(tab: MiniPersonalTab<GeckoSession>) =
            tabs.page(tab.id)?.let { entry -> entry.id.takeIf { entry.address?.startsWith("https://") == true } }
    }
    private val kit: MiniBrowserView = MiniBrowserView(activity, kitHost, omnibox = { _, parent, request ->
        PersonalAddressOverlay.open(activity, parent, request) {
            members().mapNotNull { id -> tabs.knownPage(id)?.let { OmniboxTab(id, it.address.orEmpty(), it.title) } }
        }
    }, companion = { _, request -> watch.companion(request.tab.id, request.close) })
    private val flight = MiniFlight(kit)
    private val controller: MiniBrowserController<GeckoSession> = kit.controller
    private val subscription: AutoCloseable
    private val playbackSubscription = tabs.observePlayback { page ->
        if (!closed) kit.updateTabPlayback(page.id, page.media, MiniPlaybackState(page.playing, page.video))
    }

    init {
        kit.setAppVisible(false)
        tabs.setMiniHooks(::removeMiniMember, ::hasMiniBadge)
        PersonalBrowserSession.register(this, activity)
        subscription = controller.observe { snapshot ->
            val lastMode = mode()
            val wasOpen = selectedSnapshot?.closed == false
            val previousBox = selectedSnapshot?.layout?.bounds?.box()
            val previousId = currentMiniId()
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
            // A user closing or docking a live mini window leaves the same Personal session at the bar.
            if (wasOpen && lastMode != Mode.BUBBLE && lastMode != Mode.FULL &&
                (snapshot.closed || mode() == Mode.BUBBLE) && !rebuilding && visible && focused &&
                !obscured && !locked && parked == null && fullId == null && RunningHooks.enabled(activity)) {
                val id = currentMiniId() ?: previousId
                if (id != null) kit.post {
                    if (closed || selectedSnapshot !== snapshot || !visible || locked || obscured ||
                        parked != null || fullId != null || !RunningHooks.enabled(activity)) return@post
                    val page = RunningHost.personal(activity, id) ?: return@post
                    if (RunningBrowser.waiting is RunningBrowser.Private ||
                        (RunningBrowser.waiting as? RunningBrowser.Personal)?.taskName != null) return@post
                    watch.pause()
                    if (!snapshot.closed) closeBrowser()
                    RunningHost.fromMini(page, flight.finish() ?: previousBox)
                }
            }
        }
    }

    override fun view() = kit

    override fun v12PageColor(night: Boolean) = (if (night) V12DriveSpec.NIGHT else V12DriveSpec.DAY).page.toInt()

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
        val id = (kit.openLink(target, MiniState.valueOf(mode.name)) as? MiniLinkResult.Personal)?.tabId ?: return null
        return id.takeIf { mode != Mode.FULL || fullLaunchOk }
    }

    override fun show(mode: Mode, size: Size?): Boolean {
        if (mode == Mode.FULL) {
            fullLaunchOk = false
            if (fullId != null) return true
            rememberReturnMode()
            kit.show(MiniState.valueOf(mode.name))
            return fullLaunchOk
        }
        if (!restoreParkedMembers()) return false
        val returned = fullId
        fullId = null
        membershipBeforeFull = null
        if (returned == null) kit.show(MiniState.valueOf(mode.name))
        else if (!mount(returned, mode)) kit.show(MiniState.valueOf(mode.name))
        if (size != null) controller.perform(when (size) {
            Size.SMALL -> MiniAction.SIZE_SMALL
            Size.MEDIUM -> MiniAction.SIZE_MEDIUM
            Size.LARGE -> MiniAction.SIZE_LARGE
        })
        return currentMiniId() != null
    }

    override fun closeBrowser() {
        drive.cancelPending()
        // A handoff can still advertise Full after the last local member has moved.
        val closingFull = bridgeMode() == Mode.FULL
        fullId = null
        membershipBeforeFull = null
        if (closingFull) {
            // B39's CLOSE only applies to a local window. Reset its Full state without
            // reacquiring the session that is already displayed in the ordinary browser.
            val ids = parked?.ids ?: members()
            val active = (parked?.active ?: currentMiniId())?.takeIf { it in ids } ?: ids.lastOrNull()
            parked = ids.takeIf { it.isNotEmpty() }?.let { Parked(it, active, closed = true) }
            controller.returnTabsToFull()
            // An already-reset controller need not notify observers again.
            selectedSnapshot = controller.snapshot
        } else {
            parked = parked?.copy(closed = true)
            controller.perform(MiniAction.CLOSE)
        }
        watch.end()
        publish()
    }

    override fun restore(tabId: String) = mount(tabId, Mode.BUBBLE)
    override fun select(tabId: String) = controller.selectTab(tabId)

    override fun takeReturnedTab(): Boolean {
        if (!tabs.canDisplay) return false
        val id = PersonalBrowserSession.takeReturned()
        if (id == null) {
            if (RunningHooks.enabled(activity) && RunningBrowser.waiting != null) return false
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
        val tab = controller.selectedTab ?: return null
        val session = kit.geckoView.session ?: return null
        if (tab.id != tabId || tab.session !== session) return null
        return selectionReader.read(session)
    }

    override fun setObscured(obscured: Boolean) {
        this.obscured = obscured
        kit.setObscured(obscured)
        if (obscured) {
            drive.cancelPending()
            watch.pause()
        } else watch.visibilityChanged()
    }

    override fun setWorkspaceKeyboardVisible(visible: Boolean) { kit.setWorkspaceKeyboardVisible(visible) }

    override fun setAppVisible(visible: Boolean) {
        this.visible = visible
        if (!visible) selectionReader.invalidate(kit.geckoView.session)
        if (!visible) drive.cancelPending()
        kit.setAppVisible(visible)
        if (!visible) watch.pause()
        else watch.visibilityChanged()
    }

    override fun setPhoneLocked(locked: Boolean) {
        this.locked = locked
        if (locked) selectionReader.invalidate(kit.geckoView.session)
        if (locked) drive.cancelPending()
        kit.setPhoneLocked(locked)
        if (locked) watch.pause(locked = true)
        else watch.visibilityChanged()
    }

    override fun setOwnerFocused(focused: Boolean) {
        this.focused = focused
        watch.ownerFocusChanged(focused)
    }

    override fun setWideLayout(wide: Boolean) { kit.setWideLayout(wide) }
    override fun onOwnerInput() { watch.ownerInput() }
    override fun onHostUserLeaveHint() {
        selectionReader.invalidate(kit.geckoView.session)
        kit.onHostUserLeaveHint()
        watch.pause()
    }
    override fun onPictureInPictureModeChanged(enabled: Boolean) { kit.onPictureInPictureModeChanged(enabled) }
    override fun handleKeyEvent(event: KeyEvent): Boolean = kit.handleKeyEvent(event)

    /** Ordinary launcher/start routes also park the selected mini surface before attaching a full view. */
    fun parkForOrdinaryBrowser() {
        if (parked == null && members().isNotEmpty()) {
            parked = Parked(members(), currentMiniId(), selectedSnapshot?.closed ?: true)
            controller.returnTabsToFull()
        }
        watch.pause()
    }

    fun releaseForFullGuard() {
        watch.end()
        parkForOrdinaryBrowser()
    }

    override fun close() {
        flight.finish()
        if (closed) return
        closed = true
        if (PersonalBrowserSession.unregister(this)) tabs.setMiniHooks({}, { false })
        try {
            drive.close()
            watch.close()
        } finally {
            playbackSubscription.close()
            subscription.close()
            kit.close()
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

    private fun MiniBounds.box() = RunningSeat.Box(left, top, width, height)

    internal fun fromButton(id: String): Boolean {
        if (closed || !tabs.canDisplay || !visible || !focused || locked || obscured) return false
        if (!restoreParkedMembers()) return false
        val start = RunningHost.pullTarget()
        if (!mount(id, Mode.FLOAT)) return false
        fullId = null
        membershipBeforeFull = null
        publish()
        flight.show(start, selectedSnapshot?.layout?.bounds?.box())
        return true
    }

    private fun mount(id: String, mode: Mode): Boolean {
        val tab = tabs.page(id) ?: return false
        return kit.openTab(handle(tab), MiniState.valueOf(mode.name)) is MiniTabOpenResult.Opened
    }

    private fun handle(tab: SharedPersonalTabs.Page): MiniPersonalTab<GeckoSession> {
        val member = controller.miniTabs.firstOrNull { it.id == tab.id }
        return member ?: geckoPersonalTab(tab.id, tab.browserPage)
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
            controller.returnTabsToFull()
            ids.forEach { mount(it, Mode.BUBBLE) }
            if (active != null) select(active)
            if (!opened) controller.perform(MiniAction.CLOSE)
        } finally {
            rebuilding = false
            publish()
        }
    }

    private fun hasMiniBadge(id: String) = id in (parked?.ids ?: members())
    private fun members() = controller.miniTabs.map { it.id }
    private fun currentMiniId() = selectedSnapshot?.selectedTabId
    private fun mode() = selectedSnapshot?.state?.let { Mode.valueOf(it.name) } ?: Mode.BUBBLE
    private fun bridgeMode() = if (fullId != null) Mode.FULL else mode()

    private fun selectedAddress(): String? = currentMiniId()?.let { tabs.knownPage(it)?.address }

    private fun watchWorkspacePresent(): Boolean = !closed && visible && !locked && !obscured && fullId == null &&
        !activity.isFinishing && !activity.isDestroyed && activity.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != true

    private fun watchVisible(): Boolean = watchWorkspacePresent() && focused && activity.hasWindowFocus() &&
        (mode() == Mode.FLOAT || mode() == Mode.DOCK_BOTTOM || mode() == Mode.DOCK_SIDE) &&
        selectedSnapshot?.pageVisible == true

    private fun watchMayRead(): Boolean = !drive.takingOver() && watchVisible()

    private fun bindWatch(binding: MiniWatchConnection.Binding): WatchSession =
        controller.attachGeckoWatch(kit.geckoView, binding.extension, binding.audit, binding.policy, ::watchMayRead)

    private fun invalidateSelectionOnPageChange(tabId: String?, next: MiniTabPresentation?) {
        if (selectedSnapshot == null) return
        if (tabId != selectedPageId) {
            selectionReader.invalidate(kit.geckoView.session)
            return
        }
        val previous = page ?: return
        if (next == null) return
        val loadingStarted = next.loading && !previous.loading
        if (loadingStarted || next.address != previous.address) {
            selectionReader.invalidate(kit.geckoView.session)
        }
    }

    private fun pauseKitWatch() { controller.pauseWatch() }
    private fun resumeKitWatch() = controller.resumeWatchFromOwner()
    private fun detachKitWatch() { controller.detachWatch() }

    private fun publish() {
        val state = selectedSnapshot ?: return
        if (closed || rebuilding) return
        val layout = state.layout
        val id = fullId ?: currentMiniId() ?: parked?.active
        val info = if (id != null && id == selectedPageId) page else null
        val known = id?.let(tabs::knownPage)
        val tabIds = if (fullId != null) membershipBeforeFull ?: parked?.ids ?: members() else parked?.ids ?: members()
        host.onSnapshot(Snapshot(bridgeMode(),
            fullId == null && (parked?.closed ?: state.closed), id,
            info?.title ?: known?.title.orEmpty(),
            info?.address ?: known?.address.orEmpty(),
            info?.loading ?: known?.loading ?: false,
            state.watchAttached, tabIds, Layout(
                frame(layout.bounds), frame(layout.workspaceBounds),
                layout.dockCollapsed, layout.omniboxOverWorkspace,
            )))
    }

    private fun frame(bounds: MiniBounds?): Frame? = bounds?.let { Frame(it.left, it.top, it.width, it.height) }

    private fun presentation(tab: SharedPersonalTabs.Page?) = MiniTabPresentation(
        title = tab?.title.orEmpty(), address = tab?.address.orEmpty(), loading = tab?.loading ?: false,
        progress = if (tab?.loading == true) 0 else 100,
    )
    private fun playback(tab: SharedPersonalTabs.Page?) = MiniTabPlayback(tab?.media, MiniPlaybackState(tab?.playing ?: false, tab?.video))

    companion object {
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
