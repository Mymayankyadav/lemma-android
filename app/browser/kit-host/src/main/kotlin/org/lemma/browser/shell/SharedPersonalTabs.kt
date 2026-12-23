package org.lemma.browser.shell

import android.app.Activity
import android.content.Context
import android.content.MutableContextWrapper
import android.view.ViewGroup
import org.lemma.browser.core.BrowserPage
import org.lemma.browser.core.ProfileManager
import org.lemma.browser.shell.autofill.AndroidPasswordFilling
import org.lemma.browser.shell.chrome.BrowserNavigationRules
import org.lemma.browser.shell.library.LibraryTabTimes
import org.lemma.browser.shell.features.MediaPlaybackService
import org.lemma.browser.shell.features.BrowserMedia
import org.lemma.browser.shell.features.geckoWebAddress
import org.lemma.browser.shell.history.HistoryStore
import org.lemma.browser.shell.history.HistoryVisits
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.MediaSession
import org.mozilla.geckoview.WebResponse
import java.io.File
import java.io.IOException
import java.util.concurrent.CompletableFuture

/** The app's one ordinary Personal tab list, shared by the full shell and the mini host. */
class SharedPersonalTabs(
    context: Context, private val startPage: String,
    storage: File? = null,
    runtime: GeckoRuntime? = null,
) {
    private val application = context.applicationContext
    private val profiles = ProfileManager(application)
    internal val store = storage?.let { PersonalTabStore(it, startPage) } ?: PersonalTabStore.personal(application, startPage)
    private val tabTimes = LibraryTabTimes(application)
    private val history = HistoryStore.personal(application)
    private val inlineMedia = runtime?.let(::PersonalInlineMedia)
    val mediaReady: CompletableFuture<Unit> = inlineMedia?.ready ?: CompletableFuture.completedFuture(Unit)
    private val pages = mutableMapOf<String, Page>()
    private val playbackListeners = linkedSetOf<(Page) -> Unit>()
    private var suspensionOwner: Any? = null
    internal val diskReadFailed: Boolean
    internal val menuTabs: MenuTabModel
    internal val tabs get() = menuTabs.tabs
    private val retainedClosed = mutableSetOf<String>()
    internal var beforeClose: (String) -> Unit = {}
    internal var windowBadge: (String) -> Boolean = { false }

    init {
        val restored = runCatching { store.load() }
        diskReadFailed = restored.isFailure
        menuTabs = MenuTabModel(restored.getOrNull(), retainLastTab = true, save = { before, after ->
            store.save(before, after)
            tabTimes.synchronize(before, after)
        }, now = System::currentTimeMillis, startPage = startPage)
    }

    val canDisplay get() = suspensionOwner == null

    fun knownPage(id: String): Page? = pages[id]

    /** The button may count existing Personal tabs, but observing it must never load or create one. */
    fun personalPageIds(): List<String> = tabs.snapshot.tabs.sortedByDescending { it.lastTouchedAt }.map { it.id }
    fun existingTitle(id: String) = tabs.snapshot.tabs.firstOrNull { it.id == id }?.title.orEmpty()
    fun existingAddress(id: String) = tabs.snapshot.tabs.firstOrNull { it.id == id }?.address.orEmpty()
    fun activePersonalId(): String? = tabs.snapshot.selected

    fun personalSearchTabs(): List<ManualTabView.PersonalSearchTab> =
        tabs.personalSearchTabs(privateMode = false).mapNotNull { tab ->
            val page = pages[tab.id]
            val address = page?.address ?: ManualTabView.pendingHostAddress(tab.id) ?: tab.address
            ManualTabView.searchableAddress(address)?.let { ManualTabView.PersonalSearchTab(it, page?.title ?: tab.title) }
        }

    fun openHostTab(target: String, background: Boolean): Boolean =
        (background || canDisplay) && ManualTabView.appendHostTab(tabs, store, target, background)

    fun observePlayback(listener: (Page) -> Unit): AutoCloseable {
        playbackListeners += listener
        return AutoCloseable { playbackListeners -= listener }
    }

    fun setMiniHooks(beforeClose: (String) -> Unit, windowBadge: (String) -> Boolean) {
        this.beforeClose = beforeClose
        this.windowBadge = windowBadge
    }

    fun create(address: String): Page? {
        val target = webAddress(address)?.toASCIIString() ?: return null
        if (!canDisplay || tabs.snapshot.tabs.size >= MAX_TABS) return null
        return try {
            tabs.initialize()
            val id = tabs.open(store.addressFor(target)) ?: return null
            page(id, target) ?: run {
                closeTab(id)
                null
            }
        } catch (_: IOException) {
            null
        }
    }

    /** A released B52 window enters the ordinary tab list without a load, restore or second open. */
    fun adoptPersonal(session: GeckoSession, location: String?, shell: ManualTabView): Boolean {
        if (!canDisplay || !session.isOpen || tabs.snapshot.tabs.size >= MAX_TABS ||
            pages.values.any { it.browser != null && it.fullView.session === session }) return false
        // Reserve an empty background slot. Only the Kit's one-use ownership check can populate it.
        val id = try {
            tabs.initialize()
            tabs.open(null, background = true) ?: return false
        } catch (_: IOException) {
            return false
        }
        var attached = false
        try {
            val adopted = Page(id, geckoWebAddress(location.orEmpty())?.toASCIIString() ?: startPage)
            pages[id] = adopted
            if (!adopted.adopt(session) || !shell.selectSharedTab(id)) return false
            // The ordinary shell has now bound navigation controls and its GeckoView.
            attached = adopted.fullView.session === session && adopted.browserPage.syncCurrentState()
            return attached
        } finally {
            if (!attached) {
                pages.remove(id)?.close()
                closeTab(id)
                shell.refreshSharedTabs()
            }
        }
    }

    @JvmOverloads
    fun page(id: String, address: String? = null): Page? =
        entry(id, address)?.let { page ->
            runCatching {
                // A tab in the mini window is held there by this exact session. It can be opened again once it is given back.
                if (!windowBadge(id)) page.releaseEnded()
                page.open()
                page
            }.getOrNull()
        }

    internal fun pageForShell(
        id: String, address: String, navigation: String?, configure: (Page, Boolean) -> Unit,
    ): Page? = entry(id, address)?.also {
        it.releaseEnded()
        it.open(navigation, configure)
    }

    private fun entry(id: String, address: String?): Page? {
        if (!canDisplay) return null
        val record = tabs.snapshot.tabs.firstOrNull { it.id == id } ?: return null
        return pages.getOrPut(id) {
            Page(id, ManualTabView.takePendingHostAddress(id) ?: address ?: record.address ?: startPage)
        }
    }

    /** Return borrowed sessions as soon as a tab closes, preserving B29's in-memory Undo window. */
    internal fun pruneClosedPages(retained: Collection<String>) {
        val open = tabs.snapshot.tabs.mapTo(mutableSetOf(), ManualTab::id)
        for (id in retainedClosed.intersect(open)) {
            pages[id]?.setRetainedForUndo(false)
            retainedClosed.remove(id)
        }
        for (id in pages.keys - open) {
            if (retainedClosed.add(id)) {
                beforeClose(id)
                pages[id]?.setRetainedForUndo(true)
            }
            if (id !in retained) {
                pages.remove(id)?.close()
                retainedClosed.remove(id)
            }
        }
    }

    internal fun closeTab(id: String) {
        tabs.close(id)
        ManualTabView.takePendingHostAddress(id)
        pruneClosedPages(emptyList())
    }

    /** The installed full browser's existing A8 transition closes every Personal session first. */
    internal fun suspendForGuard(owner: Any, stillCurrent: () -> Boolean, beforeRelease: () -> Unit): CompletableFuture<Unit> {
        // A page that Gecko has ended has no state to capture, and asking it for one would fail the whole hand-off.
        val live = pages.values.filterNot { it.ended }.mapNotNull { page -> page.browser?.let { page to it } }
        check(canDisplay && live.all { (_, browser) -> (browser.view as GeckoView).session != null })
        suspensionOwner = owner
        val captures = live.map { (_, browser) -> browser.captureState() }
        return CompletableFuture.allOf(*captures.toTypedArray()).handle { _, error ->
            try {
                if (error != null) throw error
                check(suspensionOwner === owner && stillCurrent() && live.all { (page, browser) -> page.browser === browser }) {
                    "Personal tabs changed during checkpoint"
                }
                beforeRelease()
                live.forEachIndexed { index, (page, _) -> page.suspend(captures[index].join()) }
                pages.values.forEach { it.releaseEnded() }
            } catch (failure: Throwable) {
                resumeAfterGuard(owner)
                throw failure
            }
        }
    }

    internal fun resumeAfterGuard(owner: Any) {
        if (suspensionOwner === owner) suspensionOwner = null
    }

    /** A live BrowserPage and its original full GeckoView exist independently of either Activity. */
    inner class Page internal constructor(val id: String, private val initialAddress: String) : BrowserPage.Events {
        private val renderingContext = MutableContextWrapper(application)
        private val visits = HistoryVisits(history) {}
        private val playback = PersonalPlayback(application) {
            if (aside) applyActivity()
            playbackListeners.toList().forEach { it(this) }
        }
        private val mediaDelegate = TabMediaDelegate(playback, MediaPlaybackService::clear)
        private var inlineDocument: PersonalInlineMedia.Document? = null
        private var ownEvents: BrowserPage.Events? = null
        private var navigationRules: BrowserNavigationRules? = null
        private var restoration: GeckoSession.SessionState? = null
        // Where this tab starts again. [initialAddress] is only where it began. Set until Gecko reports a page of its own.
        private var reopenAt: String? = null
        internal var browser: BrowserPage? = null
            private set
        val browserPage: BrowserPage get() = checkNotNull(browser)
        val fullView: GeckoView get() = browserPage.view as GeckoView
        val media: MediaSession? get() = playback.media
        val playing: Boolean get() = playback.playing
        val video: Boolean? get() = playback.video
        var title: String = ""
            private set
        var address: String? = geckoWebAddress(initialAddress)?.toASCIIString()
            private set
        var loading: Boolean = true
            private set
        private var aside = false
        private var resting = false

        /** Keep the full session for a return. Audio and an unfinished load must still be able to run. */
        fun putAside(value: Boolean) {
            aside = value
            applyActivity()
        }

        private fun applyActivity() {
            val next = aside && !loading && !playing
            if (next == resting) return
            val session = (browser?.view as? GeckoView)?.session ?: return
            if (!session.isOpen) return
            session.setActive(!next)
            resting = next
        }

        private var reusableStart = initialAddress == startPage
        internal val canReuseStartPage get() = reusableStart
        /**
         * GeckoView closes a session itself when its page process ends, which Android does to background tabs. The page
         * keeps its title and address then, but it can draw and load nothing. No session means that the mini window has it.
         */
        internal val ended: Boolean get() = (browser?.view as? GeckoView)?.session?.isOpen == false
        override val mediaSessionDelegate: MediaSession.Delegate get() = mediaDelegate

        internal fun adopt(session: GeckoSession): Boolean {
            val owned = profiles.adoptPersonal(renderingContext, session, this) ?: return false
            browser = owned
            loading = false
            reusableStart = false
            AndroidPasswordFilling.configure(fullView, personal = true)
            inlineDocument = inlineMedia?.observe(session, initialAddress, playback::inlineVideo)
            return true
        }

        internal fun open(navigation: String? = null, configure: ((Page, Boolean) -> Unit)? = null) {
            if (browser != null) {
                configure?.invoke(this, true)
                navigation?.let(::navigate)
                return
            }
            val address = navigation ?: reopenAt ?: initialAddress
            reopenAt = address
            // The full shell installs its site and navigation delegates before any first external load.
            val deferLoad = configure != null || restoration != null
            // A restored tab loads nothing first. A typed address wins over the saved page.
            val opened = profiles.openPersonal(renderingContext, if (deferLoad) "about:blank" else address, this,
                restoring = restoration != null && navigation == null)
            browser = opened
            try {
                val gecko = opened.view as GeckoView
                AndroidPasswordFilling.configure(gecko, personal = true)
                inlineDocument = inlineMedia?.observe(checkNotNull(gecko.session), initialAddress, playback::inlineVideo)
                configure?.invoke(this, false)
                val checkpoint = restoration
                if (checkpoint != null && navigation == null) opened.restoreState(checkpoint)
                else if (deferLoad && address != "about:blank") navigate(address)
            } catch (failure: RuntimeException) {
                close()
                throw failure
            }
            restoration = null
        }

        internal fun attach(activity: Activity, events: BrowserPage.Events, rules: BrowserNavigationRules, replay: Boolean) {
            // A borrowed session is still owned by the registry and rendered only by the mini kit.
            val session = checkNotNull(fullView.session) { "The mini window still owns this view" }
            (fullView.parent as? ViewGroup)?.removeView(fullView)
            renderingContext.baseContext = activity
            ownEvents = events
            navigationRules = rules
            session.promptDelegate = events.promptDelegate
            session.permissionDelegate = events.permissionDelegate
            if (replay) address?.let { current ->
                // B29 checks the current location before it may persist a title.
                events.onLocation(current)
                events.onTitle(title)
            }
        }

        internal fun detach(events: BrowserPage.Events) {
            if (ownEvents !== events) return
            ownEvents = null
            renderingContext.baseContext = application
            (browser?.view as? GeckoView)?.session?.let { session ->
                session.promptDelegate = null
                session.permissionDelegate = null
            }
        }

        internal fun navigate(target: String) {
            reusableStart = false
            reopenAt = target
            browser?.navigate(target)
        }

        internal fun setRetainedForUndo(retained: Boolean) {
            aside = false
            resting = false
            mediaDelegate.setRetained(retained)
            // A34: a tab brought back by Undo must be drawn again. Leaving the session inactive showed a black page until
            // the owner reloaded it.
            (browser?.view as? GeckoView)?.session?.setActive(!retained)
        }

        internal fun suspend(state: GeckoSession.SessionState) {
            restoration = state
            release()
        }

        /** The next [open] then starts a new session at the last address. */
        internal fun releaseEnded() {
            if (ended) release()
        }

        private fun release() {
            aside = false
            resting = false
            reopenAt = address ?: reopenAt ?: startPage
            close()
        }

        internal fun close() {
            inlineDocument?.close()
            inlineDocument = null
            playback.close()
            browser?.close()
            browser = null
            ownEvents = null
            renderingContext.baseContext = application
        }

        override fun onTitle(title: String) {
            this.title = title
            visits.onTitle(title)
            ownEvents?.onTitle(title)
        }

        override fun onLocation(location: String) {
            if (location != startPage) reusableStart = false
            if (location != "about:blank") reopenAt = null
            address = geckoWebAddress(location)?.toASCIIString()
            inlineDocument?.locationChanged(address)
            visits.onLocation(location)
            if (ownEvents == null && location != "about:blank") runCatching { tabs.remember(id, store.addressFor(location)) }
            ownEvents?.onLocation(location)
        }

        override fun onPageStart(location: String) {
            loading = true
            if (aside) applyActivity()
            playback.newDocument()
            inlineDocument?.navigationStarted(location)
            visits.onPageStart(location)
            ownEvents?.onPageStart(location)
        }

        override fun onPageStop(success: Boolean) {
            loading = false
            if (aside) applyActivity()
            inlineDocument?.pageStopped(address, success)
            visits.onPageStop(success)
            ownEvents?.onPageStop(success)
        }

        override fun onFullScreen(fullScreen: Boolean) { ownEvents?.onFullScreen(fullScreen) }
        override fun onLoadRequest(request: GeckoSession.NavigationDelegate.LoadRequest): GeckoResult<AllowOrDeny>? {
            ownEvents?.let { return it.onLoadRequest(request) }
            val rules = navigationRules ?: return null
            if (request.uri == "about:blank") return null
            val target = geckoWebAddress(request.uri)?.toASCIIString() ?: return GeckoResult.deny()
            return if (rules.denialReason(target) != null) GeckoResult.deny() else null
        }
        override fun onExternalResponse(response: WebResponse) = ownEvents?.onExternalResponse(response) == true
        override fun onPopup(location: String, create: (BrowserPage.Events) -> BrowserPage) = ownEvents?.onPopup(location, create)
        override fun onCloseRequest() { ownEvents?.onCloseRequest() }
    }
}

