@file:Suppress("PackageDirectoryMismatch", "UNUSED_PARAMETER", "unused")
package org.mozilla.geckoview

import android.content.Context
import android.view.View
import android.view.accessibility.AccessibilityNodeProvider
import android.view.inputmethod.CursorAnchorInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection

enum class AllowOrDeny { ALLOW, DENY }
class GeckoResult<T>(handler: android.os.Handler? = null) {
    fun complete(value: T?) {}
    fun accept(value: (T?) -> Unit, error: (Throwable?) -> Unit) {}

    companion object {
        fun <T> fromValue(value: T) = GeckoResult<T>()
        fun deny() = GeckoResult<AllowOrDeny>()
    }
}
class GeckoRuntime
class WebExtension
class WebResponse { val body: java.io.InputStream? = null }

class MediaSession {
    class Metadata
    class ElementMetadata { val videoTrackCount = 0; val width = 0L; val height = 0L }
    interface Delegate {
        fun onActivated(session: GeckoSession, mediaSession: MediaSession) {}
        fun onDeactivated(session: GeckoSession, mediaSession: MediaSession) {}
        fun onPlay(session: GeckoSession, mediaSession: MediaSession) {}
        fun onPause(session: GeckoSession, mediaSession: MediaSession) {}
        fun onStop(session: GeckoSession, mediaSession: MediaSession) {}
        fun onMetadata(session: GeckoSession, mediaSession: MediaSession, meta: Metadata) {}
        fun onFullscreen(session: GeckoSession, mediaSession: MediaSession, enabled: Boolean, meta: ElementMetadata?) {}
    }
    fun pause() {}
}

class GeckoSessionSettings {
    var contextId: String? = "personal"
    var usePrivateMode = false
    var userAgentMode = USER_AGENT_MODE_MOBILE
    var viewportMode = VIEWPORT_MODE_MOBILE

    companion object {
        const val USER_AGENT_MODE_MOBILE = 0
        const val USER_AGENT_MODE_DESKTOP = 1
        const val VIEWPORT_MODE_MOBILE = 0
        const val VIEWPORT_MODE_DESKTOP = 1
    }
}

