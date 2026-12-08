package org.lemma.browser.shell

import android.app.Activity
import android.content.Context
import android.content.MutableContextWrapper
import android.view.ViewGroup
import org.lemma.browser.core.BrowserPage
import org.lemma.browser.core.ProfileManager
import org.lemma.browser.shell.autofill.AndroidPasswordFilling
import org.lemma.browser.shell.features.BrowserMedia
import org.lemma.browser.shell.features.geckoWebAddress
import org.lemma.browser.shell.history.HistoryStore
import org.lemma.browser.shell.history.HistoryVisits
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
    storage: File = File(context.applicationContext.noBackupFilesDir, "manual-personal-tabs.v1"),
) {
    private val application = context.applicationContext
    private val profiles = ProfileManager(application)
    private val store = PersonalTabStore(storage, startPage)
    private val history = HistoryStore.personal(application)
    private val pages = mutableMapOf<String, Page>()
    private var suspensionOwner: Any? = null
    internal val diskReadFailed: Boolean
    internal val tabs: ManualTabs
    internal var beforeClose: (String) -> Unit = {}
    internal var windowBadge: (String) -> Boolean = { false }

    init {
        val restored = runCatching { store.load() }
        diskReadFailed = restored.isFailure
        tabs = ManualTabs(restored.getOrNull(), retainLastTab = true, save = store::save)
    }

    val canDisplay get() = suspensionOwner == null

    fun knownPage(id: String): Page? = pages[id]

    fun setMiniHooks(beforeClose: (String) -> Unit, windowBadge: (String) -> Boolean) {
        this.beforeClose = beforeClose
        this.windowBadge = windowBadge
    }

    fun create(address: String): Page? {
        val target = webAddress(address)?.toASCIIString() ?: return null
        if (!canDisplay || tabs.snapshot.tabs.size >= MAX_TABS) return null
        return try {
            tabs.initialize()
            tabs.open(store.addressFor(target))
            val id = checkNotNull(tabs.snapshot.selected)
            page(id, target) ?: run {
                closeTab(id)
                null
            }
        } catch (_: IOException) {
            null
        }
    }

    @JvmOverloads
    fun page(id: String, address: String? = null): Page? {
        if (!canDisplay) return null
        val record = tabs.snapshot.tabs.firstOrNull { it.id == id } ?: return null
        val entry = pages.getOrPut(id) { Page(id, address ?: record.address ?: startPage) }
        return runCatching { entry.open(); entry }.getOrNull()
    }

    internal fun closeTab(id: String) {
        tabs.close(id)
        beforeClose(id)
        pages.remove(id)?.close()
    }

    /** The installed full browser's existing A8 transition closes every Personal session first. */
    internal fun suspendForGuard(owner: Any, stillCurrent: () -> Boolean): CompletableFuture<Unit> {
        val live = pages.values.mapNotNull { page -> page.browser?.let { page to it } }
        check(canDisplay && live.all { (_, browser) -> (browser.view as GeckoView).session != null })
        suspensionOwner = owner
        val captures = live.map { (_, browser) -> browser.captureState() }
        return CompletableFuture.allOf(*captures.toTypedArray()).handle { _, error ->
            if (error != null || suspensionOwner !== owner || !stillCurrent()) {
                resumeAfterGuard(owner)
                throw error ?: IllegalStateException("The Personal browser Activity changed during its checkpoint")
            }
            live.forEachIndexed { index, (page, _) -> page.suspend(captures[index].join()) }
        }
    }

    internal fun resumeAfterGuard(owner: Any) {
        if (suspensionOwner === owner) suspensionOwner = null
    }

    /** A live BrowserPage and its original full GeckoView exist independently of either Activity. */
    inner class Page internal constructor(val id: String, private val initialAddress: String) : BrowserPage.Events {
        private val renderingContext = MutableContextWrapper(application)
        private val visits = HistoryVisits(history) {}
        private val playback = PersonalPlayback(application)
        private var ownEvents: BrowserPage.Events? = null
        private var restoration: GeckoSession.SessionState? = null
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
        private var reusableStart = initialAddress == startPage
        internal val canReuseStartPage get() = reusableStart
        override val mediaSessionDelegate: MediaSession.Delegate get() = playback

        internal fun open() {
            if (browser != null) return
            val opened = profiles.openPersonal(renderingContext, if (restoration == null) initialAddress else "about:blank", this)
            try {
                AndroidPasswordFilling.configure(opened.view as GeckoView, personal = true)
                restoration?.let(opened::restoreState)
            } catch (failure: RuntimeException) {
                opened.close()
                throw failure
            }
            browser = opened
            restoration = null
        }

        internal fun attach(activity: Activity, events: BrowserPage.Events) {
            // A borrowed session is still owned by the registry and rendered only by the mini kit.
            val session = fullView.session ?: return
            (fullView.parent as? ViewGroup)?.removeView(fullView)
            renderingContext.baseContext = activity
            ownEvents = events
            session.promptDelegate = events.promptDelegate
            session.permissionDelegate = events.permissionDelegate
            events.onTitle(title)
            address?.let(events::onLocation)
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
            browser?.navigate(target)
        }

        internal fun suspend(state: GeckoSession.SessionState) {
            restoration = state
            close()
        }

        internal fun close() {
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
            address = geckoWebAddress(location)?.toASCIIString()
            visits.onLocation(location)
            if (location != "about:blank") runCatching { tabs.remember(id, store.addressFor(location)) }
            ownEvents?.onLocation(location)
        }

        override fun onPageStart(location: String) {
            loading = true
            playback.newDocument()
            visits.onPageStart(location)
            ownEvents?.onPageStart(location)
        }

        override fun onPageStop(success: Boolean) {
            loading = false
            visits.onPageStop(success)
            ownEvents?.onPageStop(success)
        }

        override fun onFullScreen(fullScreen: Boolean) { ownEvents?.onFullScreen(fullScreen) }
        override fun onLoadRequest(request: GeckoSession.NavigationDelegate.LoadRequest) = ownEvents?.onLoadRequest(request)
        override fun onExternalResponse(response: WebResponse) = ownEvents?.onExternalResponse(response) == true
        override fun onPopup(location: String, create: (BrowserPage.Events) -> BrowserPage) = ownEvents?.onPopup(location, create)
        override fun onCloseRequest() { ownEvents?.onCloseRequest() }
    }
}