/** Observe the same tab from creation and reuse B9 for its notification. */
private class PersonalPlayback(context: Context, private val changed: () -> Unit) : MediaSession.Delegate {
    private val notification = BrowserMedia(context)
    var media: MediaSession? = null
        private set
    var playing = false
        private set
    private var inlineVideo: Boolean? = null
    private var fullscreenVideo = false
    val video: Boolean? get() = if (fullscreenVideo) true else inlineVideo

    override fun onActivated(session: GeckoSession, mediaSession: MediaSession) {
        media = mediaSession
        notification.onActivated(session, mediaSession)
        changed()
    }
    override fun onPlay(session: GeckoSession, mediaSession: MediaSession) {
        media = mediaSession
        playing = true
        notification.onPlay(session, mediaSession)
        changed()
    }
    override fun onPause(session: GeckoSession, mediaSession: MediaSession) {
        playing = false
        notification.onPause(session, mediaSession)
        changed()
    }
    override fun onMetadata(session: GeckoSession, mediaSession: MediaSession, meta: MediaSession.Metadata) =
        notification.onMetadata(session, mediaSession, meta)

    override fun onFullscreen(session: GeckoSession, mediaSession: MediaSession, enabled: Boolean, meta: MediaSession.ElementMetadata?) {
        fullscreenVideo = enabled && meta != null && (meta.videoTrackCount > 0 || meta.width > 0 && meta.height > 0)
        changed()
    }

    override fun onStop(session: GeckoSession, mediaSession: MediaSession) = clearMedia()
    override fun onDeactivated(session: GeckoSession, mediaSession: MediaSession) = clearMedia()
    fun inlineVideo(video: Boolean?) {
        if (video == inlineVideo) return
        inlineVideo = video
        changed()
    }

    fun newDocument() {
        inlineVideo = null
        fullscreenVideo = false
        changed()
    }

    fun close() {
        inlineVideo = null
        clearMedia()
    }

    private fun clearMedia() {
        notification.close()
        media = null
        playing = false
        fullscreenVideo = false
        changed()
    }
}