/** Follows GeckoView 145: a closed session keeps its delegates and ignores every load without an error. */
class GeckoSession {
    /** [form] is what GeckoView saves for the page's fields, with the [formAddress] that they were read from. */
    class SessionState(
        val address: String?, val form: String? = null, val formAddress: String? = address?.substringBefore('#'),
        val currentIndex: Int = 0, val size: Int = 1,
    ) {
        class Item(val uri: String?)

        operator fun get(index: Int): Item = Item(address.takeIf { index == currentIndex })
        override fun toString(): String =
            if (form == null) "{}" else """{"formdata":{"id":$form,"url":"${formAddress.orEmpty()}"}}"""
    }
    interface PromptDelegate
    interface PermissionDelegate { class ContentPermission }
    interface ContentDelegate {
        fun onTitleChange(session: GeckoSession, title: String?) {}
        fun onCloseRequest(session: GeckoSession) {}
        fun onFullScreen(session: GeckoSession, fullScreen: Boolean) {}
        fun onExternalResponse(session: GeckoSession, response: WebResponse) {}
        fun onKill(session: GeckoSession) {}
    }
    interface ProgressDelegate {
        fun onSessionStateChange(session: GeckoSession, state: SessionState) {}
        fun onPageStart(session: GeckoSession, url: String) {}
        fun onPageStop(session: GeckoSession, success: Boolean) {}
    }
    interface NavigationDelegate {
        class LoadRequest(val uri: String)
        fun onLoadRequest(session: GeckoSession, request: LoadRequest): GeckoResult<AllowOrDeny>? = null
        fun onLocationChange(session: GeckoSession, url: String?, permissions: List<PermissionDelegate.ContentPermission>,
            hasUserGesture: Boolean) {}
        fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) {}
        fun onCanGoForward(session: GeckoSession, canGoForward: Boolean) {}
        fun onNewSession(session: GeckoSession, uri: String): GeckoResult<GeckoSession>? = null
    }
    interface TextInputDelegate {
        fun restartInput(session: GeckoSession, reason: Int) {}
        fun showSoftInput(session: GeckoSession) {}
        fun hideSoftInput(session: GeckoSession) {}
        fun updateSelection(session: GeckoSession, selStart: Int, selEnd: Int, compositionStart: Int, compositionEnd: Int) {}
        fun updateExtractedText(session: GeckoSession, request: ExtractedTextRequest, text: ExtractedText) {}
        fun updateCursorAnchorInfo(session: GeckoSession, info: CursorAnchorInfo) {}

        companion object {
            const val RESTART_REASON_FOCUS = 0
            const val RESTART_REASON_BLUR = 1
        }
    }
    class TextInput {
        var restarts = 0
            private set
        private val android = object : TextInputDelegate {
            override fun restartInput(session: GeckoSession, reason: Int) { restarts++ }
        }
        var delegate: TextInputDelegate = android
            private set
        fun setDelegate(value: TextInputDelegate?) { delegate = value ?: android }
    }
    class Finder {
        class Result { val found = false; val current = 0; val total = 0 }
        fun setDisplayFlags(flags: Int) {}
        fun find(text: String?, flags: Int) = GeckoResult<Result>()
        fun clear() {}
    }

    val settings = GeckoSessionSettings()
    val textInput = TextInput()
    val finder = Finder()
    // The Kit uses these three both as Kotlin properties and as Java setters.
    @set:JvmName("prompts") var promptDelegate: PromptDelegate? = null
    @set:JvmName("permissions") var permissionDelegate: PermissionDelegate? = null
    @set:JvmName("media") var mediaSessionDelegate: MediaSession.Delegate? = null
    fun setPromptDelegate(value: PromptDelegate?) { promptDelegate = value }
    fun setPermissionDelegate(value: PermissionDelegate?) { permissionDelegate = value }
    fun setMediaSessionDelegate(value: MediaSession.Delegate?) { mediaSessionDelegate = value }
    var contentDelegate: ContentDelegate? = null
    var progressDelegate: ProgressDelegate? = null
    var navigationDelegate: NavigationDelegate? = null
    var mediaDelegate: Any? = null
    var contentBlockingDelegate: Any? = null
    var historyDelegate: Any? = null
    var scrollDelegate: Any? = null
    var selectionActionDelegate: Any? = null
    var autofillDelegate: Any? = null
    var printDelegate: Any? = null
    var translationsSessionDelegate: Any? = null
    var isOpen = false
        private set
    val loads = mutableListOf<String>()
    val restored = mutableListOf<SessionState>()
    var active: Boolean? = null
        private set
    private var shown: String? = null

    init { all += this }

    fun open(runtime: GeckoRuntime) { check(!isOpen); isOpen = true }
    fun close() { isOpen = false }
    fun loadUri(uri: String) { if (isOpen) loads += uri }
    fun reload() { shown?.let(::loadUri) }
    fun exitFullScreen() {}
    fun setActive(value: Boolean) { active = value }
    fun flushSessionState() {
        if (!isOpen) return
        val answer = { if (isOpen) report() }
        if (heldAnswers == null) answer() else checkNotNull(heldAnswers).add(answer)
    }
    /** One state on its way to the app, asked for or not. */
    fun report(state: SessionState = state()) { progressDelegate?.onSessionStateChange(this, state) }
    fun state() = SessionState(entry, fields, currentIndex = index, size = entries)
    /** The page's fields as GeckoView reports them, or null when it reports none. */
    var fields: String? = null
    private var entry: String? = null
    private var index = 0
    private var entries = 1
    /** Gecko answers later. Until then the questions wait here. */
    var heldAnswers: MutableList<() -> Unit>? = null
    /** The history comes back at once, and the form only with the page. */
    fun restoreState(state: SessionState) {
        check(isOpen)
        restored += state
        form = state
        entry = state.address
        index = state.currentIndex
        entries = state.size
    }
    /** Gecko's garbage collection. GeckoView 145 lets it take the listener that has the form of a page still on its way. */
    fun collectGarbage() { form = null }
    /** The page that the last restore asked for, from its first report to rest. */
    fun arrive(at: String = checkNotNull(restored.last().address)) {
        start(at)
        location(at)
        progressDelegate?.onPageStop(this, true)
    }
    /** The person's page moves on inside its own document. */
    fun addEntry() { index++; entries++ }
    /** GeckoView 145 gives a restored form to the first page reported after restoreState, whatever its address is. */
    private var form: SessionState? = null
    var formGivenTo: String? = null
        private set
    /** Gecko answers from another process, so a load asked for before restoreState can be reported after it. */
    fun answer() = (loads + restored.mapNotNull { it.address }).forEach(::location)

    /** Gecko's callbacks for one finished load. */
    fun commit(uri: String, title: String = "") {
        start(uri)
        location(uri)
        contentDelegate?.onTitleChange(this, title)
        progressDelegate?.onPageStop(this, true)
    }
    fun start(uri: String) { check(isOpen); progressDelegate?.onPageStart(this, uri) }
    fun location(uri: String) {
        check(isOpen)
        shown = uri
        entry = uri
        fields = untouchedForm
        form?.let {
            formGivenTo = uri
            if (it.formAddress == uri.substringBefore('#')) fields = it.form
            form = null
        }
        navigationDelegate?.onLocationChange(this, uri, emptyList(), false)
    }

    /** GeckoView:ContentKill in GeckoSession: it closes the session itself and only then tells the owner. */
    fun killPageProcess() {
        close()
        contentDelegate?.onKill(this)
    }

    companion object {
        /**
         * The fields that a page has before any input. GeckoView 145 reports none. A Gecko that keeps the history in its parent
         * process reads the form when a page has loaded, and then it names each text area, also an empty one.
         */
        var untouchedForm: String? = null
        const val FINDER_DISPLAY_HIGHLIGHT_ALL = 1
        const val FINDER_FIND_BACKWARDS = 1
        const val FINDER_FIND_FORWARD = 0
        val all = mutableListOf<GeckoSession>()
    }
}

open class GeckoView(context: Context) : View(context) {
    var session: GeckoSession? = null
        private set
    fun setSession(next: GeckoSession) { check(session == null); session = next }
    open fun releaseSession(): GeckoSession? = session.also { session = null }
    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? = object : InputConnection {}
    override fun getAccessibilityNodeProvider(): AccessibilityNodeProvider? = AccessibilityNodeProvider()
    fun setAutofillEnabled(enabled: Boolean) {}
}