/** Observe the same tab from creation and reuse B9 for its notification. */
private class PersonalPlayback(context: Context) : MediaSession.Delegate {
    private val notification = BrowserMedia(context)
    var media: MediaSession? = null
        private set
    var playing = false
        private set
    var video: Boolean? = null
        private set

    override fun onActivated(session: GeckoSession, mediaSession: MediaSession) {
        media = mediaSession
        notification.onActivated(session, mediaSession)
    }
    override fun onPlay(session: GeckoSession, mediaSession: MediaSession) {
        media = mediaSession
        playing = true
        notification.onPlay(session, mediaSession)
    }
    override fun onPause(session: GeckoSession, mediaSession: MediaSession) {
        playing = false
        notification.onPause(session, mediaSession)
    }
    override fun onMetadata(session: GeckoSession, mediaSession: MediaSession, meta: MediaSession.Metadata) =
        notification.onMetadata(session, mediaSession, meta)

    override fun onFullscreen(session: GeckoSession, mediaSession: MediaSession, enabled: Boolean, meta: MediaSession.ElementMetadata?) {
        if (enabled && meta != null && (meta.videoTrackCount > 0 || meta.width > 0 && meta.height > 0)) video = true
    }

    override fun onStop(session: GeckoSession, mediaSession: MediaSession) = close()
    override fun onDeactivated(session: GeckoSession, mediaSession: MediaSession) = close()
    fun newDocument() { video = null }
    fun close() {
        notification.close()
        media = null
        playing = false
        video = null
    }
}
